package org.example.sqlite.core

import run.endive.runtime.HostFunction
import run.endive.runtime.ImportValues
import run.endive.runtime.Instance
import run.endive.wasm.Parser
import run.endive.wasm.WasmModule
import run.endive.wasm.types.FunctionType
import run.endive.wasm.types.ValType
import run.endive.wasm.types.Value
import java.util.Collections
import java.util.WeakHashMap

/**
 * 콜백 13종(UDF/콜레이션/훅)의 **함수 포인터 공급자** — `helpers.c` 의 `*Ptr()` 대체.
 *
 * ### 무엇을 대체하는가
 * `helpers.c` 는 `extern void xFunc(...) JVM_IMPORT(xFunc)` + `void *xFuncPtr(){return &xFunc;}`
 * 로 LLD 에게 "이 import 에 타입드 테이블 슬롯을 만들라"고 시키고, JVM 은 `xFuncPtr()` 로 그 인덱스를
 * 얻어 `sqlite3_create_function_v2` 등에 함수 포인터로 넘겼다. C 파일의 존재 이유가 그것뿐이었다.
 *
 * 같은 일을 C 없이 한다. endive 의 `TableInstance.setRef(idx, funcId, instance)` 는
 * `(함수 인덱스, 소유 인스턴스)` 쌍을 요구하고 **import 가 함수 인덱스 0..N-1 을 선점**하므로,
 * `callbacks.wasm`(**코드 0줄, import 13개**)을 인스턴스화해 두면 그 인덱스를 슬롯에 심을 수 있다.
 * (`HostFnSlotSpikeTest` 가 이 메커니즘을 실증한다.)
 *
 * ### 왜 인스턴스마다 shim 을 만드는가
 * 슬롯 디스패치에서 endive 는 `refInstance.getMachine().call(funcId, ...)` 을 호출한다. 즉 host
 * function 이 받는 `instance` 파라미터는 **shim** 이고, **누가 불렀는지 알 수 없다.** 그런데 콜백
 * 본문은 `value_*`/`result_*` 를 위해 **호출한 인스턴스의 exports** 를 써야 한다 — 워커 한가운데서
 * main 의 export 를 부르면 main 의 `__stack_pointer` 를 쓰게 되어 불변식 1·6 위반이다.
 * 그래서 host 인스턴스마다 shim 을 만들고 **클로저에 그 host 를 캡처**한다. 추론이 없다.
 *
 * ### 슬롯 인덱스는 전 인스턴스 동일해야 한다
 * sqlite 는 이 포인터들을 **공유 메모리**(함수 정의 구조체)에 보관한다. 따라서 모든 인스턴스의
 * 테이블에서 같은 인덱스가 같은 콜백이어야 한다. [reserve] 가 main 기준으로 base 를 한 번 정하고,
 * 이후 인스턴스에는 [attachTo] 가 **그 인덱스에 심기만** 한다 (endive 의 `grow` 가 모듈
 * `TableLimits` 를 변형해 인스턴스마다 시작 크기가 다르므로, grow 반환값에 기대면 어긋난다).
 */
internal class CallbackShim(private val rt: JvmVfsRuntime) {

    private val module: WasmModule =
        checkNotNull(javaClass.getResourceAsStream("/callbacks.wasm")) {
            "callbacks.wasm 리소스 없음 (wasm-lib/callbacks.wat 에서 wat2wasm 으로 생성)"
        }.use { Parser.parse(it) }

    /** `callbacks.wat` 의 import 선언 순서 = 함수 인덱스. 이름으로 재검증한다. */
    private val names = listOf(
        "xFunc", "xStep", "xFinal", "xValue", "xInverse", "xDestroy",
        "xCompare", "xDestroyCollation", "xBusy", "xProgress", "xCommit", "xRollback", "xUpdate",
    )

    /** host 인스턴스가 사는 동안 그 shim 인스턴스를 붙잡아 둔다 (테이블 슬롯이 참조하므로). */
    private val shims: MutableMap<Instance, Instance> = Collections.synchronizedMap(WeakHashMap())

    /** `callbacks.wat` 의 첫 import 가 놓인 테이블 인덱스. [reserve] 전에는 -1. */
    var base: Int = -1
        private set

    init {
        // 선언 순서가 [names] 와 일치하는지 확인 — 어긋나면 슬롯이 엉뚱한 콜백을 가리킨다.
        val imp = module.importSection()
        require(imp.importCount() == names.size) {
            "callbacks.wasm import 수 불일치: ${imp.importCount()} != ${names.size}"
        }
        for (k in names.indices) {
            require(imp.getImport(k).name() == names[k]) {
                "callbacks.wasm import 순서 불일치: [$k] = ${imp.getImport(k).name()}, 기대 ${names[k]}"
            }
        }
    }

    /** main 기준으로 슬롯 13칸을 한 번 확보하고 main 에 붙인다. 런타임 부팅 때 1회. */
    fun reserve() {
        check(base < 0) { "이미 예약됨 (base=$base)" }
        val table = rt.main.table(0)
        val got = table.grow(names.size, Value.REF_NULL_VALUE, rt.main)
        check(got >= 0) {
            "콜백 슬롯 확보 실패 — wasm 을 `-Wl,--growable-table` 로 빌드했는지 확인 (BUILD.md §14)"
        }
        base = got
        attachTo(rt.main)
    }

    /**
     * [host] 에 shim 을 붙이고 슬롯 13칸을 채운다.
     *
     * **예외를 던지지 않는다** — child 생성 훅에서 불리고, 그 경로(route A)는 `pthread_create` 안의
     * 무예외 구간이다(불변식 3). 실패는 [JvmVfsRuntime.workerErrors] 로 보고한다.
     */
    fun attachTo(host: Instance) {
        if (base < 0) return
        try {
            val table = host.table(0)
            val need = base + names.size
            if (table.size() < need) {
                val got = table.grow(need - table.size(), Value.REF_NULL_VALUE, host)
                check(got >= 0 && table.size() >= need) { "콜백 슬롯 증설 실패 (need=$need)" }
            }
            val shim = Instance.builder(module)
                .withImportValues(ImportValues.builder().addFunction(*hostFunctions(host)).build())
                .build()
            shims[host] = shim
            for (k in names.indices) table.setRef(base + k, k, shim)
        } catch (t: Throwable) {
            rt.workerErrors.add(IllegalStateException("콜백 shim 배선 실패 — 이 인스턴스는 콜백 사용 불가", t))
        }
    }

    /** [JvmVfsRuntime.CallbackPtrs] 로 노출할 슬롯들. */
    fun ptrs(): JvmVfsRuntime.CallbackPtrs {
        check(base >= 0) { "reserve() 전에는 슬롯이 없다" }
        return JvmVfsRuntime.CallbackPtrs(
            base + 0, base + 1, base + 2, base + 3, base + 4, base + 5, base + 6,
            base + 7, base + 8, base + 9, base + 10, base + 11, base + 12,
        )
    }

    /**
     * [host] 를 캡처한 콜백 구현 13개. 본문은 종전 `env.*` host function 과 **동일**하고,
     * 달라진 것은 인스턴스를 파라미터가 아니라 **클로저에서** 얻는다는 점뿐이다.
     */
    private fun hostFunctions(host: Instance): Array<HostFunction> {
        val i32 = ValType.I32
        val i64 = ValType.I64
        val cb = rt.callbacks
        val env = rt.callbackEnvOf(host)
        val mem = host.memory()
        fun udf(ctx: Int) = cb.udf(env.userData(ctx))
        fun fn(name: String, params: List<ValType>, results: List<ValType>, body: (LongArray) -> LongArray?) =
            HostFunction("cb", name, FunctionType.of(params, results)) { _: Instance, a: LongArray -> body(a) }

        return arrayOf(
            fn("xFunc", listOf(i32, i32, i32), emptyList()) { a ->
                val ctx = a[0].toInt(); udf(ctx).xFunc(env, ctx, a[1].toInt(), a[2].toInt()); null
            },
            fn("xStep", listOf(i32, i32, i32), emptyList()) { a ->
                val ctx = a[0].toInt(); udf(ctx).xStep(env, ctx, a[1].toInt(), a[2].toInt()); null
            },
            fn("xFinal", listOf(i32), emptyList()) { a ->
                val ctx = a[0].toInt(); udf(ctx).xFinal(env, ctx); null
            },
            fn("xValue", listOf(i32), emptyList()) { a ->
                val ctx = a[0].toInt(); udf(ctx).xValue(env, ctx); null
            },
            fn("xInverse", listOf(i32, i32, i32), emptyList()) { a ->
                val ctx = a[0].toInt(); udf(ctx).xInverse(env, ctx, a[1].toInt(), a[2].toInt()); null
            },
            fn("xDestroy", listOf(i32), emptyList()) { a -> cb.free(a[0].toInt()); null },
            fn("xCompare", listOf(i32, i32, i32, i32, i32), listOf(i32)) { a ->
                val r = cb.collation(a[0].toInt()).compare(
                    mem.readBytes(a[2].toInt(), a[1].toInt()),
                    mem.readBytes(a[4].toInt(), a[3].toInt()),
                )
                longArrayOf(r.toLong())
            },
            fn("xDestroyCollation", listOf(i32), emptyList()) { a -> cb.free(a[0].toInt()); null },
            fn("xBusy", listOf(i32, i32), listOf(i32)) { a ->
                longArrayOf(cb.busy(a[0].toInt()).callback(a[1].toInt()).toLong())
            },
            fn("xProgress", listOf(i32), listOf(i32)) { a ->
                longArrayOf(cb.progress(a[0].toInt()).progress().toLong())
            },
            fn("xCommit", listOf(i32), listOf(i32)) { a ->
                longArrayOf(cb.commit(a[0].toInt()).commit().toLong())
            },
            fn("xRollback", listOf(i32), emptyList()) { a -> cb.rollback(a[0].toInt()).rollback(); null },
            fn("xUpdate", listOf(i32, i32, i32, i32, i64), emptyList()) { a ->
                cb.update(a[0].toInt()).update(
                    a[1].toInt(), mem.readCString(a[2].toInt()), mem.readCString(a[3].toInt()), a[4],
                )
                null
            },
        )
    }
}

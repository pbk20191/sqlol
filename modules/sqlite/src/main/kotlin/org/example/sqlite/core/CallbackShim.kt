package org.example.sqlite.core

import run.endive.runtime.HostFunction
import run.endive.runtime.ImportValues
import run.endive.runtime.Instance
import run.endive.runtime.Memory
import run.endive.wasm.WasmModule
import run.endive.wasm.types.FunctionImport
import run.endive.wasm.types.FunctionType
import run.endive.wasm.types.ImportSection
import run.endive.wasm.types.TypeSection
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
 * **코드 0줄 · import 13개**짜리 모듈을 인스턴스화해 두면 그 인덱스를 슬롯에 심을 수 있다.
 * ([HostFnSlotSpikeTest] 가 이 메커니즘을 실증한다.)
 *
 * ### 단일 진실 = [SPECS]
 * 종전에는 같은 13종이 **세 곳**에 있었다 — `callbacks.wat`(이름+시그니처), `names` 배열(순서),
 * `hostFunctions()`(이름+시그니처+본문). `init` 의 이름 대조가 순서 어긋남은 잡았지만
 * **시그니처 불일치는 못 잡았다**(wat 의 `param i32 i32` vs Kotlin 의 `listOf(i32)` 같은 것).
 *
 * 지금은 [SPECS] 하나가 이름·시그니처·본문을 전부 들고, 거기서 **모듈을 합성한다**
 * ([synthesize]). endive 가 `WasmModule.builder()` / `ImportSection.builder()` /
 * `FunctionImport(mod, name, typeIdx)` 를 공개하므로 wat 도, wat2wasm 빌드 단계도, 체크인한
 * 바이너리도, 바이트 인코더도 필요 없다. 어긋날 두 번째 사본이 아예 없다.
 *
 * ### 왜 인스턴스마다 shim 을 만드는가
 * 슬롯 디스패치에서 endive 는 `refInstance.getMachine().call(funcId, ...)` 을 호출한다. 즉 host
 * function 이 받는 `instance` 파라미터는 **shim** 이고, **누가 불렀는지 알 수 없다.** 그런데 콜백
 * 본문은 `value_*`/`result_*` 를 위해 **호출한 인스턴스의 exports** 를 써야 한다 — 워커 한가운데서
 * main 의 export 를 부르면 main 의 `__stack_pointer` 를 쓰게 되어 불변식 1·6 위반이다.
 * 그래서 host 인스턴스마다 shim 을 만들고 **[Ctx] 에 그 host 를 캡처**한다. 추론이 없다.
 *
 * ### 슬롯 인덱스는 전 인스턴스 동일해야 한다
 * sqlite 는 이 포인터들을 **공유 메모리**(함수 정의 구조체)에 보관한다. 따라서 모든 인스턴스의
 * 테이블에서 같은 인덱스가 같은 콜백이어야 한다. [reserve] 가 main 기준으로 base 를 한 번 정하고,
 * 이후 인스턴스에는 [attachTo] 가 **그 인덱스에 심기만** 한다 (endive 의 `grow` 가 모듈
 * `TableLimits` 를 변형해 인스턴스마다 시작 크기가 다르므로, grow 반환값에 기대면 어긋난다).
 */
internal class CallbackShim(private val rt: JvmVfsRuntime) {

    /** 콜백 본문이 필요로 하는 **host 별** 컨텍스트. 파라미터가 아니라 여기서 얻는다(위 설명). */
    private class Ctx(val cb: JvmCallbacks, val env: CallbackEnv, val mem: Memory) {
        /** 콜백 디스패치 키는 user_data 다 (스레드 무관 — 불변식 5). */
        fun udf(ctx: Int) = cb.udf(env.userData(ctx))
    }

    /** 콜백 하나의 **완전한** 정의. 이름·시그니처·본문이 갈라질 수 없다. */
    private class Spec(val name: String, val type: FunctionType, val body: (Ctx, LongArray) -> LongArray?)

    /** host 인스턴스가 사는 동안 그 shim 인스턴스를 붙잡아 둔다 (테이블 슬롯이 참조하므로). */
    private val shims: MutableMap<Instance, Instance> = Collections.synchronizedMap(WeakHashMap())

    /** 첫 콜백이 놓인 테이블 인덱스. [reserve] 전에는 -1. */
    var base: Int = -1
        private set

    /** main 기준으로 슬롯 13칸을 한 번 확보하고 main 에 붙인다. 런타임 부팅 때 1회. */
    fun reserve() {
        check(base < 0) { "이미 예약됨 (base=$base)" }
        val got = rt.main.table(0).grow(SPECS.size, Value.REF_NULL_VALUE, rt.main)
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
            val need = base + SPECS.size
            if (table.size() < need) {
                val got = table.grow(need - table.size(), Value.REF_NULL_VALUE, host)
                check(got >= 0 && table.size() >= need) { "콜백 슬롯 증설 실패 (need=$need)" }
            }
            val ctx = Ctx(rt.callbacks, rt.callbackEnvOf(host), host.memory())
            val functions = SPECS.map { spec ->
                HostFunction(MODULE_NAME, spec.name, spec.type) { _: Instance, args: LongArray ->
                    spec.body(ctx, args)
                }
            }
            val shim = Instance.builder(MODULE)
                .withImportValues(ImportValues.builder().addFunction(*functions.toTypedArray()).build())
                .build()
            shims[host] = shim
            // import 순서 = 함수 인덱스 = SPECS 순서. 셋 다 같은 리스트에서 나오므로 어긋날 수 없다.
            for (k in SPECS.indices) table.setRef(base + k, k, shim)
        } catch (t: Throwable) {
            rt.workerErrors.add(IllegalStateException("콜백 shim 배선 실패 — 이 인스턴스는 콜백 사용 불가", t))
        }
    }

    /** [JvmVfsRuntime.CallbackPtrs] 로 노출할 슬롯들. **이름으로** 찾으므로 [SPECS] 순서와 무관하다. */
    fun ptrs(): JvmVfsRuntime.CallbackPtrs {
        check(base >= 0) { "reserve() 전에는 슬롯이 없다" }
        fun slot(name: String): Int {
            val i = SPECS.indexOfFirst { it.name == name }
            check(i >= 0) { "SPECS 에 $name 이 없다" }
            return base + i
        }
        return JvmVfsRuntime.CallbackPtrs(
            xFunc = slot("xFunc"), xStep = slot("xStep"), xFinal = slot("xFinal"),
            xValue = slot("xValue"), xInverse = slot("xInverse"), xDestroy = slot("xDestroy"),
            xCompare = slot("xCompare"), xDestroyCollation = slot("xDestroyCollation"),
            xBusy = slot("xBusy"), xProgress = slot("xProgress"), xCommit = slot("xCommit"),
            xRollback = slot("xRollback"), xUpdate = slot("xUpdate"),
        )
    }

    companion object {
        /** shim 모듈의 import 모듈명. 어차피 [ImportValues] 로 직접 공급하므로 이름은 자유다. */
        private const val MODULE_NAME = "cb"

        private val I32 = ValType.I32
        private val I64 = ValType.I64

        private fun sig(vararg params: ValType, result: ValType? = null) =
            FunctionType.of(params.toList(), listOfNotNull(result))

        /**
         * **콜백 13종의 단일 진실.** 시그니처 출처는 sqlite3.h 의 콜백 타입이다.
         * 본문은 `helpers.c` 시절의 `env.*` host function 과 동일하고, 달라진 것은 인스턴스를
         * 파라미터가 아니라 [Ctx] 에서 얻는다는 점뿐이다.
         */
        private val SPECS: List<Spec> = listOf(
            // void (*)(sqlite3_context*, int argc, sqlite3_value** argv)
            Spec("xFunc", sig(I32, I32, I32)) { c, a ->
                val ctx = a[0].toInt(); c.udf(ctx).xFunc(c.env, ctx, a[1].toInt(), a[2].toInt()); null
            },
            Spec("xStep", sig(I32, I32, I32)) { c, a ->
                val ctx = a[0].toInt(); c.udf(ctx).xStep(c.env, ctx, a[1].toInt(), a[2].toInt()); null
            },
            // void (*)(sqlite3_context*)
            Spec("xFinal", sig(I32)) { c, a ->
                val ctx = a[0].toInt(); c.udf(ctx).xFinal(c.env, ctx); null
            },
            Spec("xValue", sig(I32)) { c, a ->
                val ctx = a[0].toInt(); c.udf(ctx).xValue(c.env, ctx); null
            },
            Spec("xInverse", sig(I32, I32, I32)) { c, a ->
                val ctx = a[0].toInt(); c.udf(ctx).xInverse(c.env, ctx, a[1].toInt(), a[2].toInt()); null
            },
            // void (*)(void* userData)
            Spec("xDestroy", sig(I32)) { c, a -> c.cb.free(a[0].toInt()); null },
            // int (*)(void* ud, int nKey1, const void* pKey1, int nKey2, const void* pKey2)
            Spec("xCompare", sig(I32, I32, I32, I32, I32, result = I32)) { c, a ->
                longArrayOf(
                    c.cb.collation(a[0].toInt()).compare(
                        c.mem.readBytes(a[2].toInt(), a[1].toInt()),
                        c.mem.readBytes(a[4].toInt(), a[3].toInt()),
                    ).toLong(),
                )
            },
            Spec("xDestroyCollation", sig(I32)) { c, a -> c.cb.free(a[0].toInt()); null },
            // int (*)(void* ud, int nPrevInvocations)
            Spec("xBusy", sig(I32, I32, result = I32)) { c, a ->
                longArrayOf(c.cb.busy(a[0].toInt()).callback(a[1].toInt()).toLong())
            },
            // int (*)(void* ud)
            Spec("xProgress", sig(I32, result = I32)) { c, a ->
                longArrayOf(c.cb.progress(a[0].toInt()).progress().toLong())
            },
            Spec("xCommit", sig(I32, result = I32)) { c, a ->
                longArrayOf(c.cb.commit(a[0].toInt()).commit().toLong())
            },
            Spec("xRollback", sig(I32)) { c, a -> c.cb.rollback(a[0].toInt()).rollback(); null },
            // void (*)(void* ud, int op, const char* db, const char* table, sqlite3_int64 rowid)
            Spec("xUpdate", sig(I32, I32, I32, I32, I64)) { c, a ->
                c.cb.update(a[0].toInt()).update(
                    a[1].toInt(), c.mem.readCString(a[2].toInt()), c.mem.readCString(a[3].toInt()), a[4],
                )
                null
            },
        )

        /**
         * [SPECS] 에서 **코드 0줄 · import 만 있는** 모듈을 만든다.
         *
         * import 선언 순서가 곧 함수 인덱스 0..N-1 이고, 그것이 우리가 테이블 슬롯에 심는 값이다.
         * 같은 시그니처는 타입 인덱스를 공유한다(wasm 관례 — 정확성엔 무관하나 산출물이 작아진다).
         */
        private fun synthesize(specs: List<Spec>): WasmModule {
            val types = TypeSection.builder()
            val imports = ImportSection.builder()
            val typeIndex = LinkedHashMap<FunctionType, Int>()
            for (spec in specs) {
                val ti = typeIndex.getOrPut(spec.type) {
                    types.addFunctionType(spec.type)
                    typeIndex.size          // getOrPut 본문에선 아직 안 들어갔으므로 size = 다음 인덱스
                }
                imports.addImport(FunctionImport(MODULE_NAME, spec.name, ti))
            }
            return WasmModule.builder()
                .setTypeSection(types.build())
                .setImportSection(imports.build())
                .build()
        }

        /** [SPECS] 에서 합성한 shim 모듈. 전 런타임 공용 (불변).  */
        private val MODULE: WasmModule = synthesize(SPECS)
    }
}

package org.example.sqlite.core

import run.endive.runtime.HostFunction
import run.endive.runtime.ImportValues
import run.endive.runtime.Instance
import run.endive.wasm.Parser
import run.endive.wasm.types.FunctionType
import run.endive.wasm.types.ValType
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 스파이크 — **helpers.c 없이** JVM 함수를 sqlite 의 함수 포인터로 쓸 수 있는가?
 *
 * `helpers.c` 의 존재 이유는 딱 하나다: `extern ... JVM_IMPORT(xFunc)` 로 env import 를 선언하고
 * `*Ptr()` 로 그 주소(= 테이블 인덱스)를 얻어, sqlite 에 함수 포인터로 넘기는 것.
 * LLD 에게 "타입드 테이블 슬롯을 만들라"고 시키는 대리인일 뿐이다.
 *
 * endive 의 `TableInstance.setRef(idx, funcId, instance)` 는 `(함수 인덱스, 소유 인스턴스)` 쌍을
 * 요구하고, **import 는 함수 인덱스 공간 0..N-1 을 선점**한다. 그래서 "import 만 선언한 모듈"을
 * 하나 인스턴스화해 두면 그 인덱스를 슬롯에 심을 수 있다 — C 컴파일러 없이, 손으로 쓴 wat 로.
 *
 * `shim.wasm` 이 그것이다: **코드 0줄, import 선언 1개.**
 *
 * 이게 통과하면 `helpers.c` 의 콜백 절반은 **옮길 게 아니라 삭제 대상**이고,
 * (keep-alive 절반은 이미 `-Wl,-u,pthread_detach` 로 대체 가능함을 실증했다)
 * 같은 방식으로 `os_jvm.c` 의 VFS 메서드 포인터도 Kotlin 으로 대체할 수 있다.
 */
class HostFnSlotSpikeTest {

    private val SQLITE_ROW = 100
    private val SQLITE_UTF8 = 1

    @Test
    fun `import 만 선언한 shim 으로 JVM 함수를 sqlite UDF 로 등록한다`() {
        JvmVfsRuntime().use { rt ->
            val calls = AtomicInteger()
            var lastArgc = -1

            // ① 코드 0줄 shim 을 JVM host function 하나에 붙여 인스턴스화한다.
            //    memory/table 조차 import 하지 않으므로 배선이 이것뿐이다.
            val shimModule = javaClass.getResourceAsStream("/shim.wasm").use { Parser.parse(it) }
            val hostFn = HostFunction(
                "shim", "xFunc",
                FunctionType.of(listOf(ValType.I32, ValType.I32, ValType.I32), listOf()),
            ) { _: Instance, args: LongArray ->
                calls.incrementAndGet()
                lastArgc = args[1].toInt()
                // sqlite_context 에 결과를 채운다 — main 의 export 를 재진입 호출 (§11.2 와 같은 방식)
                rt.exports.sqlite3ResultInt(args[0].toInt(), 4242)
                longArrayOf()
            }
            val shim = Instance.builder(shimModule)
                .withImportValues(ImportValues.builder().addFunction(hostFn).build())
                .build()

            // ② main 테이블에 한 칸 확보하고, shim 의 import 인덱스 0 을 심는다.
            val table = rt.main.table(0)
            val slot = table.grow(1, run.endive.wasm.types.Value.REF_NULL_VALUE, rt.main)
            assertTrue(slot >= 0, "테이블 증설 실패 (--growable-table 필요)")
            table.setRef(slot, 0, shim)     // funcId 0 = shim 의 유일한 import

            // ③ 그 슬롯을 sqlite 에 **함수 포인터로** 넘겨 UDF 를 등록한다.
            val db = rt.openDb(":memory:")
            val rc = rt.exports.sqlite3CreateFunctionV2(
                db, rt.cString("shimfn"), 1, SQLITE_UTF8, 0,
                /*xFunc =*/ slot, /*xStep=*/ 0, /*xFinal=*/ 0, /*xDestroy=*/ 0,
            )
            assertEquals(0, rc, "create_function_v2 실패")

            // ④ SQL 로 호출 — sqlite 가 공유 테이블로 call_indirect 하면 JVM 함수가 실행된다.
            val pp = rt.malloc(4)
            val prc = rt.exports.sqlite3PrepareV2(db, rt.cString("SELECT shimfn(7)"), -1, pp, 0)
            assertEquals(0, prc, "prepare 실패: ${rt.mem.readCString(rt.exports.sqlite3Errmsg(db))}")
            val stmt = rt.mem.readInt(pp)
            assertEquals(SQLITE_ROW, rt.exports.sqlite3Step(stmt))
            val value = rt.exports.sqlite3ColumnInt(stmt, 0)
            rt.exports.sqlite3Finalize(stmt)
            rt.closeDb(db)

            println("[spike] shim 슬롯=$slot 호출횟수=${calls.get()} argc=$lastArgc 반환=$value")
            assertEquals(1, calls.get(), "JVM host function 이 호출되지 않았다")
            assertEquals(1, lastArgc, "argc 가 전달되지 않았다")
            assertEquals(4242, value, "host function 이 채운 결과가 안 나왔다")
        }
    }
}

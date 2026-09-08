package org.example.sqlite.core

import run.endive.runtime.HostFunction
import run.endive.runtime.ImportValues
import run.endive.runtime.Instance
import run.endive.wasm.WasmModule
import run.endive.wasm.types.FunctionImport
import run.endive.wasm.types.ImportSection
import run.endive.wasm.types.TypeSection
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
 이 스파이크는 그 최소 형태를 **여기서 직접 합성한다** — import 하나짜리 모듈이다.
 * (프로덕션의 [CallbackShim] 은 같은 방식으로 13개짜리를 만든다. 종전엔 손으로 쓴 wat 을
 *  빌드타임에 변환해 썼으나, endive 가 `WasmModule.builder()` 를 공개하므로 그 단계가 사라졌다.)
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

            // ① 코드 0줄 shim 을 합성해 JVM host function 하나에 붙여 인스턴스화한다.
            //    memory/table 조차 import 하지 않으므로 배선이 이것뿐이다.
            //    void(sqlite3_context*, int argc, sqlite3_value** argv) = sqlite 의 xFunc 시그니처.
            val xFuncSig = FunctionType.of(
                listOf(ValType.I32, ValType.I32, ValType.I32), emptyList(),
            )
            val shimModule = WasmModule.builder()
                .setTypeSection(TypeSection.builder().addFunctionType(xFuncSig).build())
                .setImportSection(
                    ImportSection.builder().addImport(FunctionImport("cb", "xFunc", 0)).build(),
                )
                .build()
            // import 를 **모듈 선언에서 읽어** 공급한다 — 선언과 공급을 손으로 맞추지 않는다.
            val imp = shimModule.importSection()
            val ts = shimModule.typeSection()
            val hostFns = (0 until imp.importCount()).map { k ->
                val im = imp.getImport(k) as run.endive.wasm.types.FunctionImport
                val sig = ts.getType(im.typeIndex())
                HostFunction(im.module(), im.name(), sig) { _: Instance, args: LongArray ->
                    if (im.name() == "xFunc") {
                        calls.incrementAndGet()
                        lastArgc = args[1].toInt()
                        // sqlite_context 에 결과를 채운다 — main 의 export 재진입 호출 (§11.2 와 같은 방식)
                        rt.exports.sqlite3ResultInt(args[0].toInt(), 4242)
                    }
                    LongArray(sig.returns().size)     // 스텁: 결과 개수만 맞춰 0 반환
                }
            }.toTypedArray()
            val shim = Instance.builder(shimModule)
                .withImportValues(ImportValues.builder().addFunction(*hostFns).build())
                .build()

            // ② main 테이블에 한 칸 확보하고, shim 의 import 인덱스 0 을 심는다.
            val table = rt.main.table(0)
            val slot = table.grow(1, run.endive.wasm.types.Value.REF_NULL_VALUE, rt.main)
            assertTrue(slot >= 0, "테이블 증설 실패 (--growable-table 필요)")
            table.setRef(slot, 0, shim)     // funcId 0 = cb.xFunc (이 모듈의 유일한 import)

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

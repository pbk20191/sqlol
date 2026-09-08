package org.example.sqlite.core

import run.endive.runtime.CallResult
import run.endive.runtime.HostFunction
import run.endive.runtime.ImportTable
import run.endive.runtime.ImportValues
import run.endive.runtime.Instance
import run.endive.runtime.TableInstance
import run.endive.runtime.WasmFunctionHandle
import run.endive.wasm.Parser
import run.endive.wasm.types.FunctionType
import run.endive.wasm.types.Table
import run.endive.wasm.types.TableLimits
import run.endive.wasm.types.ValType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 스파이크 — **externref 핸들 테이블을 [run.endive.runtime.Store] 로 공유**하는 안이 실제로 되는가.
 *
 * ### 배경 (BUILD.md §14 의 externref 논의)
 * "sqlite 콜백의 `pApp` 을 JVM 객체(externref)로" 안은 두 번 막혔다:
 *  - 참조 타입은 linear memory 에 저장할 수 없다 → 인덱스를 공유 메모리에 둘 수밖에 없다
 *  - 그러면 인덱스는 전역인데 **테이블은 인스턴스별 사본**이라 모순
 *  - C 로는 테이블을 import 할 수 없다(실측: `import_module` 은 함수 전용) → 공유 불가
 *
 * 그런데 **wat 은 테이블을 import 할 수 있고**, JVM 이 [ImportTable] 로 하나를 전 인스턴스에
 * 공급하면 모순이 풀린다(제안: 사용자). 남은 미지수는 endive 가 이 경로를 실제로 지원하는가다:
 *  ① externref 원소 타입의 [TableInstance] 를 만들고 JVM 객체를 넣을 수 있는가 (`setObjRef`)
 *  ② wasm 의 `table.get` 이 그 객체를 꺼내는가
 *  ③ host function 이 그것을 **객체 그대로** 받는가 (`WasmFunctionHandle.applyWithRefs`)
 *
 * 이게 통과하면 externref 안은 "불가"가 아니라 **비용 대비 판단**의 문제가 된다.
 */
class ExternRefTableSpikeTest {

    /** JVM 쪽 핸들 — 이 객체가 wasm 테이블을 거쳐 그대로 돌아오는지 본다. */
    private class Handle(val tag: String)

    @Test
    fun `Store 로 공유한 externref 테이블에서 JVM 객체를 그대로 받는다`() {
        val module = javaClass.getResourceAsStream("/externref_probe.wasm").use { Parser.parse(it) }

        // ① externref 테이블 + JVM 객체 심기
        val table = TableInstance(
            Table(ValType.ExternRef, TableLimits(4, 4)),
            run.endive.wasm.types.Value.REF_NULL_VALUE,
        )
        val alice = Handle("alice")
        val bob = Handle("bob")
        table.setObjRef(0, alice, null)
        table.setObjRef(1, bob, null)

        // ③ externref 파라미터를 **객체로** 받는 host function
        var received: Any? = null
        val sink = HostFunction(
            "cb", "sink",
            FunctionType.of(listOf(ValType.ExternRef), listOf(ValType.I32)),
            object : WasmFunctionHandle {
                override fun apply(instance: Instance, vararg args: Long): LongArray {
                    // ref 인자를 쓰지 않는 경로 — 여기로 오면 객체를 못 받은 것이다
                    received = null
                    return longArrayOf(-1)
                }

                override fun applyWithRefs(
                    instance: Instance,
                    args: LongArray,
                    refArgs: Array<out Any?>,
                ): CallResult {
                    received = refArgs.firstOrNull()
                    return CallResult.of(longArrayOf(if (received != null) 1 else 0), null)
                }
            },
        )

        val inst = Instance.builder(module)
            .withImportValues(
                ImportValues.builder()
                    .addTable(ImportTable("env", "handles", table))
                    .addFunction(sink)
                    .build(),
            )
            .build()

        // ② wasm 의 table.get 이 꺼내 오는가
        val rc0 = inst.export("call").apply(0L)[0]
        println("[spike] idx=0 rc=$rc0 received=${(received as? Handle)?.tag}")
        assertEquals(1L, rc0, "host function 이 externref 를 못 받았다 (applyWithRefs 미도달)")
        assertSame(alice, received, "테이블에 넣은 그 객체가 그대로 와야 한다")

        val rc1 = inst.export("call").apply(1L)[0]
        assertEquals(1L, rc1)
        assertSame(bob, received)

        // null 슬롯도 구분되는가
        val rc2 = inst.export("call").apply(2L)[0]
        println("[spike] idx=2(비어있음) rc=$rc2 received=$received")
        assertTrue(rc2 == 0L || received == null, "빈 슬롯은 null 로 와야 한다")
    }
}

package org.example.sqlite.core

import run.endive.runtime.ImportTable
import run.endive.runtime.ImportValues
import run.endive.runtime.Instance
import run.endive.runtime.TableInstance
import run.endive.wasm.Parser
import run.endive.wasm.types.Table
import run.endive.wasm.types.TableLimits
import run.endive.wasm.types.Value
import run.endive.wasm.types.ValType
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * **결정 실험** — 공유 테이블에서 `call_indirect` 는 *누구의* 글로벌로 도는가.
 *
 * ### 왜 이 실험이 필요한가
 * "DynamicLinking.md 스펙을 지켰으면 테이블을 공유해도 되지 않나? `__stack_pointer` 는 서로 다른
 * 스레드가 아니면 같아야 하는데" 라는 반론(사용자)에 답하려면, 논증이 아니라 **런타임의 사실**이
 * 있어야 한다. 스펙은 링킹을 규정하지 **스레드를 규정하지 않는다** — 우리 상황(한 메모리 위에 main
 * 인스턴스 N개)은 스펙이 다루는 축이 아니다. 그래서 endive 의 실제 동작을 잰다.
 *
 * ### 장치
 * `sp_probe.wat` 은 `__stack_pointer` 를 **정의된 mut 글로벌 `$g`** 로 대역한다(정의된 글로벌은
 * 인스턴스마다 사본 — 실제 `__stack_pointer` 와 같은 성질). 테이블만 import 한다.
 *  - `set(v)`      → 자기 `$g` 를 v 로
 *  - `install(i)`  → 슬롯 i 에 `ref.func $get` (자기 `$get`)
 *  - `call(i)`     → 슬롯 i 를 `call_indirect`, `$get` 은 `$g` 를 반환
 *
 * A 는 111, B 는 222 를 갖고 **A 가** 슬롯을 심는다. 그 뒤 **B 가** 호출한다.
 *  - 111 → 슬롯이 A 의 인스턴스에 묶였다 = B 가 **A 의 글로벌(=A 의 SP)** 로 실행된다
 *  - 222 → 호출자 디스패치 = 공유해도 안전
 */
class SharedTableSpikeTest {

    private val module = javaClass.getResourceAsStream("/sp_probe.wasm").use { Parser.parse(it) }

    private fun instantiate(table: TableInstance): Instance =
        Instance.builder(module)
            .withImportValues(ImportValues.builder().addTable(ImportTable("env", "t", table)).build())
            .build()

    private fun newTable() = TableInstance(Table(ValType.FuncRef, TableLimits(4, 4)), Value.REF_NULL_VALUE)

    @Test
    fun `테이블을 공유하면 호출자가 아니라 심은 인스턴스의 글로벌로 돈다`() {
        val shared = newTable()
        val a = instantiate(shared)
        val b = instantiate(shared)
        a.export("set").apply(111L)
        b.export("set").apply(222L)

        a.export("install").apply(0L)               // A 가 슬롯 0 을 심는다
        val fromB = b.export("call").apply(0L)[0]   // B 가 그 슬롯을 부른다
        val fromA = a.export("call").apply(0L)[0]

        println("[shared-table] A 가 심은 슬롯: A 호출=$fromA, B 호출=$fromB (A.g=111, B.g=222)")
        assertEquals(111L, fromA, "A 자신은 당연히 111")
        assertEquals(
            111L, fromB,
            "B 가 222 를 받았다면 호출자 디스패치라 공유가 안전하다는 뜻 — 판정을 뒤집어야 한다",
        )
    }

    /** 대조군 — 테이블이 인스턴스별이면 각자 자기 글로벌로 돈다. 이게 우리가 쓰는 배치다. */
    @Test
    fun `테이블이 인스턴스별이면 각자 자기 글로벌로 돈다`() {
        val a = instantiate(newTable())
        val b = instantiate(newTable())
        a.export("set").apply(111L)
        b.export("set").apply(222L)
        a.export("install").apply(0L)
        b.export("install").apply(0L)

        assertEquals(111L, a.export("call").apply(0L)[0])
        assertEquals(222L, b.export("call").apply(0L)[0])
    }
}

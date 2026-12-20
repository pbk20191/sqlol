package org.example.sqlite.core

import run.endive.runtime.Memory
import run.endive.runtime.WasmRuntimeException
import run.endive.wasm.types.MemoryLimits
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** 리뷰 2026-12-19 (archive/wasmgc-bridge 6a201bc 에서 이식, §48): notify 뒤에 온 대기자가 그 깨움을 가로채면 안 된다, 어긋난 원자 연산은 trap. */
class MemoryWaitNotifyTest {
    private fun mems(): List<Memory> = listOf(
        PagedMemory(MemoryLimits(1, 16, true), BufferPage.direct()),
        PagedMemory(MemoryLimits(1, 16, true), HeapPages.heap()),
    )

    @Test
    fun `늦게 온 대기자는 앞선 notify 를 가져가지 않는다`() {
        for (m in mems()) repeat(50) {
            val first = CompletableFuture.supplyAsync { m.atomicWait(64, 0, -1L) }
            // first 가 등록될 때까지 notify — 깨운 수 1 이 나오면 first 가 대기 중이었다
            val deadline = System.nanoTime() + 5_000_000_000
            while (m.atomicNotify(64, 1) == 0) { check(System.nanoTime() < deadline); Thread.onSpinWait() }
            // 값은 그대로(0)라 새 대기자는 기다려야 한다 — 이미 정해진 first 의 깨움을 가져가면 안 된다
            assertEquals(2, m.atomicWait(64, 0, 20_000_000L), "${m.javaClass.simpleName}: 늦은 대기자는 시간 초과")
            assertEquals(0, first.get(5, TimeUnit.SECONDS), "${m.javaClass.simpleName}: 먼저 온 대기자가 깨어난다")
        }
    }

    @Test
    fun `어긋난 원자 연산은 wasm trap`() {
        for (m in mems()) {
            assertFailsWith<WasmRuntimeException> { m.atomicAddInt(66, 1) }
            assertFailsWith<WasmRuntimeException> { m.atomicCmpxchgShort(67, 0, 1) }
            assertFailsWith<WasmRuntimeException> { m.atomicReadLong(4) }
        }
    }

    @Test
    fun `아무도 기다리지 않으면 대기 상태가 남지 않는다`() {
        for (m in mems()) {
            repeat(1000) { i -> assertEquals(2, m.atomicWait(1024 + i * 8, 0, 1L)) }
            assertEquals(0, m.atomicNotify(1024, 1))
        }
    }
}

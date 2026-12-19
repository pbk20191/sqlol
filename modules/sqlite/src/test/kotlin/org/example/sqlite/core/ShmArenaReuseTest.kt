package org.example.sqlite.core

import run.endive.runtime.ByteArrayMemory
import run.endive.wasm.types.MemoryLimits
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** wal-index arena 가 놓은 region 을 다시 쓰고, 모자라면 덩어리를 더 받는다 (리뷰 2026-12-19: 255/15번째 열기에서 IOERR 였다). */
class ShmArenaReuseTest {
    @Test
    fun `커넥션을 여닫기만 해도 arena 가 차지 않는다`() {
        SqliteDataSource(Files.createTempDirectory("arena"), "a.db").use { ds ->
            ds.getConnection().use { it.execute("CREATE TABLE t(x)") }
            repeat(600) { i -> ds.getConnection().use { it.execute("INSERT INTO t VALUES(?)", i) } }
            ds.getConnection().use { assertEquals(600L, it.queryLong("SELECT count(*) FROM t")) }
        }
    }

    @Test
    fun `WAL 파일 ATTACH·DETACH 반복`() {
        val dir = Files.createTempDirectory("arena-att")
        SqliteDataSource(dir, "a.db", SqliteOptions(attachDirs = listOf(dir))).use { ds ->
            ds.getConnection().use { c ->
                val other = dir.resolve("b.db").toString()
                repeat(400) { i ->
                    c.execute("ATTACH '$other' AS o")
                    if (i == 0) { c.execute("PRAGMA o.journal_mode=WAL"); c.execute("CREATE TABLE o.t(x)") }
                    c.execute("INSERT INTO o.t VALUES(?)", i)
                    c.execute("DETACH o")
                }
                c.execute("ATTACH '$other' AS o")
                assertEquals(400L, c.queryLong("SELECT count(*) FROM o.t"))
            }
        }
    }

    @Test
    fun `빈칸 재사용과 덩어리 추가`() {
        val mem = ByteArrayMemory(MemoryLimits(4))
        val arena = ShmArena(mem).apply { base = 1024; capacity = 64 * 1024 }   // 32KiB region 2개
        val a0 = arena.map("a", 0, 32768, 1); val a1 = arena.map("a", 1, 32768, 1)
        assertEquals(0, arena.map("a", 2, 32768, 1), "grow 없이 3번째는 실패")
        var next = 128 * 1024
        val grow = { n: Int -> next.also { next += n } }
        val a2 = arena.map("a", 2, 32768, 1, grow)
        assertEquals(128 * 1024, a2, "덩어리를 더 받았다")
        arena.dropFile("a")
        assertEquals(0, arena.liveRegions)
        val b0 = arena.map("b", 0, 32768, 1); val b1 = arena.map("b", 1, 32768, 1); val b2 = arena.map("b", 2, 32768, 1)
        assertEquals(setOf(a0, a1, a2), setOf(b0, b1, b2), "놓은 region 을 다시 쓴다")
        assertNotEquals(0, b2)
    }
}

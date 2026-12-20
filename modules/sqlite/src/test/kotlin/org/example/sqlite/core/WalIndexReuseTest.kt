package org.example.sqlite.core

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import kotlin.test.assertEquals

/**
 * 커넥션을 여닫고 WAL 파일을 ATTACH·DETACH 해도 wal-index 슬롯이 차지 않는다 (리뷰 2026-12-19 의 ShmArenaReuseTest —
 * 그때는 255/15번째 열기에서 IOERR. archive/wasmgc-bridge 6a201bc 에서 이식, §48. ShmArena 는 §41 에서 WalIndexShm 으로 바뀌었다).
 */
class WalIndexReuseTest {
    @ParameterizedTest @EnumSource(MemoryMode::class)
    fun `커넥션을 여닫기만 해도 wal-index 가 차지 않는다`(mode: MemoryMode) {
        SqliteDataSource(Files.createTempDirectory("walreuse"), "a.db", SqliteOptions(memoryMode = mode)).use { ds ->
            ds.getConnection().use { it.execute("CREATE TABLE t(x)") }
            repeat(600) { i -> ds.getConnection().use { it.execute("INSERT INTO t VALUES(?)", i) } }
            ds.getConnection().use { assertEquals(600L, it.queryLong("SELECT count(*) FROM t")) }
        }
    }

    @ParameterizedTest @EnumSource(MemoryMode::class)
    fun `WAL 파일 ATTACH·DETACH 반복`(mode: MemoryMode) {
        val dir = Files.createTempDirectory("walreuse-att")
        SqliteDataSource(dir, "a.db", SqliteOptions(attachDirs = listOf(dir), memoryMode = mode)).use { ds ->
            ds.getConnection().use { c ->
                val other = SqliteOptions.attachPath(dir.resolve("b.db"))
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
}

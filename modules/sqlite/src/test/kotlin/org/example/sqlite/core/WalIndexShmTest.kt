package org.example.sqlite.core

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** §41 wal-index 단일 백엔드 — JVM 락에서 커넥션별 메모리들이 **같은 Page 객체**를 쓴다 (복사·동기화 없음). */
class WalIndexShmTest {
    private fun ds(dir: java.nio.file.Path) =
        SqliteDataSource(dir, "a.db", SqliteOptions(memoryMode = MemoryMode.PER_CONNECTION, locking = Locking.JVM))

    @Test
    fun `커넥션별 메모리 - 모든 런타임의 wal-index 가 같은 Page 객체`() {
        ds(Files.createTempDirectory("wis")).use { ds ->
            ds.getConnection().use { a ->
                ds.getConnection().use { b ->
                    a.execute("CREATE TABLE t(x)")
                    a.execute("INSERT INTO t VALUES (1)")
                    assertEquals(1L, b.queryLong("SELECT count(*) FROM t"))
                    b.execute("INSERT INTO t VALUES (2)")
                    assertEquals(2L, a.queryLong("SELECT count(*) FROM t"))
                    val per = ds.runtimes().map { it.walIndexPagesForTest() }.filter { it.isNotEmpty() }
                    assertTrue(per.size >= 2, "wal-index 를 매핑한 런타임 ${per.size}")
                    val first = per.first().first()
                    assertTrue(per.all { pages -> pages.any { it === first } }, "같은 공유 페이지가 아니다")
                    assertEquals(1, ds.rt.shmPagesForTest!!.fileCount())
                }
            }
        }
    }

    @Test
    fun `마지막 연결이 WAL 을 정리하면 (deleteFlag) 원본을 잊고, 다시 열면 0 에서 이어진다`() {
        val dir = Files.createTempDirectory("wis2")
        var pages: HeapShmPages? = null
        ds(dir).use { ds ->
            pages = ds.rt.shmPagesForTest
            ds.getConnection().use { it.execute("CREATE TABLE t(x)"); it.execute("INSERT INTO t VALUES (1)") }
        }
        assertEquals(0, pages!!.fileCount())
        assertTrue(!Files.exists(dir.resolve("a.db-wal")) || Files.size(dir.resolve("a.db-wal")) == 0L)
        ds(dir).use { ds -> ds.getConnection().use { assertEquals(1L, it.queryLong("SELECT count(*) FROM t")) } }
    }
}

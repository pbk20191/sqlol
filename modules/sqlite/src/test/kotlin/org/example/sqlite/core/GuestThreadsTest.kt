package org.example.sqlite.core

import java.nio.file.Files
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** §22: SQLite 자체 스레드(정렬 보조)를 호출측 실행기로 — bring your own thread. */
class GuestThreadsTest {

    @Test
    fun `정렬 보조 스레드가 넘긴 실행기에서 돈다`() {
        // 스레드 없는 전문화 모듈(§27)은 보조 스레드를 만들지 않는다
        org.junit.jupiter.api.Assumptions.assumeFalse(MemoryMode.default().singleThreaded)
        val pool = Executors.newCachedThreadPool { r -> Thread(r, "my-guest").apply { isDaemon = true } }
        val used = AtomicInteger()
        val ran = AtomicInteger()
        val exec = Executor { task -> used.incrementAndGet(); pool.execute { ran.incrementAndGet(); task.run() } }
        try {
            SqliteDataSource(Files.createTempDirectory("guest"), "g.db", SqliteOptions(guestThreads = exec)).use { ds ->
                ds.getConnection().use { c ->
                    c.execute("PRAGMA threads=4")
                    c.execute("PRAGMA cache_size=-256")   // 작은 캐시 → 정렬이 PMA 를 여러 개 만들어 보조 스레드를 쓴다
                    c.execute("CREATE TABLE t(x)")
                    c.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<200000) INSERT INTO t SELECT (i*7919)%200003 FROM r")
                    assertEquals(200000L, c.queryLong("SELECT count(*) FROM (SELECT x FROM t ORDER BY x)"))
                    val spawns = ds.runtimes().sumOf { it.delegatedSpawns.get() }
                    assertTrue(spawns > 0, "SQLite 가 보조 스레드를 만들었어야 함")
                    assertEquals(spawns, used.get(), "보조 스레드가 전부 넘긴 실행기로")
                }
            }
            assertFalse(pool.isShutdown, "넘긴 실행기는 런타임이 닫지 않는다")
            assertTrue(ran.get() > 0)
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun `실행기가 거절하면 보조 스레드 없이 계속한다`() {
        val exec = Executor { throw java.util.concurrent.RejectedExecutionException("꽉 참") }
        SqliteDataSource(Files.createTempDirectory("guest"), "r.db", SqliteOptions(guestThreads = exec)).use { ds ->
            ds.getConnection().use { c ->
                c.execute("PRAGMA threads=4")
                c.execute("PRAGMA cache_size=-256")
                c.execute("CREATE TABLE t(x)")
                c.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<200000) INSERT INTO t SELECT (i*7919)%200003 FROM r")
                assertEquals(200000L, c.queryLong("SELECT count(*) FROM (SELECT x FROM t ORDER BY x)"))
                assertEquals(0, ds.runtimes().sumOf { it.delegatedSpawns.get() })
            }
        }
    }
}

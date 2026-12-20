package org.example.sqlite.core

import java.nio.file.Files
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** §22·§45: SQLite 자체 스레드(정렬 보조)와 NATIVE `-shm` 매핑을 호출측 실행기로 — bring your own thread. */
class GuestThreadsTest {

    @Test
    fun `정렬 보조 스레드가 넘긴 실행기에서 돈다`() {
        // 스레드 없는 전문화 모듈(§27)은 보조 스레드를 만들지 않는다
        val pool = Executors.newCachedThreadPool { r -> Thread(r, "my-guest").apply { isDaemon = true } }
        val used = AtomicInteger()
        val ran = AtomicInteger()
        val exec = service { task -> used.incrementAndGet(); pool.execute { ran.incrementAndGet(); task.run() } }
        try {
            // JVM 락 고정: NATIVE 면 -shm 매핑도 같은 실행기로 가서 횟수가 정렬 spawn 수와 달라진다 (§45)
            SqliteDataSource(Files.createTempDirectory("guest"), "g.db", SqliteOptions(executor = exec, locking = Locking.JVM)).use { ds ->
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
        val exec = service { throw java.util.concurrent.RejectedExecutionException("꽉 참") }
        // JVM 락 고정: NATIVE 면 거절하는 실행기로는 -shm 을 매핑할 수 없다 (아래 테스트)
        SqliteDataSource(Files.createTempDirectory("guest"), "r.db", SqliteOptions(executor = exec, locking = Locking.JVM)).use { ds ->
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

    @Test
    fun `NATIVE 락 - -shm 매핑은 넘긴 실행기에서 돌고, 매핑 도중 인터럽트돼도 공유 채널은 살아남는다`() {
        val pool = Executors.newCachedThreadPool { r -> Thread(r, "my-map").apply { isDaemon = true } }
        val used = AtomicInteger()
        val interruptCaller = java.util.concurrent.atomic.AtomicBoolean(false)
        // execute 는 호출(guest) 스레드에서 불린다 — 여기서 그 스레드를 인터럽트하면 "매핑을 기다리는 도중의 인터럽트"가 된다
        val exec = service { task ->
            used.incrementAndGet()
            if (interruptCaller.getAndSet(false)) Thread.currentThread().interrupt()
            pool.execute(task)
        }
        try {
            // 커넥션별 메모리 모드에 고정 (§47): wal-index 매핑은 런타임마다 하나라, SHARED 에선 두 번째 커넥션이 첫 커넥션의
            // 매핑을 그대로 쓰고 새로 매핑하지 않는다 (`-Dsqlol.memoryMode=SHARED` 전체 실행에서 "새 커넥션이 매핑했어야 함" 실패)
            SqliteDataSource(Files.createTempDirectory("guest-map"), "m.db",
                SqliteOptions(executor = exec, locking = Locking.NATIVE, memoryMode = MemoryMode.PER_CONNECTION)).use { ds ->
                ds.getConnection().use { c ->
                    c.execute("PRAGMA journal_mode=WAL")
                    c.execute("CREATE TABLE t(x)")
                    c.execute("INSERT INTO t VALUES (1)")
                    val before = used.get()
                    assertTrue(before > 0, "wal-index 영역 매핑이 넘긴 실행기로")
                    // 열린 커넥션(c)이 -shm 채널을 쥔 채로, 새 커넥션이 (열면서 하는) 매핑 도중 인터럽트된다
                    interruptCaller.set(true)
                    val seen = runCatching {
                        ds.getConnection().use { c2 -> c2.queryLong("SELECT count(*) FROM t") }
                    }
                    val flag = Thread.interrupted()
                    assertTrue(used.get() > before, "새 커넥션이 매핑했어야 함")
                    assertTrue(!interruptCaller.get(), "매핑 도중 인터럽트가 걸렸어야 함")
                    // §49: 인터럽트는 게스트를 끊지 않는다 — 플래그로 남고, 긴 문장이었다면 SQLITE_INTERRUPT 로 끝났을 것
                    assertTrue(flag, "인터럽트 플래그는 호출자에게 남아야 한다: $seen")
                    assertTrue(seen.isSuccess, "짧은 문장과 close 는 인터럽트와 상관없이 끝난다: $seen")
                    // 공유 -shm 채널이 인터럽트로 닫히지 않았다 — 먼저 열린 커넥션이 계속 쓴다
                    c.execute("INSERT INTO t VALUES (2)")
                    assertEquals(2L, c.queryLong("SELECT count(*) FROM t"))
                }
            }
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun `NATIVE 락 - 실행기가 거절하면 -shm 매핑이 실패해 WAL 을 열 수 없다 (드러난 실패)`() {
        val exec = service { throw java.util.concurrent.RejectedExecutionException("꽉 참") }
        val r = runCatching {
            SqliteDataSource(Files.createTempDirectory("guest-rej"), "r.db",
                SqliteOptions(executor = exec, locking = Locking.NATIVE)).use { ds ->
                ds.getConnection().use { c -> c.execute("PRAGMA journal_mode=WAL"); c.execute("CREATE TABLE t(x)") }
            }
        }
        assertTrue(r.isFailure, "거절된 매핑은 조용히 넘어가면 안 된다")
    }

    /** execute 만 가로채는 테스트용 ExecutorService. */
    private fun service(onExecute: (Runnable) -> Unit): ExecutorService = object : AbstractExecutorService() {
        @Volatile var down = false
        override fun execute(command: Runnable) = onExecute(command)
        override fun shutdown() { down = true }
        override fun shutdownNow(): MutableList<Runnable> { down = true; return mutableListOf() }
        override fun isShutdown() = down
        override fun isTerminated() = down
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }
}

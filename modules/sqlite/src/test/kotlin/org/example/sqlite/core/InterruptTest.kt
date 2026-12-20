package org.example.sqlite.core

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * §49 스레드 인터럽트는 문장을 SQLITE_INTERRUPT 로 깨끗이 끝내고, 게스트(뮤텍스·힙)는 깨지지 않는다.
 * 전: endive 생성 코드가 인터럽트를 보면 게스트를 아무 데서나 끊어 뮤텍스가 잠긴 채 남고 close 가 영원히 기다렸다 (§48).
 */
class InterruptTest {
    private val longQuery = "WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i < 2000000000) SELECT count(*) FROM r"

    /** [body] 를 다른 스레드에서 — 제한 시간 안에 끝나지 않으면 실패 (멈춤을 테스트 실패로 바꾼다). */
    private fun <T> within(seconds: Long, what: String, body: () -> T): T {
        val out = AtomicReference<Result<T>>()
        val t = Thread { out.set(runCatching(body)) }.apply { isDaemon = true; start() }
        t.join(TimeUnit.SECONDS.toMillis(seconds))
        if (t.isAlive) fail("$what: ${seconds}초 안에 끝나지 않음 (멈춤)")
        return out.get().getOrThrow()
    }

    @ParameterizedTest
    @EnumSource(MemoryMode::class)
    fun `긴 문장 도중 인터럽트 - SQLITE_INTERRUPT, 커넥션은 계속 쓸 수 있고 플래그는 남는다`(mode: MemoryMode) {
        SqliteDataSource(Files.createTempDirectory("intr"), "a.db", SqliteOptions(memoryMode = mode)).use { ds ->
            ds.getConnection().use { c ->
                val started = CountDownLatch(1)
                val err = AtomicReference<Throwable?>()
                val flagAfter = AtomicReference<Boolean>()
                val afterValue = AtomicReference<Long>()
                val t = Thread {
                    started.countDown()
                    err.set(runCatching { c.queryLong(longQuery) }.exceptionOrNull())
                    flagAfter.set(Thread.interrupted())   // 지우면서 확인 — 아래 재사용을 위해
                    afterValue.set(c.queryLong("SELECT 41 + 1"))
                }
                t.start()
                started.await()
                Thread.sleep(300)
                t.interrupt()
                t.join(30_000)
                assertTrue(!t.isAlive, "인터럽트 뒤 문장이 끝나지 않음")
                val e = assertNotNull(err.get(), "긴 문장이 인터럽트 없이 끝났다")
                assertTrue(e.message.orEmpty().contains("interrupt", ignoreCase = true), "SQLITE_INTERRUPT 여야 함: $e")
                assertEquals(true, flagAfter.get(), "인터럽트 플래그는 호출자에게 남는다")
                assertEquals(42L, afterValue.get(), "같은 커넥션을 계속 쓸 수 있다")
            }
        }
    }

    @ParameterizedTest
    @EnumSource(MemoryMode::class)
    fun `shutdownNow 로 일하던 스레드들을 인터럽트해도 close 가 끝난다`(mode: MemoryMode) {
        val dir = Files.createTempDirectory("intr-pool")
        val ds = SqliteDataSource(dir, "b.db", SqliteOptions(memoryMode = mode, cacheSizeKiB = 64))
        ds.getConnection().use { c ->
            c.execute("CREATE TABLE t(k INTEGER PRIMARY KEY, v BLOB)")
            c.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i < 3000) INSERT INTO t SELECT i, randomblob(800) FROM r")
        }
        val pool = Executors.newFixedThreadPool(8)
        repeat(4) { w ->
            pool.submit(Callable {
                ds.getConnection().use { c ->
                    var i = 0
                    while (true) { c.execute("UPDATE t SET v = randomblob(800) WHERE k = ?", (i++ * 7 + w) % 3000 + 1) }
                }
            })
        }
        repeat(4) {
            pool.submit(Callable {
                ds.getConnection().use { c -> while (true) c.queryLong("SELECT sum(length(v)) FROM t ORDER BY 1") }
            })
        }
        Thread.sleep(1500)
        pool.shutdownNow()
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "인터럽트된 작업이 끝나지 않음")
        within(60, "close") { ds.close() }
        // 같은 파일을 다시 열면 멀쩡하다
        SqliteDataSource(dir, "b.db", SqliteOptions(memoryMode = mode)).use { again ->
            again.getConnection().use { c ->
                assertEquals("ok", c.queryText("PRAGMA integrity_check"))
                assertEquals(3000L, c.queryLong("SELECT count(*) FROM t"))
            }
        }
    }
}

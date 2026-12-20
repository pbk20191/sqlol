package org.example.sqlite.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * JVM 힙 페이지 캐시 (os_jvm.c `vfs.pc_*` + [JvmPageCache]) 검증.
 *  1. 선형 메모리: 커넥션 20개가 32MB DB 를 동시에 훑을 때, 기본(커넥션당 pcache 2MiB, 선형 메모리) 대비
 *     cache_size 128KiB + JVM 힙 캐시는 선형 메모리를 키우지 않으면서 미스를 JVM 힙 적중으로 받는다.
 *  2. 일관성: 동시 쓰기(WAL, 체크포인트 포함) + 작은 cache_size 읽기 — 캐시가 낡은 페이지를 내주면
 *     합계 불변식/integrity_check 가 깨진다.
 */
class JvmPageCacheTest {

    private val mib = 1024L * 1024

    private fun fill(ds: SqliteDataSource, rows: Int) = ds.getConnection().use { con ->
        con.execute("CREATE TABLE t(id INTEGER PRIMARY KEY, b BLOB)")
        con.execute("WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x < $rows) " +
            "INSERT INTO t(b) SELECT randomblob(4000) FROM c")
        con.execute("PRAGMA wal_checkpoint(TRUNCATE)")
    }

    private fun concurrentScans(ds: SqliteDataSource, conns: Int, expect: Long) {
        val cs = List(conns) { ds.getConnection() }
        val pool = Executors.newFixedThreadPool(conns)
        try {
            repeat(2) {
                cs.map { c -> pool.submit(Callable { c.queryLong("SELECT sum(length(b)) FROM t") }) }
                    .forEach { assertEquals(expect, it.get(5, TimeUnit.MINUTES)) }
            }
        } finally {
            pool.shutdownNow(); cs.forEach { it.close() }
        }
    }

    @Test
    fun `선형 메모리 - 커넥션 20개 동시 스캔, JVM 힙 캐시는 선형 메모리를 키우지 않는다`() {
        // 공유 메모리가 커지는 것을 대조군으로 재는 테스트 — 커넥션별 모드(§27)는 커넥션을 닫을 때 메모리째 사라져 해당 없음
        // 공유 linear memory 의 성장을 재는 SHARED 전용 테스트 (기본값은 §44 부터 PER_CONNECTION)
        val rows = 8_000; val conns = 20; val expect = rows * 4000L
        val (b0, b1) = SqliteDataSource(Files.createTempDirectory("pcoff"), "a.db",
            SqliteOptions(memoryMode = MemoryMode.SHARED, jvmPageCache = false)).use { ds ->
            fill(ds, rows)
            val before = ds.linearMemoryBytes()
            concurrentScans(ds, conns, expect)
            before to ds.linearMemoryBytes()
        }
        val (h0, h1, stats) = SqliteDataSource(Files.createTempDirectory("pcon"), "b.db",
            SqliteOptions(memoryMode = MemoryMode.SHARED, cacheSizeKiB = 128, jvmPageCache = true)).use { ds ->
            fill(ds, rows)
            ds.pageCache.hits.set(0); ds.pageCache.misses.set(0)
            val before = ds.linearMemoryBytes()
            concurrentScans(ds, conns, expect)
            val pc = ds.pageCache
            Triple(before, ds.linearMemoryBytes(), "hits=${pc.hits} misses=${pc.misses} live=${pc.liveBytes() / mib}MiB")
        }
        println("linear memory: 기본 pcache ${b0 / mib}→${b1 / mib} MiB, cache_size 128KiB + JVM 캐시 ${h0 / mib}→${h1 / mib} MiB ($stats)")
        assertTrue(b1 - b0 >= 16 * mib, "대조군이 커지지 않음 — 데이터/커넥션이 작다")
        assertTrue(h1 - h0 <= 4 * mib, "JVM 캐시인데 선형 메모리가 ${(h1 - h0) / mib}MiB 커짐")
    }

    @Test
    fun `일관성 - 동시 쓰기와 작은 cache_size 읽기, 체크포인트 반복`() {
        SqliteDataSource(Files.createTempDirectory("pccons"), "c.db",
            SqliteOptions(cacheSizeKiB = 64, jvmPageCache = true)).use { ds ->
            ds.getConnection().use { con ->
                con.execute("CREATE TABLE acct(id INTEGER PRIMARY KEY, bal INTEGER, pad BLOB)")
                con.execute("WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x < 2000) " +
                    "INSERT INTO acct SELECT x, 1000, randomblob(1500) FROM c")
            }
            val total = 2000L * 1000
            val pool = Executors.newFixedThreadPool(6)
            try {
                val writers = (0 until 2).map { w ->
                    pool.submit(Callable {
                        ds.getConnection().use { con ->
                            val rnd = java.util.Random(w.toLong())
                            repeat(300) { i ->
                                val a = rnd.nextInt(2000) + 1; val b = rnd.nextInt(2000) + 1; val amt = rnd.nextInt(50)
                                // RESTART 체크포인트는 읽기 4개가 빠질 때까지 쓰기 락을 쥐고 busy_timeout(5초)을 다 쓸 수 있다 (JDK 21 에서 실측 5.4초).
                                // §48 부터 BUSY 는 그 시간을 넘으면 그대로 돌아오므로 (네이티브와 같다) 앱이 하듯 다시 한다.
                                while (runCatching { con.execute("BEGIN IMMEDIATE") }
                                        .onFailure { if ((it as? SqliteNativeException)?.rc != 5) throw it }.isFailure) Thread.sleep(10)
                                con.execute("UPDATE acct SET bal = bal - ?, pad = randomblob(1500) WHERE id = ?", amt, a)
                                con.execute("UPDATE acct SET bal = bal + ?, pad = randomblob(1500) WHERE id = ?", amt, b)
                                con.execute("COMMIT")
                                if (i % 60 == 59) con.queryText("PRAGMA wal_checkpoint(RESTART)")
                            }
                        }
                    })
                }
                val readers = (0 until 4).map {
                    pool.submit(Callable {
                        ds.getConnection().use { con ->
                            var n = 0
                            while (writers.any { !it.isDone }) {
                                assertEquals(total, con.queryLong("SELECT sum(bal) FROM acct"))
                                assertEquals(2000L, con.queryLong("SELECT count(*) FROM acct WHERE length(pad) = 1500"))
                                n++
                            }
                            n
                        }
                    })
                }
                writers.forEach { it.get(5, TimeUnit.MINUTES) }
                assertTrue(readers.sumOf { it.get(5, TimeUnit.MINUTES) } > 0)
            } finally {
                pool.shutdownNow()
            }
            ds.getConnection().use { con ->
                assertEquals(total, con.queryLong("SELECT sum(bal) FROM acct"))
                assertEquals("ok", con.queryText("PRAGMA integrity_check"))
            }
            println("consistency: hits=${ds.pageCache.hits} misses=${ds.pageCache.misses} invalidations=${ds.pageCache.invalidations}")
            assertTrue(ds.pageCache.hits.get() > 0, "캐시가 한 번도 적중하지 않음")
            assertTrue(ds.pageCache.invalidations.get() > 0, "쓰기 무효화가 일어나지 않음")
        }
    }
}

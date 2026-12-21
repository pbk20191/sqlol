package org.example.sqlite.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 고정 C 힙 (memsys5, `SqliteOptions.fixedHeapMiB`, BUILD.md §17).
 *  1. 선형 메모리: 커넥션 24개가 기본 cache_size(커넥션당 2MiB)로 동시에 스캔+정렬할 때, dlmalloc 은 선형 메모리를
 *     키우지만 고정 풀은 시작 뒤로 한 바이트도 키우지 않는다 — 압박은 soft heap limit → pcache 재활용 →
 *     JVM 힙 페이지 캐시 적중, sorter 조기 스필 → JVM 힙 임시 저장소로 넘어간다.
 *  2. 풀보다 큰 할당은 SQLITE_NOMEM 으로 그 문장만 실패하고, 커넥션은 계속 쓸 수 있다.
 *  3. 일관성: 작은 풀에서 동시 쓰기(WAL) + 읽기 — 합계 불변식과 integrity_check.
 */
class FixedHeapTest {

    private val mib = 1024L * 1024

    private fun fill(ds: SqliteDataSource, rows: Int) = ds.getConnection().use { con ->
        con.execute("CREATE TABLE t(id INTEGER PRIMARY KEY, k TEXT, b BLOB)")
        con.execute("WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x < $rows) " +
            "INSERT INTO t(k, b) SELECT hex(randomblob(16)), randomblob(4000) FROM c")
        con.execute("PRAGMA wal_checkpoint(TRUNCATE)")
    }

    /** 커넥션마다: 전체 스캔 합계 + 정렬(키 순 상위 1개) — 페이지 캐시와 sorter 를 같이 압박. */
    private fun workload(ds: SqliteDataSource, conns: Int, expect: Long, minKey: String) {
        val cs = List(conns) { ds.getConnection() }
        val pool = Executors.newFixedThreadPool(conns, Thread.ofVirtual().factory())
        try {
            repeat(2) {
                cs.map { c ->
                    pool.submit(Callable {
                        assertEquals(expect, c.queryLong("SELECT sum(length(b)) FROM t"))
                        assertEquals(minKey, c.queryText("SELECT k FROM (SELECT k, b FROM t ORDER BY k) LIMIT 1"))
                    })
                }.forEach { it.get(5, TimeUnit.MINUTES) }
            }
        } finally {
            pool.shutdownNow(); cs.forEach { it.close() }
        }
    }

    private data class Run(val start: Long, val beforeLoad: Long, val after: Long, val note: String)

    private fun run(opts: SqliteOptions, rows: Int, conns: Int): Run {
        val dir = Files.createTempDirectory("fixedheap")
        return SqliteDataSource(dir, "h.db", opts).use { ds ->
            val start = ds.linearMemoryBytes()
            fill(ds, rows)
            val minKey = ds.getConnection().use { it.queryText("SELECT min(k) FROM t") }
            ds.pageCache.hits.set(0); ds.pageCache.misses.set(0)
            val before = ds.linearMemoryBytes()
            val t0 = System.nanoTime()
            workload(ds, conns, rows * 4000L, minKey)
            val ms = (System.nanoTime() - t0) / 1_000_000
            val pc = ds.pageCache
            val note = "${ms}ms, JVM 캐시 hits=${pc.hits} misses=${pc.misses}, C 힙 최고 ${ds.cHeapHighwaterBytes() / mib}MiB"
            Run(start, before, ds.linearMemoryBytes(), note)
        }
    }

    @Test
    fun `선형 메모리 - 커넥션 24개 기본 cache_size 동시 스캔·정렬, 고정 풀은 시작 뒤로 커지지 않는다`() {
        // 공유 메모리가 커지는 것을 대조군으로 재는 테스트 — 커넥션별 모드(§27)는 커넥션을 닫을 때 메모리째 사라져 해당 없음
        // 공유 linear memory 의 성장을 재는 SHARED 전용 테스트 (기본값은 §44 부터 PER_CONNECTION)
        val rows = 8_000; val conns = 24
        val heapTmp = TempStore.JVM_HEAP
        val d = run(SqliteOptions(memoryMode = MemoryMode.SHARED, tempStore = heapTmp, yieldEveryOps = 1000), rows, conns)
        // §54: 다른 커넥션 캐시가 풀리므로 24 커넥션이 8MiB 풀에 들어간다.
        val f = run(SqliteOptions(memoryMode = MemoryMode.SHARED, tempStore = heapTmp, fixedHeapMiB = 8, yieldEveryOps = 1000), rows, conns)
        println("linear memory (MiB, 시작→적재 후→부하 후): dlmalloc ${d.start / mib}→${d.beforeLoad / mib}→${d.after / mib} (${d.note}) | " +
            "memsys5 8MiB ${f.start / mib}→${f.beforeLoad / mib}→${f.after / mib} (${f.note})")
        assertTrue(d.after - d.start >= 16 * mib, "대조군이 커지지 않음 — 데이터/커넥션이 작다")
        assertEquals(f.start, f.after, "고정 풀인데 선형 메모리가 ${(f.after - f.start) / mib}MiB 커짐")
    }

    @Test
    fun `풀보다 큰 할당은 그 문장만 NOMEM, 커넥션은 계속 쓸 수 있다`() {
        SqliteDataSource(Files.createTempDirectory("fixedheap-nomem"), "n.db",
            SqliteOptions(fixedHeapMiB = 4)).use { ds ->
            val start = ds.linearMemoryBytes()
            ds.getConnection().use { con ->
                val e = assertThrows<Exception> { con.queryLong("SELECT length(randomblob(3 * 1024 * 1024))") }
                assertTrue(generateSequence<Throwable>(e) { it.cause }.any { (it.message ?: "").contains("memory", ignoreCase = true) },
                    "NOMEM 이 아닌 오류: $e")
                assertEquals(1024L * 1024, con.queryLong("SELECT length(randomblob(1024 * 1024))"))
                con.execute("CREATE TABLE x(v)")
                con.execute("INSERT INTO x VALUES (1), (2), (3)")
                assertEquals(6L, con.queryLong("SELECT sum(v) FROM x"))
            }
            assertTrue(ds.cHeapHighwaterBytes() in 1..4 * mib, "C 힙 최고 수위 ${ds.cHeapHighwaterBytes()}")
            assertEquals(start, ds.linearMemoryBytes())
        }
    }

    @Test
    fun `일관성 - 작은 고정 풀에서 동시 쓰기와 읽기, 체크포인트 반복`() {
        // 읽기 4개가 쉬지 않고 도는 가상 스레드라, 캐리어가 4개뿐인 기계(Linux 4 vCPU)에선 busy handler 에서 잠든 쓰기가
        // 다시 올라가지 못해 멈췄다 (§55) — 이런 부하가 쓰라고 있는 것이 yieldEveryOps (§23).
        SqliteDataSource(Files.createTempDirectory("fixedheap-cons"), "c.db",
            SqliteOptions(fixedHeapMiB = 4, yieldEveryOps = 1000)).use { ds ->
            ds.getConnection().use { con ->
                con.execute("CREATE TABLE acct(id INTEGER PRIMARY KEY, bal INTEGER, pad BLOB)")
                con.execute("WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x < 2000) " +
                    "INSERT INTO acct SELECT x, 1000, randomblob(1500) FROM c")
            }
            val total = 2000L * 1000
            val pool = Executors.newFixedThreadPool(6, Thread.ofVirtual().factory())
            try {
                val writers = (0 until 2).map { w ->
                    pool.submit(Callable {
                        ds.getConnection().use { con ->
                            val rnd = java.util.Random(w.toLong())
                            repeat(200) { i ->
                                val a = rnd.nextInt(2000) + 1; val b = rnd.nextInt(2000) + 1; val amt = rnd.nextInt(50)
                                // RESTART 체크포인트가 쓰기 락을 busy_timeout 넘게 쥘 수 있다 — BUSY 면 앱처럼 다시 (§48, JvmPageCacheTest 와 같음)
                                while (runCatching { con.execute("BEGIN IMMEDIATE") }
                                        .onFailure { if ((it as? SqliteNativeException)?.rc != 5) throw it }.isFailure) Thread.sleep(10)
                                con.execute("UPDATE acct SET bal = bal - ?, pad = randomblob(1500) WHERE id = ?", amt, a)
                                con.execute("UPDATE acct SET bal = bal + ?, pad = randomblob(1500) WHERE id = ?", amt, b)
                                con.execute("COMMIT")
                                if (i % 50 == 49) con.queryText("PRAGMA wal_checkpoint(RESTART)")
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
        }
    }
}

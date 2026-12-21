package org.example.sqlite.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals

/** §23: 가상 스레드 4 reader + 4 writer 부하 — progress handler 양보(N) 별 writer 진행·처리량·오버헤드. `-Dsqlol.bench=true`. */
class VtYieldBenchTest {

    private fun load(n: Int): String {
        SqliteDataSource(Files.createTempDirectory("vty"), "y.db", SqliteOptions(yieldEveryOps = n)).use { ds ->
            ds.getConnection().use { it.execute("CREATE TABLE t(id INTEGER PRIMARY KEY, w INTEGER, k INTEGER, pad TEXT)") }
            val wc = (1..4).map { ds.getConnection() }; val rc = (1..4).map { ds.getConnection() }
            val stop = AtomicBoolean(false); val wrote = AtomicLong(); val reads = AtomicLong()
            val pool = Executors.newVirtualThreadPerTaskExecutor()
            val t0 = System.nanoTime()
            val wf = wc.mapIndexed { wi, c -> pool.submit { repeat(300) { k ->
                c.execute("INSERT INTO t(w,k,pad) VALUES (?,?,printf('%.200c','x'))", wi, k); wrote.incrementAndGet() } } }
            val rf = rc.map { c -> pool.submit { while (!stop.get()) {
                c.queryLong("SELECT count(*) FROM (SELECT DISTINCT w, k FROM t)"); reads.incrementAndGet() } } }
            var doneMs = -1.0
            val deadline = t0 + 30_000_000_000L
            while (System.nanoTime() < deadline) {
                if (wf.all { it.isDone }) { doneMs = (System.nanoTime() - t0) / 1e6; break }
                Thread.sleep(10)
            }
            val wroteAt = wrote.get(); val readsAt = reads.get()
            val elapsed = (System.nanoTime() - t0) / 1e9
            stop.set(true)
            wf.forEach { it.get(120, TimeUnit.SECONDS) }; rf.forEach { it.get(120, TimeUnit.SECONDS) }
            pool.close()
            val total = wc[0].queryLong("SELECT count(*) FROM t")
            assertEquals(1200L, total)
            val res = if (doneMs >= 0) "writer 1200건 ${"%.0f".format(doneMs)}ms" else "writer 30초 안에 못 끝냄 (${wroteAt}/1200)"
            val line = "[vty N=$n] $res, 읽기 ${"%.0f".format(readsAt / elapsed)}q/s, 양보 ${yields(ds)}회"
            (wc + rc).forEach { it.close() }
            return line
        }
    }

    /** PER_CONNECTION(기본)은 커넥션마다 런타임이 따로라 [SqliteDataSource.rt] 하나로는 0 만 보인다 — 전부 더한다. */
    private fun yields(ds: SqliteDataSource) = ds.runtimes().sumOf { it.vtYields.sum() }

    private fun overhead(n: Int, virtual: Boolean): Pair<Double, Long> {
        SqliteDataSource(Files.createTempDirectory("vto"), "o.db", SqliteOptions(yieldEveryOps = n)).use { ds ->
            ds.getConnection().use { c ->
                c.execute("CREATE TABLE t(x, y)")
                c.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<100000) INSERT INTO t SELECT i % 1000, i FROM r")
                val q = "SELECT sum(y), count(DISTINCT x) FROM t WHERE y % 3 = 0"
                val body = { repeat(3) { c.queryLong(q) }; val y0 = yields(ds); val t0 = System.nanoTime(); repeat(20) { c.queryLong(q) }
                    (System.nanoTime() - t0) / 1e6 / 20 to (yields(ds) - y0) / 20 }
                return if (virtual) Executors.newVirtualThreadPerTaskExecutor().use { it.submit(body).get() } else body()
            }
        }
    }

    @Test
    fun `가상 스레드 양보 - N 별 writer 진행과 오버헤드`() {
        assumeTrue(java.lang.Boolean.getBoolean("sqlol.bench"))
        println("[vty] carriers=${System.getProperty("jdk.virtualThreadScheduler.parallelism") ?: Runtime.getRuntime().availableProcessors()}")
        for (n in listOf(0, 10_000, 1000, 100)) println(load(n))
        for (n in listOf(0, 10_000, 1000, 100)) {
            val (p, _) = overhead(n, false); val (v, y) = overhead(n, true)
            println("[vty-cost N=$n] 쿼리 1건(10만 행 스캔): 플랫폼 ${"%.2f".format(p)}ms, 가상 ${"%.2f".format(v)}ms (양보 ${y}회/건)")
        }
    }
}

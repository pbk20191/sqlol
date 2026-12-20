package org.example.sqlite.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

/** §27 공유 / 커넥션별 / 커넥션별(스레드 없는 전문화) 비교. `-Dsqlol.bench=true`. */
class MemoryModeBenchTest {
    private val direct = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java).first { it.name == "direct" }
    private fun heap(): Long { repeat(3) { System.gc(); Thread.sleep(50) }; return ManagementFactory.getMemoryMXBean().heapMemoryUsage.used }

    private fun SqliteConnection.retry(sql: String, vararg p: Any?) {
        repeat(500) {
            try { execute(sql, *p); return } catch (e: Exception) {
                runCatching { execute("ROLLBACK") }; Thread.yield()
            }
        }
        error("retry 고갈")
    }

    private fun openMany(ds: SqliteDataSource): Triple<Double, Long, Long> {
        val t = System.nanoTime()
        val cs = (1..20).map { ds.getConnection() }
        val openMs = (System.nanoTime() - t) / 1e6 / 20
        val r = Triple(openMs, heap(), direct.memoryUsed)
        cs.forEach { it.close() }
        return r
    }

    private fun bench(mode: MemoryMode, lm: LinearMemory? = null): List<String> {
        val out = ArrayList<String>()
        SqliteDataSource(Files.createTempDirectory("mm"), "m.db", SqliteOptions(memoryMode = mode, linearMemory = lm)).use { ds ->
            ds.getConnection().use { c ->
                c.execute("CREATE TABLE t(id INTEGER PRIMARY KEY, w INTEGER, k INTEGER, pad TEXT)")
                c.execute("CREATE TABLE big(x, pad)")
                c.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<200000) INSERT INTO big SELECT (i*7919)%200003, printf('%.60c','x') FROM r")
            }
            // 커넥션 열기 비용·커넥션당 힙
            val h0 = heap(); val d0 = direct.memoryUsed
            val (openMs, h1, d1) = openMany(ds)
            val h2 = heap()
            var t: Long
            out += "열기 ${"%.1f".format(openMs)}ms/개, 커넥션 20개 힙 +${(h1 - h0) shr 20}MiB direct +${(d1 - d0) shr 20}MiB, 닫은 뒤 힙 ${(h2 - h0) shr 20}MiB"
            ds.getConnection().use { c ->
                repeat(2000) { c.queryLong("SELECT pad IS NULL FROM big WHERE rowid = ?", 1 + it * 97L) }
                t = System.nanoTime()
                repeat(20000) { c.queryLong("SELECT pad IS NULL FROM big WHERE rowid = ?", 1 + it * 97L % 200000) }
                out += "점 조회 ${"%.1f".format((System.nanoTime() - t) / 1e3 / 20000)}µs"
                t = System.nanoTime()
                repeat(3) { assertEquals(200000L, c.queryLong("SELECT count(*) FROM (SELECT x FROM big ORDER BY x)")) }
                out += "20만 행 정렬 ${"%.0f".format((System.nanoTime() - t) / 1e6 / 3)}ms"
            }
            for ((w, r) in listOf(4 to 4, 1 to 8)) {
                val wc = (1..w).map { ds.getConnection().also { it.execute("PRAGMA busy_timeout=5000") } }
                val rc = (1..r).map { ds.getConnection() }
                wc[0].execute("DELETE FROM t")
                val per = 1000 / w
                val stop = AtomicBoolean(false); val reads = AtomicLong(); val go = CountDownLatch(1)
                val wt = wc.mapIndexed { wi, c -> thread { go.await(); repeat(per) { k -> c.retry("INSERT INTO t(w,k,pad) VALUES (?,?,printf('%.200c','x'))", wi, k) } } }
                val rt = rc.mapIndexed { ri, c -> thread { go.await(); var i = 0L
                    while (!stop.get()) { c.queryLong("SELECT pad IS NULL FROM big WHERE rowid = ?", 1 + (i++ * 7919 + ri) % 200000); reads.incrementAndGet() } } }
                t = System.nanoTime(); go.countDown()
                wt.forEach { it.join() }
                val sec = (System.nanoTime() - t) / 1e9
                val rq = reads.get()
                stop.set(true); rt.forEach { it.join() }
                assertEquals((per * w).toLong(), wc[0].queryLong("SELECT count(*) FROM t"))
                out += "${w}w+${r}r 쓰기 ${"%.0f".format(per * w / sec)}tx/s 읽기 ${"%.0f".format(rq / sec)}q/s"
                (wc + rc).forEach { it.close() }
            }
        }
        return out
    }

    private fun openAndClose(ds: SqliteDataSource): Long {
        val cs = (1..20).map { ds.getConnection().also { c -> c.queryLong("SELECT count(*) FROM t") } }
        val h = heap()
        cs.forEach { it.close() }
        return h
    }

    @Test
    fun `회수만`() {
        assumeTrue(System.getProperty("sqlol.bench") == "true")
        for (m in MemoryMode.entries) SqliteDataSource(Files.createTempDirectory("mr"), "r.db", SqliteOptions(memoryMode = m)).use { ds ->
            ds.getConnection().use { it.execute("CREATE TABLE t(x)") }
            val h0 = heap()
            val h1 = openAndClose(ds)   // 커넥션 참조는 이 함수 안에만 (지역 변수가 닫은 메모리를 붙잡지 않게)
            val h2 = heap()
            println("[reclaim $m] 커넥션 20개 열면 힙 +${(h1 - h0) shr 20}MiB, 닫으면 +${(h2 - h0) shr 20}MiB, 런타임 ${ds.runtimes().size}개")
        }
    }

    @Test
    fun `메모리 모드 비교`() {
        assumeTrue(System.getProperty("sqlol.bench") == "true")
        // 셀 = 모드[:메모리], `-Dsqlol.benchCells=SHARED:HEAP,PER_CONNECTION` (없으면 세 모드의 기본 메모리)
        val cells = (System.getProperty("sqlol.benchCells")?.split(',') ?: MemoryMode.entries.map { it.name })
            .map { c -> c.split(':').let { MemoryMode.valueOf(it[0]) to it.getOrNull(1)?.let(LinearMemory::valueOf) } }
            .filter { (m, _) -> !(java.lang.Boolean.getBoolean("sqlol.nativeLocking") && m.singleThreaded) }
        cells.forEach { (m, lm) -> bench(m, lm) }   // 워밍업
        for ((m, lm) in cells) println("[mode $m ${lm ?: "기본"} native=${java.lang.Boolean.getBoolean("sqlol.nativeLocking")}] " + bench(m, lm).joinToString(" | "))
    }
}

package org.example.sqlite.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.Test

/** §22 측정: 워커 커넥션 N개를 열었을 때 워커 스레드 수·힙, 동시 처리량. `-Dsqlol.bench=true`. */
class WorkerThreadBenchTest {

    private fun workerThreads(): Int {
        val f = Files.createTempFile("td", ".json"); Files.delete(f)
        ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean::class.java)
            .dumpThreads(f.toString(), com.sun.management.HotSpotDiagnosticMXBean.ThreadDumpFormat.JSON)
        return Regex("\"name\": \"sqlite-worker-").findAll(Files.readString(f)).count().also { Files.delete(f) }
    }

    private fun heap(): Long { repeat(3) { System.gc(); Thread.sleep(50) }; return ManagementFactory.getMemoryMXBean().heapMemoryUsage.used }

    @Test
    fun `워커 스레드 수와 처리량`() {
        assumeTrue(java.lang.Boolean.getBoolean("sqlol.bench"))
        SqliteDataSource(Files.createTempDirectory("wtb"), "t.db").use { ds ->
            ds.getConnection().use { c ->
                c.execute("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
                c.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<10000) INSERT INTO t SELECT i, printf('%.50c','x') FROM r")
            }
            val t0 = workerThreads(); val h0 = heap()
            val ts0 = System.nanoTime()
            val cons = (1..64).map { ds.getConnection() }
            val openMs = (System.nanoTime() - ts0) / 1e6
            val t1 = workerThreads(); val h1 = heap()
            println("[wt] 커넥션 64개: 워커 스레드 $t0 → $t1, 힙 +${(h1 - h0) / 1024}KiB (커넥션당 ${(h1 - h0) / 64 / 1024}KiB), 여는 데 ${"%.0f".format(openMs)}ms")
            repeat(2) { round ->
                val pool = Executors.newFixedThreadPool(8)
                val start = System.nanoTime()
                cons.take(8).mapIndexed { i, c -> pool.submit {
                    for (k in 0 until 3000) c.queryLong("SELECT length(v) FROM t WHERE id = ?", 1 + (k * 31 + i) % 10000)
                    for (k in 0 until 100) c.execute("UPDATE t SET v = ? WHERE id = ?", "y$k", 1 + (k * 97 + i) % 10000)
                } }.forEach { it.get() }
                pool.shutdown()
                val ms = (System.nanoTime() - start) / 1e6
                println("[wt] 라운드 $round: 8 스레드 × (조회 3000 + 갱신 100) ${"%.0f".format(ms)}ms, 조회 ${"%.0f".format(8 * 3000 / (ms / 1000))}q/s 기준")
            }
            val ts1 = System.nanoTime()
            cons.forEach { it.close() }
            println("[wt] 64개 닫는 데 ${"%.0f".format((System.nanoTime() - ts1) / 1e6)}ms, 닫은 뒤 워커 스레드 ${workerThreads()}")
        }
    }
}

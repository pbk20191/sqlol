package org.example.sqlite.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.lang.management.ManagementFactory
import java.nio.file.Files
import jdk.jfr.Recording
import kotlin.test.Test

/**
 * §58: 쓰기 혼자 — 자동 커밋 INSERT 의 처리량·트랜잭션당 CPU 와, JFR 표본(1ms)으로 본 CPU 분류. `-Dsqlol.bench=true`.
 * 스레드 덤프 표본(ThreadMXBean) 대신 JFR 을 쓰는 건 CPU 가 모자랄 때 safepoint 표본이 결과를 왜곡해서다 (§58).
 * 패딩을 `printf` 로 만들어 `sqlite3_str_vappendf` 가 ~11% 를 차지한다 — 부하의 몫이지 sqlol 의 비용이 아니다.
 */
class WriterProfileBenchTest {
    @Test
    fun profile() {
        assumeTrue(System.getProperty("sqlol.bench") == "true")
        val mode = MemoryMode.valueOf(System.getProperty("sqlol.memoryMode") ?: "PER_CONNECTION")
        val dir = Files.createTempDirectory("prof")
        SqliteDataSource(dir, "m.db", SqliteOptions(memoryMode = mode)).use { ds ->
            ds.getConnection().use { it.execute("CREATE TABLE t(id INTEGER PRIMARY KEY, w INTEGER, k INTEGER, pad TEXT)") }
            ds.getConnection().use { c ->
                var k = 0
                fun burst(ms: Long): Int { val end = System.nanoTime() + ms * 1_000_000; var n = 0
                    while (System.nanoTime() < end) { c.execute("INSERT INTO t(w,k,pad) VALUES (?,?,printf('%.200c','x'))", 0, k++); n++ }; return n }
                burst(4000)   // 워밍업 (JIT)
                val tmx = ManagementFactory.getThreadMXBean()
                val jfr = dir.resolve("w.jfr")
                val rec = Recording()
                rec.enable("jdk.ExecutionSample").withPeriod(java.time.Duration.ofMillis(1))
                rec.enable("jdk.NativeMethodSample").withPeriod(java.time.Duration.ofMillis(1))
                rec.enable("jdk.GarbageCollection")
                rec.start()
                val cpu0 = tmx.currentThreadCpuTime; val t0 = System.nanoTime()
                val n = burst(10_000)
                val sec = (System.nanoTime() - t0) / 1e9; val cpu = (tmx.currentThreadCpuTime - cpu0) / 1e9
                rec.stop(); rec.dump(jfr); rec.close()
                println("[prof $mode] ${"%.0f".format(n / sec)} tx/s, CPU ${"%.0f".format(100 * cpu / sec)}%, ${"%.1f".format(cpu * 1e6 / n)}µs CPU/tx, " +
                    "wal ${Files.size(dir.resolve("m.db-wal")) / 1024}KiB")
                JfrReport.print(jfr, Thread.currentThread().name)
            }
        }
    }
}

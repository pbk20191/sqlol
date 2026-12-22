package org.example.sqlite.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import jdk.jfr.Recording
import java.lang.management.ManagementFactory
import java.nio.file.Files
import kotlin.test.Test

/** §61: 읽기 혼자 — 부하별 1회 비용과 JFR 표본(1ms) CPU 분류. `-Dsqlol.bench=true`. */
class ReaderProfileBenchTest {
    @Test
    fun profile() {
        assumeTrue(System.getProperty("sqlol.bench") == "true")
        val dir = Files.createTempDirectory("rprof")
        SqliteDataSource(dir, "r.db", SqliteOptions()).use { ds ->
            ds.getConnection().use { c ->
                c.execute("CREATE TABLE big(id INTEGER PRIMARY KEY, x INTEGER, name TEXT, pad TEXT)")
                c.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<200000) " +
                    "INSERT INTO big SELECT i, (i*7919)%200003, 'name-'||i, printf('%.60c','x') FROM r")
                c.execute("CREATE INDEX big_name ON big(name)")
                var i = 0L
                fun id() = 1 + (i++ * 7919) % 200000
                c.prepare("SELECT x FROM big WHERE id = ?").use { ps ->
                    c.prepare("SELECT x FROM big WHERE name = ?").use { byName ->
                        run(dir, "점 조회 (매번 SQL)", "회") { c.queryLong("SELECT x FROM big WHERE id = ?", id()) }
                        run(dir, "점 조회 (prepared)", "회") { ps.set(1, id()); ps.queryLong() }
                        run(dir, "텍스트 인덱스 조회 (prepared)", "회") { byName.set(1, "name-${id()}"); byName.queryLong() }
                    }
                }
                c.prepare("SELECT id, x, name, pad FROM big WHERE id BETWEEN ? AND ?").use { rows ->
                    run(dir, "행 200개 가져오기 (4열)", "회") { val a = id(); rows.setAll(a, a + 199); rows.query().size }
                }
                run(dir, "전체 스캔 20만 행 sum", "회") { c.queryLong("SELECT sum(x) FROM big") }
                run(dir, "정렬 20만 행", "회") { c.queryLong("SELECT count(*) FROM (SELECT x, pad FROM big ORDER BY x)") }
            }
        }
    }

    private fun run(dir: java.nio.file.Path, name: String, unit: String, op: () -> Unit) {
        fun burst(ms: Long): Int { val end = System.nanoTime() + ms * 1_000_000; var n = 0; while (System.nanoTime() < end) { op(); n++ }; return n }
        burst(4000)
        val jfr = dir.resolve("r.jfr"); val rec = Recording()
        rec.enable("jdk.ExecutionSample").withPeriod(java.time.Duration.ofMillis(1))
        rec.enable("jdk.NativeMethodSample").withPeriod(java.time.Duration.ofMillis(1))
        rec.enable("jdk.GarbageCollection")
        rec.start()
        val tmx = ManagementFactory.getThreadMXBean()
        val cpu0 = tmx.currentThreadCpuTime; val n = burst(6000); val cpu = tmx.currentThreadCpuTime - cpu0
        rec.stop(); rec.dump(jfr); rec.close()
        println("[read] $name: ${"%.2f".format(cpu / 1e3 / n)}µs CPU/$unit")
        JfrReport.print(jfr, Thread.currentThread().name)
    }
}

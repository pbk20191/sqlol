package org.example.sqlite.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

/**
 * 문자열 위주 쿼리 끝단 벤치 (BUILD.md §18) — 텍스트 바인딩 INSERT + 텍스트 컬럼 SELECT.
 * 평소엔 건너뜀: `./gradlew :modules:sqlite:test --tests TextQueryBenchTest -Dsqlol.bench=true --info`
 */
class TextQueryBenchTest {
    @Test
    fun bench() {
        assumeTrue(System.getProperty("sqlol.bench") == "true", "벤치는 -Dsqlol.bench=true 일 때만")
        SqliteDataSource(Files.createTempDirectory("textbench"), "t.db").use { ds ->
            ds.getConnection().use { con ->
                con.execute("CREATE TABLE t(id INTEGER PRIMARY KEY, a TEXT, b TEXT, c TEXT)")
                val rows = 20_000
                fun insert() {
                    con.execute("BEGIN")
                    con.prepare("INSERT INTO t(a, b, c) VALUES (?, ?, ?)").use { ps ->
                        for (i in 0 until rows) ps.setAll("name-$i", "user$i@example.com", "주소 $i 번지 " + "x".repeat(i % 80)).execute()
                    }
                    con.execute("COMMIT")
                }
                fun select(): Int = con.query("SELECT a, b, c FROM t").sumOf { it.getText(0).length + it.getText(1).length + it.getText(2).length }
                fun selectGc(): Int = con.queryGc("SELECT a, b, c FROM t").sumOf { it.getText(0).length + it.getText(1).length + it.getText(2).length }
                var bestIns = Long.MAX_VALUE; var bestSel = Long.MAX_VALUE; var bestGc = Long.MAX_VALUE; var sink = 0
                repeat(5) { k ->
                    con.execute("DELETE FROM t")
                    val t0 = System.nanoTime(); insert(); val t1 = System.nanoTime()
                    sink += select(); val t2 = System.nanoTime()
                    sink += selectGc(); val t3 = System.nanoTime()
                    if (k > 0) { bestIns = minOf(bestIns, t1 - t0); bestSel = minOf(bestSel, t2 - t1); bestGc = minOf(bestGc, t3 - t2) }
                }
                println("BENCH text e2e: INSERT ${rows}행×3텍스트 ${bestIns / 1_000_000}ms, SELECT ${bestSel / 1_000_000}ms, SELECT(GC 경로) ${bestGc / 1_000_000}ms (sink=$sink)")
            }
        }
    }
}

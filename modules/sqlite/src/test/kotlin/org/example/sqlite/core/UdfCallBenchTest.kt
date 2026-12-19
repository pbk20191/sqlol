package org.example.sqlite.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

/** 스칼라 UDF 호출당 비용 (BUILD.md §19). 평소엔 건너뜀: `-Dsqlol.bench=true`. */
class UdfCallBenchTest {
    /** 수동 벤치: `-Dsqlol.bench=true` — 스칼라 UDF 호출당 비용. */
    @Test
    fun bench() {
        assumeTrue(System.getProperty("sqlol.bench") == "true", "벤치는 -Dsqlol.bench=true 일 때만")
        SqliteDataSource(Files.createTempDirectory("udfbench"), "b.db").use { ds ->
            ds.getConnection().use { con ->
                con.createFunction("f", 1) { a -> a.getLong(0) + 1 }
                val n = 300_000
                val sql = "WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x < $n) SELECT sum(f(x)) FROM c"
                var best = Long.MAX_VALUE
                repeat(6) {
                    val t0 = System.nanoTime()
                    con.queryLong(sql)
                    best = minOf(best, System.nanoTime() - t0)
                }
                var base = Long.MAX_VALUE
                val plain = "WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x < $n) SELECT sum(x+1) FROM c"
                repeat(6) {
                    val t0 = System.nanoTime()
                    con.queryLong(plain)
                    base = minOf(base, System.nanoTime() - t0)
                }
                println("BENCH udf: ${n}회 ${best / 1_000_000}ms, UDF 없는 같은 쿼리 ${base / 1_000_000}ms → UDF 1회 ${(best - base) / n}ns")
            }
        }
    }
}

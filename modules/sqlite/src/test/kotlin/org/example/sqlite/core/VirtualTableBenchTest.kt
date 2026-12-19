package org.example.sqlite.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/** BUILD.md §30 측정 — 가상 테이블 행당 경계 비용. `-Dsqlol.bench=true`. */
class VirtualTableBenchTest {
    @Test
    fun `테이블 값 함수 100만 행 vs 재귀 CTE, 컬렉션 vs 실제 테이블`() {
        assumeTrue(System.getProperty("sqlol.bench") == "true")
        SqliteDataSource(Files.createTempDirectory("vtb"), "b.db").use { ds ->
            ds.getConnection().use { con ->
                con.createTableFunction("range", listOf("value"), listOf(TableParam("a"), TableParam("b"))) { a ->
                    val lo = a.getLong(0); val hi = a.getLong(1)
                    Iterable { object : Iterator<Array<Any?>> {
                        var i = lo
                        override fun hasNext() = i <= hi
                        override fun next() = arrayOf<Any?>(i++)
                    } }
                }
                val n = 1_000_000L
                val list = (1..n).toList()
                con.createCollectionTable("nums", list, listOf(column<Long>("v") { it }))
                con.execute("CREATE TABLE real(v INTEGER)")
                con.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i < $n) INSERT INTO real SELECT i FROM r")
                fun time(label: String, sql: String) {
                    repeat(2) { assertEquals(n * (n + 1) / 2, con.queryLong(sql)) }   // 워밍업
                    val t0 = System.nanoTime()
                    repeat(3) { con.queryLong(sql) }
                    val ns = (System.nanoTime() - t0) / 3.0 / n
                    println("[vtab bench] %-28s %6.0f ms  %6.1f ns/row".format(label, ns * n / 1e6, ns))
                }
                time("range(1, 1e6) TVF", "SELECT sum(value) FROM range(1, $n)")
                time("recursive CTE", "WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i < $n) SELECT sum(i) FROM r")
                time("collection table (List)", "SELECT sum(v) FROM nums")
                time("real table", "SELECT sum(v) FROM real")
            }
        }
    }
}

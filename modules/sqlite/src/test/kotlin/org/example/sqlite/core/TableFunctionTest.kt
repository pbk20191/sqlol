package org.example.sqlite.core

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** BUILD.md §30 — 람다 테이블 값 함수 (`SELECT * FROM range(1, 10)`). */
class TableFunctionTest {
    private fun <T> withConn(body: (SqliteConnection) -> T): T =
        SqliteDataSource(Files.createTempDirectory("tvf"), "t.db").use { ds -> ds.getConnection().use(body) }

    private fun SqliteConnection.range() = createTableFunction(
        "range",
        columns = listOf("value"),
        params = listOf(TableParam("start"), TableParam("stop"), TableParam("step", default = 1L)),
    ) { a ->
        val (start, stop, step) = Triple(a.getLong(0), a.getLong(1), a.getLong(2))
        generateSequence(start) { it + step }.takeWhile { it <= stop }.map { arrayOf<Any?>(it) }.asIterable()
    }

    @Test
    fun `인자로 행을 만든다 - 기본값 파라미터 포함`() = withConn { con ->
        con.range()
        assertEquals(5050L, con.queryLong("SELECT sum(value) FROM range(1, 100)"))
        assertEquals(listOf(0L, 5L, 10L), con.query("SELECT value FROM range(0, 10, 5)").map { it.getLong(0) })
    }

    @Test
    fun `조인 인자 - 다른 테이블의 컬럼을 인자로`() = withConn { con ->
        con.range()
        con.execute("CREATE TABLE t(a, b)")
        con.execute("INSERT INTO t VALUES (1, 3), (10, 12)")
        val rows = con.query("SELECT a, value FROM t, range(t.a, t.b) ORDER BY a, value").map { "${it.getLong(0)}:${it.getLong(1)}" }
        assertEquals(listOf("1:1", "1:2", "1:3", "10:10", "10:11", "10:12"), rows)
    }

    @Test
    fun `히든 컬럼으로 받은 인자를 조회할 수 있다`() = withConn { con ->
        con.range()
        val r = con.query("SELECT start, stop, step FROM range(2, 4) LIMIT 1").single()
        assertEquals(listOf(2L, 4L, 1L), listOf(r.getLong(0), r.getLong(1), r.getLong(2)))
    }

    @Test
    fun `필수 인자 누락은 알아볼 수 있는 오류`() = withConn { con ->
        con.range()
        val e = assertFailsWith<Exception> { con.query("SELECT * FROM range(1)") }
        assertTrue(e.message.orEmpty().contains("range") && e.message.orEmpty().contains("stop"), e.message)
    }

    @Test
    fun `람다 예외는 SQL 오류, 커넥션은 계속 쓸 수 있다`() = withConn { con ->
        con.createTableFunction("boom", listOf("x"), listOf(TableParam("n"))) { a ->
            Iterable { iterator { yield(arrayOf<Any?>(1L)); error("boom at ${a.getLong(0)}") } }
        }
        assertTrue(assertFailsWith<Exception> { con.query("SELECT x FROM boom(7)") }.message.orEmpty().contains("boom at 7"))
        assertEquals(1L, con.queryLong("SELECT 1"))
    }
}

package org.example.sqlite.core

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** BUILD.md §30 — Kotlin 컬렉션을 SQL 테이블로 (라이브 읽기 / 트랜잭션을 지키는 쓰기). */
class CollectionTableTest {
    data class P(val name: String, val age: Long)

    private fun <T> withConn(body: (SqliteConnection) -> T): T =
        SqliteDataSource(Files.createTempDirectory("ct"), "c.db").use { ds -> ds.getConnection().use(body) }

    private val pCols = listOf(column<P>("name", "TEXT") { it.name }, column<P>("age", "INTEGER") { it.age })
    private fun toP(v: List<Any?>) = P(v[0] as String, v[1] as Long)

    @Test
    fun `읽기 전용 - 조건·정렬, 원본이 바뀌면 다음 쿼리에 보인다`() = withConn { con ->
        val people = mutableListOf(P("kim", 40), P("lee", 25), P("park", 33))
        con.createCollectionTable("people", people, pCols)
        assertEquals(listOf("kim", "park"), con.query("SELECT name FROM people WHERE age > 30 ORDER BY name").map { it.getText(0) })
        people += P("choi", 50)
        assertEquals(listOf("choi", "kim", "park"), con.query("SELECT name FROM people WHERE age > 30 ORDER BY name").map { it.getText(0) })
        assertTrue(assertFailsWith<Exception> { con.execute("DELETE FROM people") }.message.orEmpty().contains("read-only"))
    }

    @Test
    fun `실제 테이블과 JOIN`() = withConn { con ->
        con.createCollectionTable("people", listOf(P("kim", 40), P("lee", 25)), pCols)
        con.execute("CREATE TABLE dept(name TEXT, d TEXT)")
        con.execute("INSERT INTO dept VALUES ('kim', 'dev'), ('lee', 'ops')")
        assertEquals(listOf("kim:dev:40", "lee:ops:25"),
            con.query("SELECT p.name, d.d, p.age FROM people p JOIN dept d USING(name) ORDER BY p.name")
                .map { "${it.getText(0)}:${it.getText(1)}:${it.getLong(2)}" })
    }

    @Test
    fun `쓰기 - INSERT·UPDATE·DELETE 가 맵에 반영, rowid EQ 는 키 조회`() = withConn { con ->
        val m = linkedMapOf(1L to P("kim", 40))
        con.createCollectionTable("kv", m, pCols, ::toP)
        con.execute("INSERT INTO kv(name, age) VALUES ('lee', 25)")
        assertEquals(2L, con.queryLong("SELECT last_insert_rowid()"))
        con.execute("INSERT INTO kv(rowid, name, age) VALUES (10, 'park', 33)")
        con.execute("UPDATE kv SET age = 41 WHERE name = 'kim'")
        con.execute("DELETE FROM kv WHERE rowid = 2")
        assertEquals(mapOf(1L to P("kim", 41), 10L to P("park", 33)), m)
        assertEquals("park", con.queryText("SELECT name FROM kv WHERE rowid = 10"))
        val plan = con.query("EXPLAIN QUERY PLAN SELECT name FROM kv WHERE rowid = 10").joinToString { it.getText(3).orEmpty() }
        assertTrue(plan.contains("VIRTUAL TABLE INDEX 1:"), plan)
    }

    @Test
    fun `rowid 충돌은 UNIQUE 오류, 맵은 그대로`() = withConn { con ->
        val m = linkedMapOf(1L to P("kim", 40), 2L to P("lee", 25))
        con.createCollectionTable("kv", m, pCols, ::toP)
        assertTrue(assertFailsWith<Exception> { con.execute("INSERT INTO kv(rowid, name, age) VALUES (1, 'x', 1)") }
            .message.orEmpty().contains("UNIQUE"))
        assertFailsWith<Exception> { con.execute("UPDATE kv SET rowid = 2 WHERE rowid = 1") }
        assertFailsWith<Exception> { con.execute("UPDATE kv SET rowid = rowid + 1") }
        assertEquals(mapOf(1L to P("kim", 40), 2L to P("lee", 25)), m)
        con.execute("UPDATE kv SET rowid = 5 WHERE rowid = 1")   // 빈 키로 옮기기는 된다
        assertEquals(mapOf(5L to P("kim", 40), 2L to P("lee", 25)), m)
    }

    @Test
    fun `ROLLBACK·ROLLBACK TO 면 맵이 되돌아간다`() = withConn { con ->
        val m = linkedMapOf(1L to P("kim", 40))
        con.createCollectionTable("kv", m, pCols, ::toP)
        con.execute("BEGIN; INSERT INTO kv(name, age) VALUES ('lee', 25); UPDATE kv SET age = 1; ROLLBACK")
        assertEquals(mapOf(1L to P("kim", 40)), m)
        con.execute("BEGIN; INSERT INTO kv(name, age) VALUES ('lee', 25); SAVEPOINT s; DELETE FROM kv; ROLLBACK TO s; RELEASE s; COMMIT")
        assertEquals(mapOf(1L to P("kim", 40), 2L to P("lee", 25)), m)
    }

    @Test
    fun `다중 행 문장이 중간에 실패하면 그 문장만 되돌린다`() = withConn { con ->
        val m = linkedMapOf(1L to P("kim", 40))
        con.createCollectionTable("kv", m, pCols) { v -> if (v[0] == "n3") error("bad row") else toP(v) }
        con.execute("CREATE TABLE src(n TEXT, a INTEGER)")
        con.execute("INSERT INTO src VALUES ('n1', 1), ('n2', 2), ('n3', 3), ('n4', 4)")
        // 자동 커밋: 문장 전체가 롤백
        assertFailsWith<Exception> { con.execute("INSERT INTO kv(name, age) SELECT n, a FROM src") }
        assertEquals(mapOf(1L to P("kim", 40)), m)
        // 명시적 트랜잭션: 실패한 문장만 되돌리고 앞 문장은 남는다 (문장 단위 세이브포인트)
        con.execute("BEGIN")
        con.execute("INSERT INTO kv(name, age) VALUES ('ok', 7)")
        assertFailsWith<Exception> { con.execute("INSERT INTO kv(name, age) SELECT n, a FROM src") }
        con.execute("COMMIT")
        assertEquals(mapOf(1L to P("kim", 40), 2L to P("ok", 7)), m)
    }
}

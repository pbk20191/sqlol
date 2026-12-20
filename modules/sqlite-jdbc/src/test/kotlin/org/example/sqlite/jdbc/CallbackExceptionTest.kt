package org.example.sqlite.jdbc

import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 훅·콜레이션 콜백이 던진 예외 (리뷰 2026-12-19, archive/wasmgc-bridge 6a201bc 에서 이식 §48) — wasm 프레임을 관통시키지 않고 그 문장의 SQLException 으로.
 * 전에는 db 뮤텍스를 쥐고 스택 포인터가 어긋난 채 풀렸다.
 */
class CallbackExceptionTest {
    private val url = "jdbc:sqlite:" + Files.createTempDirectory("cbex").resolve("a.db")

    private fun conn() = DriverManager.getConnection(url) as SQLiteConnection

    @Test
    fun `progress handler 예외`() {
        conn().use { c ->
            c.createStatement().use { it.execute("CREATE TABLE IF NOT EXISTS t(x)") }
            ProgressHandler.setHandler(c, 1, object : ProgressHandler() {
                override fun progress(): Int = throw IllegalStateException("진행 중 오류")
            })
            repeat(2000) {   // 매번 예외 — 전에는 스택 포인터가 조금씩 밀려 결국 깨졌다
                val e = assertFailsWith<SQLException> { c.createStatement().use { it.executeQuery("SELECT count(*) FROM t").next() } }
                assertTrue(e.message!!.contains("진행 중 오류"), e.message)
            }
            ProgressHandler.clearHandler(c)
            c.createStatement().use { assertTrue(it.executeQuery("SELECT 1").next()) }
            // 다른 커넥션이 그 db 를 막힘 없이 쓴다 (뮤텍스가 풀려 있다)
            val ex = Executors.newSingleThreadExecutor()
            try {
                ex.submit { conn().use { o -> o.createStatement().use { it.executeUpdate("INSERT INTO t VALUES(1)") } } }.get(20, TimeUnit.SECONDS)
            } finally { ex.shutdownNow() }
        }
    }

    @Test
    fun `update listener 와 콜레이션 예외`() {
        conn().use { c ->
            c.createStatement().use { it.execute("CREATE TABLE IF NOT EXISTS u(x)") }
            val bad = object : SQLiteUpdateListener {
                override fun onUpdate(type: SQLiteUpdateListener.Type, database: String, table: String, rowId: Long) =
                    throw IllegalArgumentException("리스너 오류")
            }
            c.addUpdateListener(bad)
            val e = assertFailsWith<SQLException> { c.createStatement().use { it.executeUpdate("INSERT INTO u VALUES(1)") } }
            assertTrue(e.message!!.contains("리스너 오류"), e.message)
            c.removeUpdateListener(bad)
            Collation.create(c, "BAD", object : Collation() {
                override fun xCompare(str1: String, str2: String): Int = throw NullPointerException("비교 오류")
            })
            c.createStatement().use { it.executeUpdate("INSERT INTO u VALUES('b'),('c')") }
            repeat(200) {
                assertFailsWith<SQLException> { c.createStatement().use { it.executeQuery("SELECT x FROM u ORDER BY x COLLATE BAD").next() } }
            }
            assertEquals(3, c.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM u").let { it.next(); it.getInt(1) } })
        }
    }
}

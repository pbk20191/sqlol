package org.example.sqlite.jdbc

import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** §49 JDBC 에서 스레드 인터럽트 — SQLException(SQLITE_INTERRUPT), 커넥션은 계속 쓰고 close 도 된다. */
class InterruptJdbcTest {
    @Test
    fun `쿼리 도중 인터럽트`() {
        val db = Files.createTempDirectory("jintr").resolve("a.db")
        DriverManager.getConnection("jdbc:sqlite:$db").use { c ->
            val started = CountDownLatch(1)
            val err = AtomicReference<Throwable?>()
            val flag = AtomicReference<Boolean>()
            val after = AtomicReference<Int>()
            val t = Thread {
                c.createStatement().use { st ->
                    started.countDown()
                    err.set(runCatching {
                        st.executeQuery("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i < 2000000000) SELECT count(*) FROM r")
                            .use { it.next() }
                    }.exceptionOrNull())
                    flag.set(Thread.interrupted())
                    after.set(st.executeQuery("SELECT 7").use { it.next(); it.getInt(1) })
                }
            }
            t.start(); started.await(); Thread.sleep(300); t.interrupt(); t.join(30_000)
            assertTrue(!t.isAlive, "인터럽트 뒤 쿼리가 끝나지 않음")
            val e = err.get()
            assertTrue(e is SQLException && (e.errorCode == 9 || e.message.orEmpty().contains("interrupt", true)), "SQLITE_INTERRUPT 여야 함: $e")
            assertEquals(true, flag.get())
            assertEquals(7, after.get())
        }
    }

    @Test
    fun `인터럽트된 스레드도 커넥션을 닫을 수 있다`() {
        val db = Files.createTempDirectory("jintr2").resolve("b.db")
        val c = DriverManager.getConnection("jdbc:sqlite:$db")
        c.createStatement().use { it.executeUpdate("CREATE TABLE t(x)") }
        Thread.currentThread().interrupt()
        try {
            c.close()
            assertTrue(Thread.interrupted(), "플래그는 남는다")
        } finally {
            Thread.interrupted()
        }
        DriverManager.getConnection("jdbc:sqlite:$db").use { again ->
            assertEquals(0, again.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM t").use { it.next(); it.getInt(1) } })
        }
    }
}

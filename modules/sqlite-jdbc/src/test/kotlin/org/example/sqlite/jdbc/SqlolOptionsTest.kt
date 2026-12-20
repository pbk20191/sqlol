package org.example.sqlite.jdbc

import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** JDBC URL·Properties 의 `sqlol.*` 옵션 (§48, [SqlolProperties]). */
class SqlolOptionsTest {

    @Test
    fun `URL 옵션이 런타임에 간다 - NATIVE 락만 -shm 파일을 만든다`() {
        val dir = Files.createTempDirectory("sqlolopt")
        for ((name, locking, shmOnDisk) in listOf(Triple("n.db", "NATIVE", true), Triple("j.db", "jvm", false))) {
            DriverManager.getConnection("jdbc:sqlite:${dir.resolve(name)}?journal_mode=WAL&sqlol.locking=$locking&sqlol.memoryMode=SHARED").use { c ->
                c.createStatement().use { it.executeUpdate("CREATE TABLE t(x)"); it.executeUpdate("INSERT INTO t VALUES(1)") }
                assertEquals(shmOnDisk, Files.exists(dir.resolve("$name-shm")), "sqlol.locking=$locking")
            }
        }
    }

    @Test
    fun `정적 확장 고르기 - sqlol extensions`() {
        val dir = Files.createTempDirectory("sqlolopt-ext")
        fun scalar(url: String, sql: String): String? = DriverManager.getConnection(url).use { c ->
            c.createStatement().use { st -> st.executeQuery(sql).let { it.next(); it.getString(1) } }
        }
        // 기본 = CSV 를 뺀 전부 (§47)
        assertEquals("1", scalar("jdbc:sqlite:${dir.resolve("d.db")}", "SELECT 'a1' REGEXP '[0-9]'"))
        // NONE = 순정 SQLite
        assertFailsWith<SQLException> { scalar("jdbc:sqlite:${dir.resolve("n.db")}?sqlol.extensions=NONE", "SELECT uuid()") }
        // 이름 목록
        val url = "jdbc:sqlite:${dir.resolve("s.db")}?sqlol.extensions=regexp,UUID"
        assertEquals(36, scalar(url, "SELECT uuid()")!!.length)
        assertFailsWith<SQLException> { scalar(url, "SELECT decimal_add('1','2')") }
        // DEFAULT + CSV
        assertEquals("3", scalar("jdbc:sqlite:${dir.resolve("c.db")}?sqlol.extensions=DEFAULT,CSV",
            "SELECT decimal_add('1','2')"))
        assertFailsWith<SQLException> { DriverManager.getConnection("jdbc:sqlite:${dir.resolve("x.db")}?sqlol.extensions=VEC").close() }
    }

    @Test
    fun `모르는 키와 잘못된 값은 SQLException`() {
        val db = Files.createTempDirectory("sqlolopt-bad").resolve("a.db")
        val e1 = assertFailsWith<SQLException> { DriverManager.getConnection("jdbc:sqlite:$db?sqlol.memoryMod=SHARED").close() }
        assertTrue(e1.message!!.contains("sqlol.memorymod"), e1.message)
        val e2 = assertFailsWith<SQLException> { DriverManager.getConnection("jdbc:sqlite:$db?sqlol.memoryMode=BOTH").close() }
        assertTrue(e2.message!!.contains("SHARED"), e2.message)
        val e3 = assertFailsWith<SQLException> { DriverManager.getConnection("jdbc:sqlite:$db?sqlol.cacheSizeKiB=64").close() }
        assertTrue(e3.message!!.contains("cache_size"), e3.message)
    }

    @Test
    fun `같은 파일 - 다른 옵션을 지정하면 거절, 지정 안 하면 합류`() {
        val db = Files.createTempDirectory("sqlolopt-mix").resolve("a.db")
        DriverManager.getConnection("jdbc:sqlite:$db?sqlol.memoryMode=SHARED").use { a ->
            a.createStatement().use { it.executeUpdate("CREATE TABLE t(x)") }
            val e = assertFailsWith<SQLException> { DriverManager.getConnection("jdbc:sqlite:$db?sqlol.memoryMode=PER_CONNECTION").close() }
            assertTrue(e.message!!.contains("다른 sqlol 옵션"), e.message)
            DriverManager.getConnection("jdbc:sqlite:$db?sqlol.memoryMode=shared").use { b ->   // 같은 옵션 (대소문자 무관)
                b.createStatement().use { it.executeUpdate("INSERT INTO t VALUES(1)") }
            }
            // 실행기만 다르면 같은 옵션으로 본다 (먼저 연 쪽 것을 쓴다)
            java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor().use { ex ->
                val p = Properties().apply { this["sqlol.memoryMode"] = "SHARED"; this["sqlol.executor"] = ex }
                DriverManager.getConnection("jdbc:sqlite:$db", p).close()
            }
            DriverManager.getConnection("jdbc:sqlite:$db").use { c ->   // 지정 안 함 → 합류
                assertEquals(1, c.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM t").let { it.next(); it.getInt(1) } })
            }
        }
        // 다 닫힌 뒤엔 다른 옵션으로 새로 열 수 있다
        DriverManager.getConnection("jdbc:sqlite:$db?sqlol.memoryMode=PER_CONNECTION").close()
    }

    @Test
    fun `Properties 로 실행기 객체 - 정렬 보조 스레드가 그 실행기에서 돈다`() {
        val pool = Executors.newCachedThreadPool { r -> Thread(r, "jdbc-guest").apply { isDaemon = true } }
        val used = AtomicInteger()
        val exec = object : AbstractExecutorService() {
            override fun execute(command: Runnable) { used.incrementAndGet(); pool.execute(command) }
            override fun shutdown() {}
            override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
            override fun isShutdown() = false
            override fun isTerminated() = false
            override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
        }
        try {
            val db = Files.createTempDirectory("sqlolopt-exec").resolve("a.db")
            val props = Properties().apply { this["sqlol.executor"] = exec; this["sqlol.locking"] = "JVM" }
            DriverManager.getConnection("jdbc:sqlite:$db", props).use { c ->
                c.createStatement().use { st ->
                    st.execute("PRAGMA threads=4")
                    st.execute("PRAGMA cache_size=-256")
                    st.execute("CREATE TABLE t(x)")
                    st.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<200000) INSERT INTO t SELECT (i*7919)%200003 FROM r")
                    assertEquals(200000, st.executeQuery("SELECT count(*) FROM (SELECT x FROM t ORDER BY x)").let { it.next(); it.getInt(1) })
                }
            }
            assertTrue(used.get() > 0, "정렬 보조 스레드가 넘긴 실행기로")
            assertFalse(pool.isShutdown)
        } finally {
            pool.shutdown()
        }
    }
}

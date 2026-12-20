package org.example.sqlite.core

import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * §24 ATTACH 안전: 한 DB 파일은 JVM 안에서 런타임 하나만 연다 (VFS 락·wal-index 가 런타임마다 따로이므로).
 * ATTACH 도 그 소유권을 거친다.
 */
class AttachSafetyTest {

    @Test
    fun `다른 DataSource 가 연 B 를 A 가 ATTACH 하면 거절된다 (같은 디렉터리)`() {
        val dir = Files.createTempDirectory("att")
        SqliteDataSource(dir, "b.db").use { dsB ->
            dsB.getConnection().use { it.execute("CREATE TABLE t(x)") }
            SqliteDataSource(dir, "a.db").use { dsA ->
                dsA.getConnection().use { a ->
                    val e = assertFailsWith<IllegalStateException> { a.execute("ATTACH '/db/b.db' AS b") }
                    println("[attach] 거절: ${e.message}")
                }
            }
            // B 쪽은 계속 정상
            dsB.getConnection().use { c ->
                c.execute("INSERT INTO t VALUES (1)")
                assertEquals(1L, c.queryLong("SELECT count(*) FROM t"))
                assertEquals("ok", c.queryText("PRAGMA integrity_check"))
            }
        }
    }

    @Test
    fun `아무도 안 연 B 는 ATTACH 되고, 그동안 B 를 따로 열 수 없으며, 동시 WAL 쓰기 뒤 무결성 유지`() {
        val dirA = Files.createTempDirectory("attA"); val dirB = Files.createTempDirectory("attB")
        SqliteDataSource(dirB, "b.db").use { it.getConnection().use { c -> c.execute("CREATE TABLE t(w, k)") } }
        val opts = SqliteOptions(attachDirs = listOf(dirB))
        val bGuest = dirB.toAbsolutePath().normalize().resolve("b.db").toString()
        SqliteDataSource(dirA, "a.db", opts).use { dsA ->
            val cons = (0 until 4).map { dsA.getConnection().also { c -> c.execute("ATTACH '$bGuest' AS b") } }
            // A 가 B 를 쥔 동안 B 를 다른 런타임으로 열면 실패
            assertFailsWith<IllegalStateException> { SqliteDataSource(dirB, "b.db") }
            val pool = Executors.newFixedThreadPool(4)
            cons.mapIndexed { i, c -> pool.submit { repeat(200) { k -> c.execute("INSERT INTO b.t VALUES (?, ?)", i, k) } } }.forEach { it.get() }
            pool.shutdown()
            assertEquals(800L, cons[0].queryLong("SELECT count(*) FROM b.t"))
            cons.forEach { it.close() }
        }
        // A 가 다 닫았으면 B 를 다시 열 수 있다
        SqliteDataSource(dirB, "b.db").use { dsB ->
            dsB.getConnection().use { c ->
                assertEquals(800L, c.queryLong("SELECT count(*) FROM t"))
                assertEquals(800L, c.queryLong("SELECT count(*) FROM (SELECT DISTINCT w, k FROM t)"))
                assertEquals("ok", c.queryText("PRAGMA integrity_check"))
            }
        }
    }

    @Test
    fun `허용 안 한 디렉터리는 ATTACH 할 수 없다`() {
        val dirA = Files.createTempDirectory("attA"); val dirB = Files.createTempDirectory("attB")
        SqliteDataSource(dirA, "a.db").use { dsA ->
            dsA.getConnection().use { a ->
                assertFailsWith<IllegalStateException> { a.execute("ATTACH '${dirB.toAbsolutePath().resolve("b.db")}' AS b") }
            }
        }
    }

    @Test
    fun `UDF 안에서 같은 커넥션 재진입 - 같은 SQL 재귀와 캐시 밀어내기에도 결과가 맞다`() {
        SqliteDataSource(Files.createTempDirectory("reent"), "r.db").use { ds ->
            ds.getConnection().use { c ->
                c.execute("CREATE TABLE t(x)")
                for (i in 1..50) c.execute("INSERT INTO t VALUES (?)", i)
                // 같은 SQL 을 재귀로 — 바깥이 step 중인 캐시 stmt 를 안쪽이 reset 하면 결과가 깨진다
                c.createFunction("fact", 1) { a ->
                    val n = a.getLong(0)
                    if (n <= 1) 1L else n * c.queryLong("SELECT fact(?)", n - 1)
                }
                assertEquals(3628800L, c.queryLong("SELECT fact(?)", 10L))
                // 바깥 stmt 가 행을 도는 동안 안쪽이 고유 SQL 100개로 LRU(64) 를 밀어낸다 — 바깥 stmt 를 finalize 하면 UAF
                var k = 0
                c.createFunction("churn", 1) { a ->
                    repeat(3) { c.queryLong("SELECT ${k++} + ?", 0L) }
                    a.getLong(0) * 2
                }
                assertEquals(2550L, c.queryLong("SELECT sum(churn(x)) FROM t"))
                assertEquals(1275L, c.queryLong("SELECT sum(x) FROM t"), "재진입 뒤에도 커넥션 정상")
                assertEquals("ok", c.queryText("PRAGMA integrity_check"))
            }
        }
    }

    @Test
    fun `하위 디렉터리의 상대 심볼릭 링크(dotdot)로 ATTACH 하면 링크 대상 DB 를 연다`() {
        // endive path_readlink 가 링크 대상의 마지막 이름만 돌려줘 sub/up.db -> ../a.db 가 sub/a.db (새 빈 DB) 로 풀렸다
        val dir = Files.createTempDirectory("att-link")
        Files.createDirectories(dir.resolve("sub"))
        Files.createSymbolicLink(dir.resolve("sub/up.db"), java.nio.file.Path.of("../a.db"))
        Files.createSymbolicLink(dir.resolve("abs.db"), dir.resolve("a.db"))          // 절대 경로 링크 (preopen 안)
        SqliteDataSource(dir, "a.db").use { ds ->
            ds.getConnection().use { c ->
                c.execute("CREATE TABLE t(x)"); c.execute("INSERT INTO t VALUES (1)")
                c.execute("ATTACH '/db/sub/up.db' AS u")
                assertEquals("/db/a.db", c.queryText("SELECT file FROM pragma_database_list WHERE name='u'"))
                assertEquals(1L, c.queryLong("SELECT count(*) FROM u.t"))
                c.execute("DETACH u")
                c.execute("ATTACH '/db/abs.db' AS b")
                assertEquals("/db/a.db", c.queryText("SELECT file FROM pragma_database_list WHERE name='b'"))
            }
        }
        assertTrue(!Files.exists(dir.resolve("sub/a.db")), "엉뚱한 빈 DB 가 생겼다")
    }
}

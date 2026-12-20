package org.example.sqlite.core

import java.io.BufferedReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** §32 nativeLocking — 다른 프로세스(자식 JVM, 네이티브 sqlite3)와 같은 DB. */
class NativeLockingInteropTest {
    private val procs = ArrayList<Process>()

    @AfterTest
    fun cleanup() { procs.forEach { it.destroyForcibly().waitFor() } }

    inner class Child(dir: Path, native: Boolean, vararg cmd: String) {
        val p: Process = ProcessBuilder(
            listOf(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), "org.example.sqlite.core.SqlolChildKt",
                dir.toString(), "a.db", if (native) "native" else "default") + cmd,
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start().also { procs += it }
        val out: BufferedReader = p.inputStream.bufferedReader()
        fun expect(line: String) { val l = out.readLine(); assertEquals(line, l) }
        fun closeInput() = p.outputStream.close()
    }

    private fun opts(native: Boolean) = SqliteOptions(locking = if (native) Locking.NATIVE else Locking.JVM, memoryMode = MemoryMode.SHARED)

    /** 네이티브 CLI: `-Dsqlol.sqlite3=<경로>` → PATH 의 sqlite3(.exe) → 흔한 Unix 위치. Windows 는 sqlite.org 의 sqlite-tools-win-x64. */
    private val sqlite3: Path? = run {
        val exe = if (System.getProperty("os.name").startsWith("Windows")) "sqlite3.exe" else "sqlite3"
        val onPath = System.getenv("PATH").orEmpty().split(java.io.File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it, exe) }
        (listOfNotNull(System.getProperty("sqlol.sqlite3")?.let { Path.of(it) }) + onPath +
            listOf("/usr/bin/sqlite3", "/usr/local/bin/sqlite3", "/opt/homebrew/bin/sqlite3").map { Path.of(it) })
            .firstOrNull { Files.isExecutable(it) }
    }

    private fun sh(db: Path, vararg sql: String): String {
        val p = ProcessBuilder(listOf(sqlite3.toString(), db.toString()) + sql).redirectErrorStream(true).start()
        val o = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(60, TimeUnit.SECONDS))
        return o.trim()
    }

    @Test
    fun `기본 모드 프로세스가 쓰면 opt-in 열기 거부`() {
        val dir = Files.createTempDirectory("nl-mix1")
        val c = Child(dir, false, "hold"); c.expect("opened")
        val e = assertFailsWith<IllegalStateException> { SqliteDataSource(dir, "a.db", opts(true)).close() }
        assertTrue(e.message.orEmpty().contains("기본(단독 소유)"), e.message)
    }

    @Test
    fun `기본 모드 두 프로세스는 거부 (사이드카 락이 POSIX close 로 풀리지 않는다)`() {
        val dir = Files.createTempDirectory("nl-mix0")
        val c = Child(dir, false, "hold"); c.expect("opened")
        val e = assertFailsWith<IllegalStateException> { SqliteDataSource(dir, "a.db", opts(false)).close() }
        assertTrue(e.message.orEmpty().contains("다른 프로세스"), e.message)
    }

    @Test
    fun `opt-in 프로세스가 쓰면 기본 모드 열기 거부`() {
        val dir = Files.createTempDirectory("nl-mix2")
        val c = Child(dir, true, "hold"); c.expect("opened")
        val e = assertFailsWith<IllegalStateException> { SqliteDataSource(dir, "a.db", opts(false)).close() }
        assertTrue(e.message.orEmpty().contains("네이티브 락"), e.message)
    }

    @Test
    fun `두 opt-in 프로세스는 같이 연다`() {
        val dir = Files.createTempDirectory("nl-mix3")
        val c = Child(dir, true, "hold"); c.expect("opened")
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            ds.getConnection().use { assertEquals(0L, it.queryLong("SELECT count(*) FROM t")) }
        }
        c.closeInput(); c.expect("done")
    }

    @Test
    fun `롤백 저널 DB 를 WAL 로 바꾼다`() {
        assumeTrue(sqlite3 != null, "sqlite3 없음")
        val dir = Files.createTempDirectory("nl-wal")
        val db = dir.resolve("a.db")
        sh(db, "CREATE TABLE t(x); INSERT INTO t VALUES (1);")
        assertEquals("delete", sh(db, "PRAGMA journal_mode"))
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            ds.getConnection().use { assertEquals(1L, it.queryLong("SELECT count(*) FROM t")) }
        }
        assertEquals("wal", sh(db, "PRAGMA journal_mode"))
    }

    private fun createTable(dir: Path) = SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
        ds.getConnection().use { it.execute("CREATE TABLE IF NOT EXISTS t(id INTEGER PRIMARY KEY, who TEXT, v BLOB)") }
    }

    @Test
    fun `JVM 페이지 캐시 - sqlite3 의 쓰기·체크포인트·롤백된 꼬리 뒤에도 최신을 읽는다`() {
        // §37: nativeLocking 에서도 캐시를 켠다 — 다른 프로세스의 쓰기는 wal-index (salt, nBackfill, mxFrame) 로 판정
        assumeTrue(sqlite3 != null, "sqlite3 없음")
        val dir = Files.createTempDirectory("nl-pc")
        val db = dir.resolve("a.db")
        val gen = "WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<300)"
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            assertTrue(ds.pageCache.enabled)
            ds.getConnection().use { c ->
                c.execute("CREATE TABLE t(id INTEGER PRIMARY KEY, x INTEGER, pad BLOB)")
                c.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<2000) INSERT INTO t(x, pad) SELECT i, randomblob(500) FROM r")
                val q = "SELECT count(*) || ':' || sum(x) FROM t"
                fun check(step: String) = assertEquals(sh(db, ".timeout 5000", q), c.queryText(q), step)
                for (r in 1..9) {
                    check("r$r 전")   // 캐시를 채운다
                    when (r % 3) {
                        0 -> sh(db, ".timeout 5000", "UPDATE t SET x = x + 1 WHERE id % 7 = ${r % 7}; PRAGMA wal_checkpoint(TRUNCATE);")
                        // 캐시가 넘쳐 커밋 안 된 프레임이 WAL 에 쓰였다가 롤백 → 같은 오프셋을 다음 커밋이 덮는다
                        1 -> sh(db, ".timeout 5000", "PRAGMA cache_size=2; BEGIN; $gen INSERT INTO t(x, pad) SELECT 1000000, randomblob(2000) FROM r; ROLLBACK; UPDATE t SET x = x - 1 WHERE id % 5 = ${r % 5};")
                        else -> sh(db, ".timeout 5000", "UPDATE t SET x = x * 2 WHERE id % 11 = ${r % 11}; PRAGMA wal_checkpoint(PASSIVE);")
                    }
                    check("r$r sqlite3 뒤")
                    // 우리 쪽도 롤백된 꼬리를 남긴다 (그 프레임을 다시 읽어 캐시에 넣는다) → sqlite3 가 같은 오프셋을 덮는다
                    c.execute("PRAGMA cache_size=2")
                    c.execute("BEGIN")
                    c.execute("$gen INSERT INTO t(x, pad) SELECT -1, randomblob(2000) FROM r")
                    assertEquals(300L, c.queryLong("SELECT count(*) FROM t WHERE x = -1"))   // 넘친 프레임을 다시 읽는다
                    c.execute("ROLLBACK")
                    c.execute("PRAGMA cache_size=-2000")
                    sh(db, ".timeout 5000", "UPDATE t SET x = x + 2 WHERE id % 13 = ${r % 13};")
                    check("r$r 우리 롤백 + sqlite3 뒤")
                }
                assertEquals("ok", c.queryText("PRAGMA integrity_check"))
                assertTrue(ds.pageCache.hits.get() > 0, "캐시를 실제로 썼다: hits=${ds.pageCache.hits.get()}")
            }
        }
    }

    @Test
    fun `sqlite3 와 번갈아 쓰기`() {
        assumeTrue(sqlite3 != null, "sqlite3 없음")
        val dir = Files.createTempDirectory("nl-cli")
        val db = dir.resolve("a.db")
        createTable(dir)
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            ds.getConnection().use { c ->
                val script = buildString {
                    append(".timeout 5000\n")
                    for (i in 1..300) {
                        append("INSERT INTO t(who, v) VALUES ('cli', randomblob(300));\n")
                        if (i % 100 == 0) append("PRAGMA wal_checkpoint(TRUNCATE);\n")
                    }
                }
                val cli = ProcessBuilder(sqlite3.toString(), db.toString()).redirectErrorStream(true).start().also { procs += it }
                val feeder = Thread { cli.outputStream.bufferedWriter().use { it.write(script) } }.also { it.start() }
                for (i in 1..300) c.execute("INSERT INTO t(who, v) VALUES ('jvm', randomblob(300))")
                feeder.join()
                val cliOut = cli.inputStream.bufferedReader().readText()
                assertTrue(cli.waitFor(120, TimeUnit.SECONDS))
                assertTrue(!cliOut.contains("Error"), cliOut)
                // 자식 커밋이 다음 읽기 트랜잭션에 보인다
                assertEquals(300L, c.queryLong("SELECT count(*) FROM t WHERE who='cli'"))
                assertEquals(600L, c.queryLong("SELECT count(*) FROM t"))
                assertEquals("ok", c.queryText("PRAGMA integrity_check"))
            }
        }
        assertEquals("ok", sh(db, "PRAGMA integrity_check"))
        assertEquals("600", sh(db, "SELECT count(*) FROM t"))
    }

    @Test
    fun `sqlite3 가 쓰기 중이어도 읽기는 막히지 않는다 (-shm 이 32KiB region 하나뿐)`() {
        assumeTrue(sqlite3 != null, "sqlite3 없음")
        val dir = Files.createTempDirectory("nl-oddshm")
        val db = dir.resolve("a.db")
        createTable(dir)
        val cli = ProcessBuilder(sqlite3.toString(), db.toString()).redirectErrorStream(true).start().also { procs += it }
        val w = cli.outputStream.bufferedWriter()
        w.write(".timeout 5000\nBEGIN IMMEDIATE;\nINSERT INTO t(who, v) VALUES ('cli', randomblob(300));\nSELECT 'held';\n"); w.flush()
        assertEquals("held", cli.inputStream.bufferedReader().readLine())
        assertEquals(32768L, Files.size(dir.resolve("a.db-shm")))      // 네이티브는 region(32KiB) 단위
        val t0 = System.nanoTime()
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            ds.getConnection().use { assertEquals(0L, it.queryLong("SELECT count(*) FROM t")) }
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 3000, "읽기가 ${ms}ms 막혔다")
        w.write("COMMIT;\n.quit\n"); w.flush()
        assertTrue(cli.waitFor(30, TimeUnit.SECONDS))
    }

    @Test
    fun `두 JVM 동시 쓰기`() {
        val dir = Files.createTempDirectory("nl-2jvm")
        createTable(dir)
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            ds.getConnection().use { c ->
                val child = Child(dir, true, "insert", "300")
                child.expect("opened")
                for (i in 1..300) c.execute("INSERT INTO t(who, v) VALUES ('parent', randomblob(200))")
                while (true) { val l = child.out.readLine() ?: break; if (l == "done") break; assertTrue(l.startsWith("C "), l) }
                assertTrue(child.p.waitFor(60, TimeUnit.SECONDS))
                assertEquals(600L, c.queryLong("SELECT count(*) FROM t"))
                assertEquals("ok", c.queryText("PRAGMA integrity_check"))
            }
        }
    }

    /** 자식(nativeLocking)이 커밋을 이어 가다 kill -9 — 마지막으로 확인된 커밋 번호. */
    private fun crashChild(dir: Path): Int {
        createTable(dir)
        val child = Child(dir, true, "insert", "1000000")
        child.expect("opened")
        var last = 0
        while (last < 200) last = child.out.readLine()!!.removePrefix("C ").toInt()
        child.p.destroyForcibly().waitFor()
        assertTrue(Files.exists(dir.resolve("a.db-wal")), "-wal 남음")
        assertTrue(Files.exists(dir.resolve("a.db-shm")), "-shm 남음")
        return last
    }

    @Test
    fun `크래시 뒤 열기 - sqlol 먼저`() {
        val dir = Files.createTempDirectory("nl-crash1")
        val last = crashChild(dir)
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            ds.getConnection().use { c ->
                assertTrue(c.queryLong("SELECT count(*) FROM t") >= last)
                assertEquals("ok", c.queryText("PRAGMA integrity_check"))
            }
        }
        if (sqlite3 != null) assertEquals("ok", sh(dir.resolve("a.db"), "PRAGMA integrity_check"))
    }

    @Test
    fun `크래시 뒤 열기 - sqlite3 먼저`() {
        assumeTrue(sqlite3 != null, "sqlite3 없음")
        val dir = Files.createTempDirectory("nl-crash2")
        val last = crashChild(dir)
        val db = dir.resolve("a.db")
        assertEquals("ok", sh(db, "PRAGMA integrity_check"))
        val n = sh(db, "SELECT count(*) FROM t").toLong()
        assertTrue(n >= last)
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            ds.getConnection().use { assertEquals(n, it.queryLong("SELECT count(*) FROM t")) }
        }
    }
}

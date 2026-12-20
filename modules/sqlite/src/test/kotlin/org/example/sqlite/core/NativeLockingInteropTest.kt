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

    private fun opts(native: Boolean) = SqliteOptions(nativeLocking = native, memoryMode = MemoryMode.SHARED)

    private val sqlite3: Path? = listOf("/usr/bin/sqlite3", "/usr/local/bin/sqlite3", "/opt/homebrew/bin/sqlite3")
        .map { Path.of(it) }.firstOrNull { Files.isExecutable(it) }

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
}

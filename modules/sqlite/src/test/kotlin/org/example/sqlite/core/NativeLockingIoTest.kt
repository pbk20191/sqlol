package org.example.sqlite.core

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** §32 nativeLocking — 메인 DB·WAL 이 HostFiles(프로세스 전역 채널)를 거친다. */
@org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS, disabledReason = "nativeLocking 은 Windows 미지원 (POSIX fcntl 락 전제, §32)")
class NativeLockingIoTest {
    private val probes = ArrayList<Process>()

    /** 자식 JVM [LockProbe] — 이 DB 파일과 그 `-shm` 에 프로세스 수준 락을 잡는다. */
    private inner class Probe(db: Path) {
        private val p = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", System.getProperty("java.class.path"), "org.example.sqlite.core.LockProbeKt", db.toString(), "$db-shm",
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start().also { probes += it }
        private val r = p.inputStream.bufferedReader()
        private val w = p.outputStream.bufferedWriter()
        init { assertEquals("ready", r.readLine()) }
        fun cmd(c: String): String { w.write(c + "\n"); w.flush(); return r.readLine() }
    }

    @AfterTest
    fun killProbes() { probes.forEach { it.destroyForcibly().waitFor() } }

    private fun opts(native: Boolean, mode: MemoryMode = MemoryMode.SHARED) =
        SqliteOptions(nativeLocking = native, memoryMode = mode)

    private fun fill(ds: SqliteDataSource) {
        ds.getConnection().use { c ->
            c.execute("CREATE TABLE t(x INTEGER PRIMARY KEY, y TEXT)")
            c.execute("BEGIN")
            for (i in 1..1000) c.execute("INSERT INTO t(y) VALUES ('row-$i-${"z".repeat(50)}')")
            c.execute("COMMIT")
            assertEquals(1000L, c.queryLong("SELECT count(*) FROM t"))
            assertEquals("ok", c.queryText("PRAGMA integrity_check"))
        }
    }

    @Test
    fun `nativeLocking 이면 DB·WAL 이 HostFiles 경유`() {
        val dir: Path = Files.createTempDirectory("nl-io")
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            fill(ds)
            ds.getConnection().use { c ->
                assertEquals(1000L, c.queryLong("SELECT count(*) FROM t"))
                assertTrue(HostFiles.isOpen(dir.resolve("a.db")))
                assertTrue(HostFiles.isOpen(dir.resolve("a.db-wal")))
            }
        }
        assertFalse(HostFiles.isOpen(dir.resolve("a.db")))
        assertFalse(HostFiles.isOpen(dir.resolve("a.db-wal")))
    }

    @Test
    fun `기본 모드는 HostFiles 를 안 쓴다`() {
        val dir: Path = Files.createTempDirectory("nl-io-def")
        SqliteDataSource(dir, "a.db", opts(false)).use { ds ->
            fill(ds)
            ds.getConnection().use {
                assertFalse(HostFiles.isOpen(dir.resolve("a.db")))
                assertFalse(HostFiles.isOpen(dir.resolve("a.db-wal")))
            }
        }
    }

    @Test
    fun `다른 프로세스 EXCLUSIVE 면 SHARED 가 BUSY`() {
        val dir: Path = Files.createTempDirectory("nl-lock")
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            fill(ds)   // 연결을 다 닫았다 — WAL 모드의 열린 연결은 SHARED 를 계속 쥐어 남이 EXCLUSIVE 를 못 잡는다
            val c = Probe(dir.resolve("a.db"))
            for (l in listOf("shared", "reserved", "pending", "exclusive")) assertEquals("ok", c.cmd(l))
            assertEquals(5, ds.rt.locks.lock(1L, "/db/a.db", 1))
            assertEquals("ok", c.cmd("unlock 0"))
            assertEquals(0, ds.rt.locks.lock(1L, "/db/a.db", 1))
            assertEquals("busy", c.cmd("exclusive"))   // 이제 우리가 SHARED
            ds.rt.locks.unlock(1L, "/db/a.db", 0)
            assertEquals("ok", c.cmd("exclusive"))
            assertEquals("ok", c.cmd("unlock 0"))
        }
    }

    @Test
    fun `EXCLUSIVE 실패로 남은 PENDING 이 같은 JVM 의 새 SHARED 도 막는다`() {
        val dir: Path = Files.createTempDirectory("nl-pending")
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            fill(ds)
            val c = Probe(dir.resolve("a.db"))
            assertEquals("ok", c.cmd("shared"))                        // 다른 프로세스의 읽기
            val l = ds.rt.locks
            assertEquals(0, l.lock(1L, "/db/a.db", 1)); assertEquals(0, l.lock(1L, "/db/a.db", 2))
            assertEquals(5, l.lock(1L, "/db/a.db", 4))                 // os_unix: PENDING 을 쥔 채 BUSY
            assertEquals(5, l.lock(2L, "/db/a.db", 1))                 // 그 PENDING 이 새 SHARED 를 막는다 (writer 기아 방지)
            assertEquals("busy", Probe(dir.resolve("a.db")).cmd("shared"))   // 다른 프로세스에게도
            assertEquals(0, l.unlock(1L, "/db/a.db", 1))
            assertEquals(0, l.lock(2L, "/db/a.db", 1))
            l.unlock(2L, "/db/a.db", 0); l.unlock(1L, "/db/a.db", 0)
        }
    }

    @Test
    fun `트랜잭션 중 런타임이 닫혀도 프로세스 수준 락이 남지 않는다`() {
        val dir: Path = Files.createTempDirectory("nl-abort")
        val ds = SqliteDataSource(dir, "a.db", opts(true))
        try {
            fill(ds)
            val c = ds.getConnection()
            c.execute("BEGIN IMMEDIATE")                                    // WAL 쓰기 락 = -shm 슬롯 0
            val p = Probe(dir.resolve("a.db"))
            assertEquals("busy", p.cmd("shm 0 x"))
            ds.rt.close()                                                   // 비정상 종료 경로 (커넥션을 닫지 않음)
            assertEquals("ok", p.cmd("shm 0 x"))
            assertEquals("ok", p.cmd("shmun 0"))
        } finally { runCatching { ds.close() } }
    }

    @Test
    fun `CREATE 없이 연 없는 파일은 만들지 않고 실패`() {
        val dir: Path = Files.createTempDirectory("nl-nocreate")
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            val rt = ds.rt
            val z = rt.malloc(64); val pp = rt.malloc(4)
            try {
                val name = "/db/missing.db".toByteArray() + 0
                rt.mem.write(z, name, 0, name.size)
                val rc = rt.exports.sqlite3OpenV2(z, pp, 0x2 /* READWRITE, CREATE 없음 */, 0)
                rt.exports.sqlite3CloseV2(rt.mem.readInt(pp))
                assertEquals(14, rc)                                   // SQLITE_CANTOPEN (os_unix 와 같음)
            } finally { rt.free(z); rt.free(pp) }
        }
        assertFalse(Files.exists(dir.resolve("missing.db")))
    }

    @Test
    fun `다른 프로세스가 WAL 쓰기 락을 쥐면 쓰기 BUSY`() {
        val dir: Path = Files.createTempDirectory("nl-wlock")
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            fill(ds)
            ds.getConnection().use { con ->
                con.execute("PRAGMA busy_timeout=0")
                val c = Probe(dir.resolve("a.db"))
                assertEquals("ok", c.cmd("shm 0 x"))   // WAL_WRITE_LOCK
                val e = assertFailsWith<Exception> { con.execute("INSERT INTO t(y) VALUES ('x')") }
                assertTrue(e.message.orEmpty().contains("BUSY") || e.message.orEmpty().contains("locked"), e.message)
                assertEquals("ok", c.cmd("shmun 0"))
                con.execute("INSERT INTO t(y) VALUES ('x')")
                assertEquals(1001L, con.queryLong("SELECT count(*) FROM t"))
            }
        }
    }

    @Test
    fun `다른 프로세스 RESERVED 를 check_reserved 가 본다`() {
        val dir: Path = Files.createTempDirectory("nl-resv")
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            fill(ds)
            val c = Probe(dir.resolve("a.db"))
            assertEquals("ok", c.cmd("shared")); assertEquals("ok", c.cmd("reserved"))
            assertEquals(1, ds.rt.checkReserved(0, "/db/a.db"))
            assertEquals("ok", c.cmd("unlock 0"))
            assertEquals(0, ds.rt.checkReserved(0, "/db/a.db"))
        }
    }

    @Test
    fun `-shm 파일이 디스크에 있고 wal-index 헤더가 보인다`() {
        val dir: Path = Files.createTempDirectory("nl-shm")
        val shm = dir.resolve("a.db-shm")
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            ds.getConnection().use { c ->
                c.execute("CREATE TABLE t(x)")
                c.execute("INSERT INTO t VALUES (1)")
                assertTrue(Files.exists(shm))
                assertTrue(Files.size(shm) >= 65536, "size=${Files.size(shm)}")
                val b = Files.readAllBytes(shm)
                val ver = java.nio.ByteBuffer.wrap(b, 0, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                assertEquals(3007000, ver)
            }
        }
        assertFalse(Files.exists(shm), "마지막 연결이 닫히면 -shm 삭제")
    }

    @Test
    fun `커넥션별 모드 두 커넥션이 서로의 커밋을 본다`() {
        val dir: Path = Files.createTempDirectory("nl-pc")
        SqliteDataSource(dir, "a.db", opts(true, MemoryMode.PER_CONNECTION)).use { ds ->
            ds.getConnection().use { a ->
                ds.getConnection().use { b ->
                    a.execute("CREATE TABLE t(x)")
                    a.execute("INSERT INTO t VALUES (1)")
                    assertEquals(1L, b.queryLong("SELECT count(*) FROM t"))
                    b.execute("INSERT INTO t VALUES (2)")
                    assertEquals(2L, a.queryLong("SELECT count(*) FROM t"))
                    assertTrue(ds.runtimes().all { it.shmDiag() == "-" })
                }
            }
        }
    }

    @Test
    fun `커넥션별 모드에서 shm arena 를 미리 8MiB 잡지 않는다`() {
        fun maxPages(native: Boolean): Int {
            val dir: Path = Files.createTempDirectory("nl-lazy")
            return SqliteDataSource(dir, "a.db", opts(native, MemoryMode.PER_CONNECTION)).use { ds ->
                ds.getConnection().use { c ->
                    c.execute("CREATE TABLE t(x)"); c.execute("INSERT INTO t VALUES (1)")
                    ds.runtimes().maxOf { it.mem.pages() }
                }
            }
        }
        val base = maxPages(false)
        val native = maxPages(true)
        assertTrue(native <= base + 4, "native ${native}p vs 기본 ${base}p (64KiB 페이지)")   // region 한 쌍 정도만
    }

    @Test
    fun `arena 소진은 SHMMAP 오류`() {
        val dir: Path = Files.createTempDirectory("nl-arena")
        JvmVfsRuntime.arenaBytesForTest = 2 * 65536   // region 4개
        try {
            SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
                ds.getConnection().use { c ->
                    c.execute("PRAGMA wal_autocheckpoint=0")
                    c.execute("CREATE TABLE t(x)")
                    val e = assertFailsWith<Exception> {
                        c.execute("BEGIN")
                        for (i in 1..20_000) c.execute("INSERT INTO t VALUES (randomblob(3000))")
                        c.execute("COMMIT")
                    }
                    assertTrue(e.message.orEmpty().contains("I/O", ignoreCase = true), e.message)
                    runCatching { c.execute("ROLLBACK") }
                }
            }
        } finally {
            JvmVfsRuntime.arenaBytesForTest = null
        }
        SqliteDataSource(dir, "a.db", opts(true)).use { ds ->
            ds.getConnection().use { assertEquals("ok", it.queryText("PRAGMA integrity_check")) }
        }
    }
}

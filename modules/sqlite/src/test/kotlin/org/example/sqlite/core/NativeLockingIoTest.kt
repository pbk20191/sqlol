package org.example.sqlite.core

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** §32 nativeLocking — 메인 DB·WAL 이 HostFiles(프로세스 전역 채널)를 거친다. */
class NativeLockingIoTest {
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
}

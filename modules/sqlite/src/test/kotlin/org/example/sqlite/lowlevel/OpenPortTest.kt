package org.example.sqlite.lowlevel

import org.example.sqlite.core.SqliteDataSource
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** §42 저수준 공개 API — [SqliteDataSource.openPort] / [SqliteDataSource.inMemory] (JDBC 가 쓰는 유일한 경로). */
class OpenPortTest {
    private fun WorkerDbPort.count(sql: String): Long {
        val st = prepare(sql)
        try { check(step(st) == 100); return columnLong(st, 0) } finally { finalizeStmt(st) }
    }

    @Test
    fun `파일 DataSource 의 포트들은 같은 DB, onClose 는 한 번`() {
        val closes = AtomicInteger()
        SqliteDataSource(Files.createTempDirectory("port"), "a.db").use { ds ->
            val a = ds.openPort(onClose = { closes.incrementAndGet() })
            val b = ds.openPort(readOnly = true)
            assertEquals(0, a.exec("CREATE TABLE t(x); INSERT INTO t VALUES (1)"))
            assertEquals(1L, b.count("SELECT count(*) FROM t"))
            a.close(); a.close()
            assertEquals(1, closes.get())
            b.close()
        }
    }

    @Test
    fun `inMemory - 포트마다 사유 DB, DataSource 를 닫으면 남은 포트도 닫힌다`() {
        val closes = AtomicInteger()
        val ds = SqliteDataSource.inMemory()
        val a = ds.openPort()
        val b = ds.openPort(onClose = { closes.incrementAndGet() })
        a.exec("CREATE TABLE t(x)")
        assertEquals(0L, b.count("SELECT count(*) FROM sqlite_master"))   // b 에는 t 가 없다
        ds.close()
        assertEquals(1, closes.get())
        assertFailsWith<IllegalStateException> { a.exec("SELECT 1") }
        assertFailsWith<IllegalStateException> { ds.openPort() }
    }
}

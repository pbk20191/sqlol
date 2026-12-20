package org.example.sqlite.core

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** §32 네이티브 호환 락 opt-in — 옵션·거부 조건. */
class NativeLockingOptionsTest {
    @Test
    fun `NO_THREADS 와 같이 켜면 거부`() {
        assertFailsWith<IllegalArgumentException> {
            SqliteOptions(nativeLocking = true, memoryMode = MemoryMode.PER_CONNECTION_NO_THREADS)
        }
    }

    @Test
    fun `켜면 JVM 페이지 캐시 꺼짐`() {
        val dir = Files.createTempDirectory("nl-opt")
        SqliteDataSource(dir, "a.db", SqliteOptions(nativeLocking = true, memoryMode = MemoryMode.SHARED)).use {
            assertFalse(it.rt.pageCache.enabled)
            assertTrue(it.rt.nativeLocking)
        }
    }

    @Test
    fun `닫고 바로 다시 열기 반복 - 매핑이 남아 -shm 절단(DMS)이 막히지 않는다`() {
        // Windows 는 매핑된 파일을 자를 수 없다 — 앞 런타임의 -shm 매핑을 GC 에 맡기면 다음 열기의 DMS 절단이 실패한다
        val dir = Files.createTempDirectory("nl-reopen")
        repeat(5) { i ->
            SqliteDataSource(dir, "a.db", SqliteOptions(nativeLocking = true, memoryMode = MemoryMode.SHARED)).use { ds ->
                ds.getConnection().use { c ->
                    c.execute("CREATE TABLE IF NOT EXISTS t(x)")
                    c.execute("INSERT INTO t VALUES (?)", i)
                    assertEquals((i + 1).toLong(), c.queryLong("SELECT count(*) FROM t"))
                }
            }
        }
    }

    @Test
    fun `기본은 시스템 속성`() {
        assertEquals(java.lang.Boolean.getBoolean("sqlol.nativeLocking"), SqliteOptions().nativeLocking)
    }
}

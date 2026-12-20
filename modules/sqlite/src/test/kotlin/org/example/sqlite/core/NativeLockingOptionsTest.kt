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

    @org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS, disabledReason = "nativeLocking 은 Windows 미지원 (POSIX fcntl 락 전제, §32)")
    @Test
    fun `켜면 JVM 페이지 캐시 꺼짐`() {
        val dir = Files.createTempDirectory("nl-opt")
        SqliteDataSource(dir, "a.db", SqliteOptions(nativeLocking = true, memoryMode = MemoryMode.SHARED)).use {
            assertFalse(it.rt.pageCache.enabled)
            assertTrue(it.rt.nativeLocking)
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
    fun `Windows 에서 켜면 열 때 명확히 거부`() {
        val dir = Files.createTempDirectory("nl-win")
        val e = assertFailsWith<UnsupportedOperationException> {
            SqliteDataSource(dir, "a.db", SqliteOptions(nativeLocking = true, memoryMode = MemoryMode.SHARED))
        }
        assertTrue(e.message.orEmpty().contains("Windows"))
        // 거부 뒤에도 같은 DB 를 기본 모드로 열 수 있다 (사이드카 락이 남지 않음)
        SqliteDataSource(dir, "a.db").use { it.getConnection().use { c -> c.execute("CREATE TABLE t(x)") } }
    }

    @Test
    fun `기본은 시스템 속성`() {
        assertEquals(java.lang.Boolean.getBoolean("sqlol.nativeLocking"), SqliteOptions().nativeLocking)
    }
}

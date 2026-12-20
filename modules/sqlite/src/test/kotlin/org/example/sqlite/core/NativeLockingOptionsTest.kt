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
    fun `기본은 시스템 속성`() {
        assertEquals(java.lang.Boolean.getBoolean("sqlol.nativeLocking"), SqliteOptions().nativeLocking)
    }
}

package org.example.sqlite.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** [cstrlen]/[cstr]/[utf8]/[bytesAt] — endive 기본 경로와 같은 결과 (정렬 안 된 시작, 페이지 경계 걸침, 멀티바이트, 빈 값). */
class CStringsTest {

    private val samples = listOf("", "a", "SELECT * FROM t WHERE id = ?", "한글 컬럼 이름 😀", "x".repeat(70_000), "é".repeat(40_000))

    @Test
    fun `endive 기본 경로와 같은 결과 - 페이지 경계·비정렬 포함`() {
        JvmVfsRuntime().use { rt ->
            val mem = rt.mem
            val buf = rt.malloc(4 * 65536)
            val base = (buf + 65535) and 0xFFFF.inv()
            for (s in samples) {
                val b = s.toByteArray(Charsets.UTF_8)
                for (p in listOf(base, base + 3, base + 65536 - minOf(b.size, 3) - 1)) {
                    mem.putBytes(p, b, nulTerminate = true)
                    assertEquals(mem.readCString(p), mem.cstr(p))
                    assertEquals(b.size, mem.cstrlen(p))
                    assertEquals(s, mem.utf8(p, b.size))
                    assertArrayEquals(mem.readBytes(p, b.size), mem.bytesAt(p, b.size))
                }
            }
            assertNull(mem.cstr(0))
            rt.free(buf)
        }
    }
}

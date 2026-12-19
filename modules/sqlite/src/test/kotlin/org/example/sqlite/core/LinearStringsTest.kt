package org.example.sqlite.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** [LinearStrings] — endive 기본 경로와 같은 결과인지 (한 페이지 안 / 페이지 경계 걸침 / 멀티바이트 / 빈 값). */
class LinearStringsTest {

    private val samples = listOf("", "a", "SELECT * FROM t WHERE id = ?", "한글 컬럼 이름 😀", "x".repeat(70_000), "é".repeat(40_000))

    @Test
    fun `직접 경로와 endive 기본 경로가 같은 결과 - 페이지 경계 포함`() {
        JvmVfsRuntime().use { rt ->
            val ls = LinearStrings(rt.mem)
            assertTrue(ls.direct, "클래스패스에서는 페이지 직접 접근이 켜져야 함")
            val buf = rt.malloc(4 * 65536)
            val base = (buf + 65535) and 0xFFFF.inv()          // 페이지 시작에 정렬
            for (s in samples) {
                val b = s.toByteArray(Charsets.UTF_8)
                // 페이지 시작 / 경계 직전 (걸침) 두 위치
                for (p in listOf(base, base + 65536 - minOf(b.size, 3) - 1)) {
                    ls.write(p, b, nulTerminate = true)
                    assertEquals(rt.mem.readCString(p), ls.cstr(p))
                    assertEquals(b.size, ls.strlen(p))
                    assertEquals(s, ls.utf8(p, b.size))
                    assertArrayEquals(rt.mem.readBytes(p, b.size), ls.bytes(p, b.size))
                }
            }
            assertNull(ls.cstr(0))
            rt.free(buf)
        }
    }
}

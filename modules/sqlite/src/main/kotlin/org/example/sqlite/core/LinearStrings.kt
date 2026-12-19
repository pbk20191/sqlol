package org.example.sqlite.core

import run.endive.runtime.ByteArrayMemory
import run.endive.runtime.Memory
import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle

/**
 * Java String ↔ SQLite C 문자열(UTF-8, 선형 메모리) 변환 — endive [Memory] 기본 구현의 비용을 피하는 경로 (BUILD.md §18).
 *
 * endive 1.0.1 [ByteArrayMemory] 는 선형 메모리를 **64KiB wasm 페이지마다 별도 `byte[]`**(`byte[][] pages`)로 들고,
 * 문자열용 기본 메서드는 전부 [Memory] 인터페이스의 default 구현이다:
 *  - `readCString(p)`: NUL 을 찾으려고 **바이트마다 인터페이스 `read(int)`**(경계 검사 + 페이지 계산) 호출 →
 *    `readBytes` 로 한 번 더 복사 → `String` 디코드. (컬럼 이름·errmsg·decltype 등)
 *  - `readString(p, n)`: `readBytes`(임시 `byte[]` 복사) → `String` 디코드 = 복사 2회.
 *  - `writeCString(p, s)`: `s + "\u0000"` 문자열 연결 → `getBytes` → `write` = 할당 2회 + 복사 2회.
 *
 * 여기서는 페이지 배열을 직접 본다 (클래스패스에선 endive 가 이름 없는 모듈이라 privateLookupIn 이 허용된다):
 *  - 읽기: 문자열이 한 페이지 안이면(거의 전부) `String(page, off, n, UTF_8)` — JDK 의 ASCII/UTF-8 디코드 인트린식이
 *    페이지에서 바로 읽는다 (복사 1회, 임시 배열 없음). 페이지를 걸치면 기본 경로.
 *  - NUL 탐색: 페이지 `byte[]` 를 직접 스캔 (호출·경계 검사 없음).
 *  - 쓰기: `getBytes(UTF_8)`(인트린식) 결과를 페이지로 `System.arraycopy` — endive `write` 의 경계 검사/페이지 루프와
 *    같은 일을 하되 임시 연결 문자열이 없다. NUL 종단이 필요하면 1바이트를 직접 쓴다.
 * 접근이 막힌 환경(모듈 경로에서 endive 를 named module 로 올린 경우 등)이나 [ByteArrayMemory] 가 아니면
 * 자동으로 [Memory] 공개 API 로 떨어진다 — 결과는 같다.
 *
 * 동시성: 페이지 배열 자체는 `final` 이고 원소(페이지)는 memory.grow 때 채워진다. 직접 읽기 전에 [Memory.pages]
 * (volatile nPages 읽기)로 grow 와의 happens-before 를 만든다 — endive 의 readBytes 와 같은 가시성 보장.
 */
class LinearStrings(private val mem: Memory) {

    private val pages: Array<ByteArray?>? =
        if (PAGES != null && mem is ByteArrayMemory) @Suppress("UNCHECKED_CAST") (PAGES.get(mem) as Array<ByteArray?>) else null

    /** 페이지 직접 접근이 켜져 있는지 (진단·테스트용). */
    val direct: Boolean get() = pages != null

    private fun page(p: Int): ByteArray? {
        val ps = pages ?: return null
        mem.pages()                       // volatile 읽기 — grow 와 happens-before
        return ps[p ushr PAGE_SHIFT]
    }

    /** `p` 에서 시작하는 NUL 종단 문자열의 바이트 길이. */
    fun strlen(p: Int): Int {
        if (pages == null) {
            var q = p
            while (mem.read(q) != 0.toByte()) q++
            return q - p
        }
        var q = p
        while (true) {
            val pg = page(q) ?: return fallbackStrlen(q) + (q - p)
            var off = q and PAGE_MASK
            // 8바이트 정렬까지 바이트 단위, 그다음 8바이트씩 SWAR 영바이트 검사 (페이지 크기는 8의 배수)
            while (off < PAGE_SIZE && (off and 7) != 0) {
                if (pg[off] == 0.toByte()) return (q and PAGE_MASK.inv()) + off - p
                off++
            }
            while (off < PAGE_SIZE) {
                val v = LONG_LE.get(pg, off) as Long
                if (((v - 0x0101010101010101L) and v.inv() and (0x8080808080808080uL.toLong())) != 0L) {
                    while (pg[off] != 0.toByte()) off++
                    return (q and PAGE_MASK.inv()) + off - p
                }
                off += 8
            }
            q = (q and PAGE_MASK.inv()) + PAGE_SIZE
        }
    }

    private fun fallbackStrlen(p: Int): Int {
        var q = p
        while (mem.read(q) != 0.toByte()) q++
        return q - p
    }

    /** UTF-8 [n] 바이트 → String. */
    fun utf8(p: Int, n: Int): String {
        if (n == 0) return ""
        val off = p and PAGE_MASK
        if (off + n <= PAGE_SIZE) {
            val pg = page(p)
            if (pg != null) return String(pg, off, n, Charsets.UTF_8)
        }
        return mem.readString(p, n)
    }

    /** helpers.c `jvm_column_text`/`jvm_value_text` 의 (길이 << 32) | 포인터 → String. 포인터 0 이면 null. */
    fun packed(lenPtr: Long): String? {
        val p = lenPtr.toInt()
        return if (p == 0) null else utf8(p, (lenPtr ushr 32).toInt())
    }

    /** NUL 종단 UTF-8 → String. `p == 0` 이면 null. */
    fun cstr(p: Int): String? = if (p == 0) null else utf8(p, strlen(p))

    /** [n] 바이트 → 새 ByteArray (BLOB). 한 페이지 안이면 `copyOfRange` 한 번. */
    fun bytes(p: Int, n: Int): ByteArray {
        if (n == 0) return EMPTY
        val off = p and PAGE_MASK
        if (off + n <= PAGE_SIZE) {
            val pg = page(p)
            if (pg != null) return pg.copyOfRange(off, off + n)
        }
        return mem.readBytes(p, n)
    }

    /** 바이트 쓰기 (한 페이지 안이면 arraycopy 한 번). */
    fun write(p: Int, b: ByteArray, nulTerminate: Boolean = false) {
        val n = b.size
        val off = p and PAGE_MASK
        val pg = if (off + n + (if (nulTerminate) 1 else 0) <= PAGE_SIZE) page(p) else null
        if (pg != null) {
            System.arraycopy(b, 0, pg, off, n)
            if (nulTerminate) pg[off + n] = 0
        } else {
            mem.write(p, b)
            if (nulTerminate) mem.writeByte(p + n, 0)
        }
    }

    companion object {
        private const val PAGE_SHIFT = 16
        private const val PAGE_SIZE = 1 shl PAGE_SHIFT
        private const val PAGE_MASK = PAGE_SIZE - 1
        private val EMPTY = ByteArray(0)
        private val LONG_LE: VarHandle =
            MethodHandles.byteArrayViewVarHandle(LongArray::class.java, java.nio.ByteOrder.LITTLE_ENDIAN)

        /** ByteArrayMemory.pages (private final byte[][]) — 막혀 있으면 null → 공개 API 경로. */
        private val PAGES: VarHandle? = try {
            MethodHandles.privateLookupIn(ByteArrayMemory::class.java, MethodHandles.lookup())
                .findVarHandle(ByteArrayMemory::class.java, "pages", Array<ByteArray>::class.java)
        } catch (_: Throwable) {
            null
        }
    }
}

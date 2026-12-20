package org.example.sqlite.core

import run.endive.runtime.Memory

/*
 * Java String ↔ SQLite C 문자열 (UTF-8, 공유 선형 메모리) — endive [Memory] **공개 API** 위의 확장 함수 (BUILD.md §18).
 *
 * endive 1.0.1 의 문자열 default 메서드 중 느린 곳은 `readCString` 하나다: NUL 을 찾으려고 바이트마다 `read(int)`
 * (경계 검사 + 페이지 계산)를 부른다. 여기서는
 *  - 길이를 아는 값은 SQLite 가 준 길이로 바로 `readString` (column_bytes / value_bytes / helpers.c `jvm_*_text` 의
 *    (길이 << 32) | 포인터) — NUL 스캔 자체가 없다.
 *  - 길이를 모르는 것(컬럼 이름·errmsg·decltype 등)은 [cstrlen]: 8바이트 정렬까지만 바이트 단위, 이후 `readLong`
 *    으로 8바이트씩 SWAR 영바이트 검사.
 * 예전 구현(LinearStrings)은 `ByteArrayMemory` 의 private 페이지 배열을 리플렉션으로 직접 읽었다. 마이크로벤치는
 * 빨랐지만 끝단 쿼리 시간은 그대로였고(§18 측정), endive 내부 필드에 묶이는 것이 더 큰 위험이라 공개 API 로 되돌렸다.
 * (`Memory by …` 위임 래퍼는 wasm 의 모든 load/store 에 호출 한 단계를 더하므로 쓰지 않는다.)
 */

private const val HI = -0x7f7f7f7f7f7f7f80L      // 0x8080808080808080
private const val LO = 0x0101010101010101L
private val EMPTY = ByteArray(0)

/** `p` 의 NUL 종단 문자열 바이트 길이. */
internal fun Memory.cstrlen(p: Int): Int {
    var q = p
    while (q and 7 != 0) {
        if (read(q) == 0.toByte()) return q - p
        q++
    }
    while (true) {
        val v = readLong(q)
        if ((v - LO) and v.inv() and HI != 0L) {
            while (read(q) != 0.toByte()) q++
            return q - p
        }
        q += 8
    }
}

/**
 * NUL 종단 UTF-8 → String. `p == 0` 이면 null.
 * [PagedMemory] 는 페이지별 `readCString` (SegmentPage = 세그먼트 `getString`, §29: 100바이트 ~2.5배) 이 있어 그쪽으로.
 */
internal fun Memory.cstr(p: Int): String? = when {
    p == 0 -> null
    this is PagedMemory -> readCString(p)
    else -> utf8(p, cstrlen(p))
}

/** UTF-8 [n] 바이트 → String. */
internal fun Memory.utf8(p: Int, n: Int): String = if (n == 0) "" else readString(p, n)

/** helpers.c `jvm_column_text`/`jvm_value_text` 의 (길이 << 32) | 포인터 → String. 포인터 0 이면 null. */
internal fun Memory.packedText(lenPtr: Long): String? {
    val p = lenPtr.toInt()
    return if (p == 0) null else utf8(p, (lenPtr ushr 32).toInt())
}

/** [n] 바이트 → 새 ByteArray (BLOB). */
internal fun Memory.bytesAt(p: Int, n: Int): ByteArray = if (n == 0) EMPTY else readBytes(p, n)

/** 바이트 쓰기 + (선택) NUL 종단. */
internal fun Memory.putBytes(p: Int, b: ByteArray, nulTerminate: Boolean = false) {
    write(p, b)
    if (nulTerminate) writeByte(p + b.size, 0)
}

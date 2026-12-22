package org.example.sqlite.core;

import org.jspecify.annotations.NullMarked;
import run.endive.runtime.Memory;

/**
 * SQLite {@code walChecksumBytes} 의 빠른 경로 (BUILD §60). 빌드가 생성 코드의 그 메서드 맨 앞에
 * {@code if (WalChecksum.tryRun(...)) return;} 을 끼운다 ({@code build.gradle.kts} 의 {@code patchWalChecksum}) — false 면 원래 wasm 코드가 그대로 돈다.
 *
 * <p>계산은 원본과 같다: LE int 쌍마다 {@code s1 += a[i] + s2; s2 += a[i+1] + s1} (mod 2^32). 다른 점은 페이지 조회·경계 검사를
 * int 마다가 아니라 한 번만 하는 것뿐이다. false 를 돌려줄 땐 아무것도 쓰지 않은 상태다.
 */
@NullMarked
public final class WalChecksum {
    private WalChecksum() {}

    /** 인자는 C 함수와 같다 (주소는 linear memory 주소, {@code aIn} 0 = NULL). 처리했으면 true. */
    public static boolean tryRun(int nativeCksum, int a, int nByte, int aIn, int aOut, Memory memory) {
        // 작은 것(프레임 헤더 8, wal-index 헤더 40)은 원래 코드로 — 이득이 없다
        if (nativeCksum == 0 || nByte < 64 || (nByte & 7) != 0 || !(memory instanceof PagedMemory)) return false;
        Page p = ((PagedMemory) memory).pageOfRange(a, nByte);
        if (p == null) return false;   // 64KiB 페이지를 걸치거나 범위 밖
        int s1 = 0, s2 = 0;
        if (aIn != 0) { s1 = memory.readInt(aIn); s2 = memory.readInt(aIn + 4); }
        long s = p.walSum(a & (Page.SIZE - 1), nByte, s1, s2);
        memory.writeI32(aOut, (int) s);
        memory.writeI32(aOut + 4, (int) (s >>> 32));
        return true;
    }
}

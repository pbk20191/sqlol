package org.example.sqlite.core;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.nio.charset.Charset;

/**
 * linear memory 의 64KiB 페이지 하나 — {@link PagedMemory} 의 저장소 단위 (BUILD §31).
 *
 * <p>모든 {@code off} 는 페이지 안 오프셋이고 <b>범위는 호출자({@link PagedMemory})가 보장한다</b> — 여기선 검사하지 않는다.
 * 일반 접근은 LE·정렬 무관 ({@code off + 폭 <= SIZE} 일 때만 불린다). 원자 접근은 자연 정렬된 {@code off} 로만 불린다.
 * {@link #atomic()} 이 false 인 페이지는 원자 메서드를 일반 접근으로 구현한다 (비공유 메모리 전용 — {@link PagedMemory} 가 강제).
 *
 * <p>닫힌 계층: 생성자가 package-private 이라 이 패키지 밖에서는 상속할 수 없다. 구현은 {@link ArrayPage} ({@code byte[]}),
 * {@link BufferPage} ({@code ByteBuffer}), {@code SegmentPage} ({@code MemorySegment}, main 소스셋).
 * {@code sealed} 를 쓰지 않는 이유: 이 파일은 {@code --release 11} 이고, JIT 는 sealed 를 devirtualization 에 쓰지 않는다.
 */
@NullMarked
public abstract class Page {
    public static final int SIZE = 65536;

    Page() {}

    // ---- 일반 (LE) ----
    abstract byte get8(int off);
    abstract void set8(int off, byte v);
    abstract short get16(int off);
    abstract void set16(int off, short v);
    abstract int get32(int off);
    abstract void set32(int off, int v);
    abstract long get64(int off);
    abstract void set64(int off, long v);

    // ---- 원자 (정렬된 off) ----
    abstract int getVolatile32(int off);
    abstract void setVolatile32(int off, int v);
    abstract int getAndAdd32(int off, int d);
    abstract int getAndAnd32(int off, int m);
    abstract int getAndOr32(int off, int m);
    abstract int getAndXor32(int off, int m);
    abstract int getAndSet32(int off, int v);
    abstract int compareAndExchange32(int off, int expected, int replacement);

    abstract long getVolatile64(int off);
    abstract void setVolatile64(int off, long v);
    abstract long getAndAdd64(int off, long d);
    abstract long getAndAnd64(int off, long m);
    abstract long getAndOr64(int off, long m);
    abstract long getAndXor64(int off, long m);
    abstract long getAndSet64(int off, long v);
    abstract long compareAndExchange64(int off, long expected, long replacement);

    /** 원자 메서드가 진짜 원자인가. false 면 일반 접근 (비공유 메모리 전용). */
    abstract boolean atomic();

    // ---- 벌크 ----
    abstract void read(int off, byte[] dst, int dOff, int len);
    abstract void write(int off, byte[] src, int sOff, int len);
    abstract void fill(int off, int len, byte v);

    /**
     * 이 페이지 {@code [off, off+len)} → {@code dst} 페이지 {@code [dstOff, ...)}. 같은 페이지 안에서 겹쳐도 된다 (memmove).
     * 기본 = {@code byte[]} 경유 (먼저 다 읽으므로 겹침 안전). 같은 구체 타입끼리는 서브클래스가 네이티브 복사로 덮는다.
     */
    void copyTo(int off, Page dst, int dstOff, int len) {
        byte[] tmp = new byte[len];
        read(off, tmp, 0, len);
        dst.write(dstOff, tmp, 0, len);
    }

    /**
     * WAL 체크섬 누적 ({@link WalChecksum}): {@code [off, off+len)} 의 LE int 쌍마다 {@code s1 += x + s2; s2 += y + s1}.
     * {@code len} 은 8의 배수. 결과는 {@code s2 << 32 | s1}.
     */
    final long walSum(int off, int len, int s1, int s2) {
        for (int end = off + len; off < end; off += 8) {
            long v = get64(off);
            s1 += (int) v + s2;
            s2 += (int) (v >>> 32) + s1;
        }
        return ((long) s2 << 32) | (s1 & 0xFFFFFFFFL);
    }

    private static final long LO = 0x0101010101010101L;
    private static final long HI = 0x8080808080808080L;

    /**
     * {@code off} 부터 페이지 끝까지에서 첫 0 바이트의 오프셋, 없으면 -1.
     * {@code off} 를 감싸는 정렬 8바이트 워드부터 SWAR — 첫 워드의 {@code off} 앞 바이트는 0xFF 로 덮어 무시.
     */
    int indexOfZero(int off) {
        int w = off & ~7;
        long v = get64(w) | ((1L << ((off & 7) << 3)) - 1);
        while (true) {
            long z = (v - LO) & ~v & HI; // 가장 낮은 표시 바이트는 정확 (오탐은 진짜 0 보다 위 바이트에서만)
            if (z != 0) return w + (Long.numberOfTrailingZeros(z) >>> 3);
            w += 8;
            if (w >= SIZE) return -1;
            v = get64(w);
        }
    }

    /** NUL 종단 문자열을 이 페이지 안에서 끝낼 수 있으면 읽고, 아니면 null ({@link PagedMemory} 일반 경로로). */
    @Nullable String readCString(int off, Charset cs) { return null; }

    /** NUL 포함 전체를 이 페이지 안에 쓸 수 있으면 쓰고 true, 아니면 아무것도 쓰지 않고 false. */
    boolean writeCString(int off, String s, Charset cs) { return false; }
}

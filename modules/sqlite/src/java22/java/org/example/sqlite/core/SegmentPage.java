package org.example.sqlite.core;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * {@link MemorySegment} 페이지 (BUILD §29·§31, JDK 22+) — 기본은 JVM 힙 {@code long[]} 세그먼트, 네이티브·mapped 세그먼트도 된다.
 *
 * <p>JDK 22+ 에서 힙 원자 접근이 막히는 이유는 정렬이다: {@code byte[]} 힙 세그먼트의 최대 정렬은 1 이라
 * {@code JAVA_INT}/{@code JAVA_LONG} 원자 접근이 거부되고, 힙 ByteBuffer 는 "Atomic access not supported for heap buffer".
 * {@code long[]} 로 만든 힙 세그먼트는 8바이트 정렬이 보장되므로 int/long 원자 연산이 락 없이 VarHandle 로 된다.
 * 바이트 순서는 항상 LE 레이아웃으로만 접근한다 — 바탕 {@code long[]} 를 long 으로 직접 읽지 말 것.
 */
@NullMarked
public final class SegmentPage extends Page {
    private static final ByteOrder LE = ByteOrder.LITTLE_ENDIAN;
    private static final ValueLayout.OfByte U8 = ValueLayout.JAVA_BYTE;
    private static final ValueLayout.OfShort U16 = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(LE);
    private static final ValueLayout.OfInt U32 = ValueLayout.JAVA_INT_UNALIGNED.withOrder(LE);
    private static final ValueLayout.OfLong U64 = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(LE);
    /** 좌표 (MemorySegment, long offset). */
    private static final VarHandle INT = ValueLayout.JAVA_INT.withOrder(LE).varHandle();
    private static final VarHandle LONG = ValueLayout.JAVA_LONG.withOrder(LE).varHandle();

    private static final PageAllocator HEAP = new PageAllocator() {
        @Override public Page allocate() { return new SegmentPage(MemorySegment.ofArray(new long[SIZE / Long.BYTES])); }
        @Override public boolean atomic() { return true; }
        @Override public String toString() { return "SegmentPage.heap"; }
    };

    /** JVM 힙 {@code long[]} 페이지 (8바이트 정렬) — GC 가 회수, 원자 연산 락 없음. */
    public static PageAllocator heap() { return HEAP; }

    private final MemorySegment s;

    /** {@code seg} 를 페이지로 — 정확히 65536 바이트, 정렬 8 이상 (원자 연산). */
    SegmentPage(MemorySegment seg) {
        if (seg.byteSize() != SIZE) throw new IllegalArgumentException("page segment must be " + SIZE + " bytes: " + seg.byteSize());
        if (!aligned8(seg)) throw new IllegalArgumentException("page segment must be 8-byte aligned: " + seg);
        this.s = seg;
    }

    /**
     * 8바이트 정렬 보장 (원자 연산) — JDK 23 의 {@code maxByteAlignment()} 대신 22 에서 되는 판정 (§39 versions/22):
     * 네이티브(매핑 포함)는 주소, 힙은 {@code long[]}/{@code double[]} 바탕 + 오프셋 (byte[] 등은 배열 시작이 8 정렬 보장이 없다).
     */
    private static boolean aligned8(MemorySegment seg) {
        Object base = seg.heapBase().orElse(null);
        if (base != null && !(base instanceof long[]) && !(base instanceof double[])) return false;
        return seg.address() % Long.BYTES == 0;
    }

    // ---- 일반 ----
    @Override byte get8(int off) { return s.get(U8, off); }
    @Override void set8(int off, byte v) { s.set(U8, off, v); }
    @Override short get16(int off) { return s.get(U16, off); }
    @Override void set16(int off, short v) { s.set(U16, off, v); }
    @Override int get32(int off) { return s.get(U32, off); }
    @Override void set32(int off, int v) { s.set(U32, off, v); }
    @Override long get64(int off) { return s.get(U64, off); }
    @Override void set64(int off, long v) { s.set(U64, off, v); }

    // ---- 원자 ----
    @Override boolean atomic() { return true; }

    @Override int getVolatile32(int off) { return (int) INT.getVolatile(s, (long) off); }
    @Override void setVolatile32(int off, int v) { INT.setVolatile(s, (long) off, v); }
    @Override int getAndAdd32(int off, int d) { return (int) INT.getAndAdd(s, (long) off, d); }
    @Override int getAndAnd32(int off, int m) { return (int) INT.getAndBitwiseAnd(s, (long) off, m); }
    @Override int getAndOr32(int off, int m) { return (int) INT.getAndBitwiseOr(s, (long) off, m); }
    @Override int getAndXor32(int off, int m) { return (int) INT.getAndBitwiseXor(s, (long) off, m); }
    @Override int getAndSet32(int off, int v) { return (int) INT.getAndSet(s, (long) off, v); }
    @Override int compareAndExchange32(int off, int e, int r) { return (int) INT.compareAndExchange(s, (long) off, e, r); }

    @Override long getVolatile64(int off) { return (long) LONG.getVolatile(s, (long) off); }
    @Override void setVolatile64(int off, long v) { LONG.setVolatile(s, (long) off, v); }
    @Override long getAndAdd64(int off, long d) { return (long) LONG.getAndAdd(s, (long) off, d); }
    @Override long getAndAnd64(int off, long m) { return (long) LONG.getAndBitwiseAnd(s, (long) off, m); }
    @Override long getAndOr64(int off, long m) { return (long) LONG.getAndBitwiseOr(s, (long) off, m); }
    @Override long getAndXor64(int off, long m) { return (long) LONG.getAndBitwiseXor(s, (long) off, m); }
    @Override long getAndSet64(int off, long v) { return (long) LONG.getAndSet(s, (long) off, v); }
    @Override long compareAndExchange64(int off, long e, long r) { return (long) LONG.compareAndExchange(s, (long) off, e, r); }

    // ---- 벌크 ----
    @Override void read(int off, byte[] dst, int dOff, int len) { MemorySegment.copy(s, U8, off, dst, dOff, len); }
    @Override void write(int off, byte[] src, int sOff, int len) { MemorySegment.copy(src, sOff, s, U8, off, len); }
    @Override void fill(int off, int len, byte v) { (off == 0 && len == SIZE ? s : s.asSlice(off, len)).fill(v); }

    @Override
    void copyTo(int off, Page dst, int dstOff, int len) {
        if (dst instanceof SegmentPage d) MemorySegment.copy(s, off, d.s, dstOff, len); // 같은 세그먼트 겹침 = memmove
        else super.copyTo(off, dst, dstOff, len);
    }

    // ---- C 문자열 — 세그먼트 getString/setString 을 페이지 안에서 ----
    // getString/setString 의 종단자 폭은 charset 을 따른다 (UTF-16 이면 2바이트). endive 의미는 항상 0 바이트 하나라서
    // 한 바이트 종단 charset 만 여기서 처리하고 나머지는 PagedMemory 일반 경로(strlen + 벌크).

    /** 0 바이트 하나가 종단자인 charset 의 문자당 최대 바이트 수, 아니면 0. */
    private static int maxBytesPerChar(Charset cs) {
        if (cs == StandardCharsets.UTF_8) return 3; // 보충 문자 = char 2개 → 4바이트, char 당 3 이하
        if (cs == StandardCharsets.US_ASCII || cs == StandardCharsets.ISO_8859_1) return 1;
        return 0;
    }

    @Override
    @Nullable String readCString(int off, Charset cs) {
        if (maxBytesPerChar(cs) == 0) return null;
        try {
            return s.getString(off, cs);   // JDK 의 SWAR strlen
        } catch (IndexOutOfBoundsException pageEndBeforeNul) {
            return null;                   // 페이지 안에 NUL 이 없음 → 일반 경로
        }
    }

    @Override
    boolean writeCString(int off, String str, Charset cs) {
        int k = maxBytesPerChar(cs);
        // 최악 길이 + NUL 이 이 페이지 안에 확실히 들어갈 때만 — 쓰다가 경계에서 실패하는 부분 쓰기가 없다.
        if (k == 0 || (long) str.length() * k + 1 > SIZE - off) return false;
        s.setString(off, str, cs);
        return true;
    }
}

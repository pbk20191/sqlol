package org.example.sqlite.core;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * {@code byte[65536]} 페이지 (BUILD §31). <b>최저 JVM = 11</b> ({@code --release 11}).
 *
 * <p>접근 = {@link MethodHandles#byteArrayViewVarHandle} (LE). JDK 22+ 는 {@code byte[]} 뷰의 원자 접근을 막았으므로
 * ({@link #ATOMICS} 로 감지) 그때 {@code atomic()=false} — 원자 메서드 = 일반 접근, 비공유 메모리 전용.
 */
@NullMarked
public final class ArrayPage extends Page {
    private static final VarHandle I16 = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle I32 = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle I64 = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    /** 이 JVM 에서 {@code byte[]} 뷰 VarHandle 원자 접근이 되는가 (JDK 11~21 true, 22+ false). */
    public static final boolean ATOMICS = probeAtomics();

    private static final PageAllocator ALLOC = new PageAllocator() {
        @Override public Page allocate() { return new ArrayPage(); }
        @Override public boolean atomic() { return ATOMICS; }
        @Override public String toString() { return "ArrayPage"; }
    };

    /** {@code byte[]} 페이지 allocator. 공유 메모리는 {@link #ATOMICS} 일 때만. */
    public static PageAllocator allocator() { return ALLOC; }

    private static boolean probeAtomics() {
        try {
            // 배열 원소 정렬이 보장되는 위치 (byte[] 데이터 시작은 8바이트 정렬)
            I32.getAndAdd(new byte[16], 0, 0);
            return true;
        } catch (IllegalStateException | UnsupportedOperationException e) {
            return false;
        }
    }

    private final byte[] a = new byte[SIZE];

    ArrayPage() {}

    // ---- 일반 ----
    @Override byte get8(int off) { return a[off]; }
    @Override void set8(int off, byte v) { a[off] = v; }
    @Override short get16(int off) { return (short) I16.get(a, off); }
    @Override void set16(int off, short v) { I16.set(a, off, v); }
    @Override int get32(int off) { return (int) I32.get(a, off); }
    @Override void set32(int off, int v) { I32.set(a, off, v); }
    @Override long get64(int off) { return (long) I64.get(a, off); }
    @Override void set64(int off, long v) { I64.set(a, off, v); }

    // ---- 원자 (ATOMICS=false 면 일반 접근) ----
    @Override boolean atomic() { return ATOMICS; }

    @Override int getVolatile32(int off) { return ATOMICS ? (int) I32.getVolatile(a, off) : (int) I32.get(a, off); }
    @Override void setVolatile32(int off, int v) { if (ATOMICS) I32.setVolatile(a, off, v); else I32.set(a, off, v); }
    @Override int getAndAdd32(int off, int d) {
        if (ATOMICS) return (int) I32.getAndAdd(a, off, d);
        int o = get32(off); set32(off, o + d); return o;
    }
    @Override int getAndAnd32(int off, int m) {
        if (ATOMICS) return (int) I32.getAndBitwiseAnd(a, off, m);
        int o = get32(off); set32(off, o & m); return o;
    }
    @Override int getAndOr32(int off, int m) {
        if (ATOMICS) return (int) I32.getAndBitwiseOr(a, off, m);
        int o = get32(off); set32(off, o | m); return o;
    }
    @Override int getAndXor32(int off, int m) {
        if (ATOMICS) return (int) I32.getAndBitwiseXor(a, off, m);
        int o = get32(off); set32(off, o ^ m); return o;
    }
    @Override int getAndSet32(int off, int v) {
        if (ATOMICS) return (int) I32.getAndSet(a, off, v);
        int o = get32(off); set32(off, v); return o;
    }
    @Override int compareAndExchange32(int off, int e, int r) {
        if (ATOMICS) return (int) I32.compareAndExchange(a, off, e, r);
        int o = get32(off); if (o == e) set32(off, r); return o;
    }

    @Override long getVolatile64(int off) { return ATOMICS ? (long) I64.getVolatile(a, off) : (long) I64.get(a, off); }
    @Override void setVolatile64(int off, long v) { if (ATOMICS) I64.setVolatile(a, off, v); else I64.set(a, off, v); }
    @Override long getAndAdd64(int off, long d) {
        if (ATOMICS) return (long) I64.getAndAdd(a, off, d);
        long o = get64(off); set64(off, o + d); return o;
    }
    @Override long getAndAnd64(int off, long m) {
        if (ATOMICS) return (long) I64.getAndBitwiseAnd(a, off, m);
        long o = get64(off); set64(off, o & m); return o;
    }
    @Override long getAndOr64(int off, long m) {
        if (ATOMICS) return (long) I64.getAndBitwiseOr(a, off, m);
        long o = get64(off); set64(off, o | m); return o;
    }
    @Override long getAndXor64(int off, long m) {
        if (ATOMICS) return (long) I64.getAndBitwiseXor(a, off, m);
        long o = get64(off); set64(off, o ^ m); return o;
    }
    @Override long getAndSet64(int off, long v) {
        if (ATOMICS) return (long) I64.getAndSet(a, off, v);
        long o = get64(off); set64(off, v); return o;
    }
    @Override long compareAndExchange64(int off, long e, long r) {
        if (ATOMICS) return (long) I64.compareAndExchange(a, off, e, r);
        long o = get64(off); if (o == e) set64(off, r); return o;
    }

    // ---- 벌크 ----
    @Override void read(int off, byte[] dst, int dOff, int len) { System.arraycopy(a, off, dst, dOff, len); }
    @Override void write(int off, byte[] src, int sOff, int len) { System.arraycopy(src, sOff, a, off, len); }
    @Override void fill(int off, int len, byte v) { Arrays.fill(a, off, off + len, v); }

    @Override
    void copyTo(int off, Page dst, int dstOff, int len) {
        if (dst instanceof ArrayPage) System.arraycopy(a, off, ((ArrayPage) dst).a, dstOff, len); // 겹침 = memmove
        else dst.write(dstOff, a, off, len);   // 원본 배열에서 바로 (다른 종류 페이지라 겹칠 수 없음)
    }
}

package org.example.sqlite.core;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * {@link ByteBuffer} 페이지 — direct / heap / mapped (BUILD §25·§29·§31). <b>최저 JVM = 11</b> ({@code --release 11}).
 *
 * <ul>
 *   <li>position/limit 을 절대 건드리지 않는다 (공유 메모리 스레드 안전). 단일 값 = 절대 {@code getInt(int)} 등.</li>
 *   <li>벌크 = 절대 인덱스 {@code get/put(int, byte[], int, int)} (JDK 13+), {@code put(int, ByteBuffer, int, int)} (JDK 16+) —
 *       {@link MethodHandles#publicLookup()} 으로 클래스 초기화 때 찾아 {@code static final}. 없으면(JDK 11/12) 호출 지역 {@code duplicate()} 뷰.</li>
 *   <li>원자 = {@link MethodHandles#byteBufferViewVarHandle} (int/long). heap 버퍼의 VarHandle 원자 접근은 JDK 11~21 만 되고
 *       22+ 는 "Atomic access not supported for heap buffer" — {@link #HEAP_ATOMICS} 로 감지해 그때 heap 페이지는
 *       {@code atomic()=false} (원자 메서드 = 일반 접근, 비공유 메모리 전용).</li>
 * </ul>
 */
@NullMarked
public final class BufferPage extends Page {
    private static final VarHandle INT = MethodHandles.byteBufferViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG = MethodHandles.byteBufferViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final byte[] ZEROS = new byte[SIZE];

    /** {@code ByteBuffer.get(int, byte[], int, int)} (JDK 13+), 없으면 null. 타입 (ByteBuffer,int,byte[],int,int)void. */
    private static final @Nullable MethodHandle ABS_GET = findAbsolute("get", byte[].class);
    /** {@code ByteBuffer.put(int, byte[], int, int)} (JDK 13+), 없으면 null. */
    private static final @Nullable MethodHandle ABS_PUT = findAbsolute("put", byte[].class);
    /** {@code ByteBuffer.put(int, ByteBuffer, int, int)} (JDK 16+), 없으면 null. 타입 (ByteBuffer,int,ByteBuffer,int,int)void. */
    private static final @Nullable MethodHandle ABS_PUT_BUF = findAbsolute("put", ByteBuffer.class);
    /** 이 JVM 에서 heap ByteBuffer 의 VarHandle 원자 접근이 되는가 (JDK 11~21 true, 22+ false). */
    public static final boolean HEAP_ATOMICS = probeHeapAtomics();

    private static final PageAllocator DIRECT = new PageAllocator() {
        @Override public Page allocate() { return new BufferPage(ByteBuffer.allocateDirect(SIZE)); }
        @Override public boolean atomic() { return true; }
        @Override public String toString() { return "BufferPage.direct"; }
    };
    private static final PageAllocator HEAP = new PageAllocator() {
        @Override public Page allocate() { return new BufferPage(ByteBuffer.allocate(SIZE)); }
        @Override public boolean atomic() { return HEAP_ATOMICS; }
        @Override public String toString() { return "BufferPage.heap"; }
    };

    /** {@link ByteBuffer#allocateDirect} 페이지 — 힙 밖, {@code -XX:MaxDirectMemorySize} 안, 원자 연산 모든 JDK. */
    public static PageAllocator direct() { return DIRECT; }

    /** {@link ByteBuffer#allocate} 페이지 — JVM 힙. 공유 메모리는 JDK 11~21 에서만 ({@link #HEAP_ATOMICS}). */
    public static PageAllocator heap() { return HEAP; }

    private static @Nullable MethodHandle findAbsolute(String name, Class<?> src) {
        try {
            return MethodHandles.publicLookup()
                    .findVirtual(ByteBuffer.class, name, MethodType.methodType(ByteBuffer.class, int.class, src, int.class, int.class))
                    .asType(MethodType.methodType(void.class, ByteBuffer.class, int.class, src, int.class, int.class));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static boolean probeHeapAtomics() {
        try {
            INT.getAndAdd(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN), 0, 0);
            return true;
        } catch (IllegalStateException | UnsupportedOperationException e) {
            return false;
        }
    }

    /** 진단용 — 이 JVM 에서 고른 경로. */
    public static String capabilities() {
        return "java=" + Runtime.version().feature() + " absBulk=" + (ABS_GET != null && ABS_PUT != null)
                + " absBufBulk=" + (ABS_PUT_BUF != null) + " heapAtomics=" + HEAP_ATOMICS;
    }

    private final ByteBuffer b;
    private final boolean atomic;

    /** {@code buf} 의 [0, 65536) 를 페이지로 (direct·heap·mapped). 용량이 정확히 65536 이어야 한다. */
    BufferPage(ByteBuffer buf) {
        if (buf.capacity() != SIZE) throw new IllegalArgumentException("page buffer must be " + SIZE + " bytes: " + buf.capacity());
        // direct 버퍼의 원자 연산(VarHandle)은 정렬된 주소에서만 — 페이지 시작이 8바이트 정렬이어야 페이지 안 정렬 = 실제 정렬
        if (buf.isDirect() && buf.alignmentOffset(0, 8) != 0)
            throw new IllegalArgumentException("direct page buffer must be 8-byte aligned (offset " + buf.alignmentOffset(0, 8) + ")");
        this.b = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        this.atomic = buf.isDirect() || HEAP_ATOMICS;
    }

    private static RuntimeException rethrow(Throwable t) {
        if (t instanceof RuntimeException) return (RuntimeException) t;
        if (t instanceof Error) throw (Error) t;
        return new IllegalStateException(t);
    }

    // ---- 일반 ----
    @Override byte get8(int off) { return b.get(off); }
    @Override void set8(int off, byte v) { b.put(off, v); }
    @Override short get16(int off) { return b.getShort(off); }
    @Override void set16(int off, short v) { b.putShort(off, v); }
    @Override int get32(int off) { return b.getInt(off); }
    @Override void set32(int off, int v) { b.putInt(off, v); }
    @Override long get64(int off) { return b.getLong(off); }
    @Override void set64(int off, long v) { b.putLong(off, v); }

    // ---- 원자 (atomic=false 면 일반 접근) ----
    @Override boolean atomic() { return atomic; }

    @Override int getVolatile32(int off) { return atomic ? (int) INT.getVolatile(b, off) : b.getInt(off); }
    @Override void setVolatile32(int off, int v) { if (atomic) INT.setVolatile(b, off, v); else b.putInt(off, v); }
    @Override int getAndAdd32(int off, int d) {
        if (atomic) return (int) INT.getAndAdd(b, off, d);
        int o = b.getInt(off); b.putInt(off, o + d); return o;
    }
    @Override int getAndAnd32(int off, int m) {
        if (atomic) return (int) INT.getAndBitwiseAnd(b, off, m);
        int o = b.getInt(off); b.putInt(off, o & m); return o;
    }
    @Override int getAndOr32(int off, int m) {
        if (atomic) return (int) INT.getAndBitwiseOr(b, off, m);
        int o = b.getInt(off); b.putInt(off, o | m); return o;
    }
    @Override int getAndXor32(int off, int m) {
        if (atomic) return (int) INT.getAndBitwiseXor(b, off, m);
        int o = b.getInt(off); b.putInt(off, o ^ m); return o;
    }
    @Override int getAndSet32(int off, int v) {
        if (atomic) return (int) INT.getAndSet(b, off, v);
        int o = b.getInt(off); b.putInt(off, v); return o;
    }
    @Override int compareAndExchange32(int off, int e, int r) {
        if (atomic) return (int) INT.compareAndExchange(b, off, e, r);
        int o = b.getInt(off); if (o == e) b.putInt(off, r); return o;
    }

    @Override long getVolatile64(int off) { return atomic ? (long) LONG.getVolatile(b, off) : b.getLong(off); }
    @Override void setVolatile64(int off, long v) { if (atomic) LONG.setVolatile(b, off, v); else b.putLong(off, v); }
    @Override long getAndAdd64(int off, long d) {
        if (atomic) return (long) LONG.getAndAdd(b, off, d);
        long o = b.getLong(off); b.putLong(off, o + d); return o;
    }
    @Override long getAndAnd64(int off, long m) {
        if (atomic) return (long) LONG.getAndBitwiseAnd(b, off, m);
        long o = b.getLong(off); b.putLong(off, o & m); return o;
    }
    @Override long getAndOr64(int off, long m) {
        if (atomic) return (long) LONG.getAndBitwiseOr(b, off, m);
        long o = b.getLong(off); b.putLong(off, o | m); return o;
    }
    @Override long getAndXor64(int off, long m) {
        if (atomic) return (long) LONG.getAndBitwiseXor(b, off, m);
        long o = b.getLong(off); b.putLong(off, o ^ m); return o;
    }
    @Override long getAndSet64(int off, long v) {
        if (atomic) return (long) LONG.getAndSet(b, off, v);
        long o = b.getLong(off); b.putLong(off, v); return o;
    }
    @Override long compareAndExchange64(int off, long e, long r) {
        if (atomic) return (long) LONG.compareAndExchange(b, off, e, r);
        long o = b.getLong(off); if (o == e) b.putLong(off, r); return o;
    }

    // ---- 벌크 ----
    @Override
    void read(int off, byte[] dst, int dOff, int len) {
        if (ABS_GET != null) {
            try { ABS_GET.invokeExact(b, off, dst, dOff, len); } catch (Throwable t) { throw rethrow(t); }
        } else {
            ByteBuffer d = b.duplicate();
            d.position(off);
            d.get(dst, dOff, len);
        }
    }

    @Override
    void write(int off, byte[] src, int sOff, int len) {
        if (ABS_PUT != null) {
            try { ABS_PUT.invokeExact(b, off, src, sOff, len); } catch (Throwable t) { throw rethrow(t); }
        } else {
            ByteBuffer d = b.duplicate();
            d.position(off);
            d.put(src, sOff, len);
        }
    }

    @Override
    void fill(int off, int len, byte v) {
        if (v == 0) { write(off, ZEROS, 0, len); return; }
        // 0 아닌 값: 할당 없이 절대 putLong (앞뒤 정렬 안 된 바이트만 put)
        int end = off + len;
        while (off < end && (off & 7) != 0) b.put(off++, v);
        long w = (v & 0xFFL) * 0x0101010101010101L;
        for (; off + 8 <= end; off += 8) b.putLong(off, w);
        while (off < end) b.put(off++, v);
    }

    @Override
    void copyTo(int off, Page dst, int dstOff, int len) {
        if (dst instanceof BufferPage && ABS_PUT_BUF != null) {
            // put(int, ByteBuffer, int, int) 는 같은 버퍼 겹침도 memmove 의미
            try { ABS_PUT_BUF.invokeExact(((BufferPage) dst).b, dstOff, b, off, len); } catch (Throwable t) { throw rethrow(t); }
        } else {
            super.copyTo(off, dst, dstOff, len);
        }
    }
}

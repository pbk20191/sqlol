package org.example.sqlite.core;

import static java.lang.Math.min;
import static run.endive.runtime.ConstantEvaluators.computeConstantValue;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import run.endive.runtime.Instance;
import run.endive.runtime.Memory;
import run.endive.runtime.WasmInterruptedException;
import run.endive.runtime.WasmRuntimeException;
import run.endive.wasm.UninstantiableException;
import run.endive.wasm.WasmEngineException;
import run.endive.wasm.types.ActiveDataSegment;
import run.endive.wasm.types.DataSegment;
import run.endive.wasm.types.MemoryLimits;
import run.endive.wasm.types.PassiveDataSegment;

/**
 * 스레드 안전한 ByteBuffer 기반 linear memory (BUILD §25). 페이지는 direct 또는 heap ByteBuffer ({@link Pages}).
 *
 * <p><b>최저 JVM = 11</b> (endive 와 같음). 이 파일만 {@code src/compat} 소스셋에서 {@code --release 11} 로 컴파일한다 —
 * Java 14+ 문법(switch 식, instanceof 패턴) 금지, JDK 12+ API 는 정적 참조 금지.
 *
 * <p>endive 의 {@code ByteBufferMemory} 는 벌크 read/write 를 {@code position(off); put/get(...)} 상대 연산으로 한다.
 * position 은 버퍼(페이지) 하나에 하나뿐이라 두 스레드가 같은 페이지에 벌크 접근하면 서로의 위치로 쓴다 (공유 메모리에서 오염).
 * 여기서는 position/limit 을 절대 건드리지 않는다:
 * <ul>
 *   <li>벌크 = 절대 인덱스 {@code get/put(int, byte[], int, int)} (JDK 13+), {@code put(int, ByteBuffer, int, int)} (JDK 16+).
 *       {@link MethodHandles#publicLookup()} 으로 클래스 초기화 때 한 번 찾아 {@code static final} 로 둔다 (JIT 상수 → 인라인).
 *       없으면(JDK 11/12) 호출마다 {@code duplicate()} 한 뷰의 position 을 쓴다 — 뷰가 호출 지역이라 공유 position 이 없다.</li>
 *   <li>단일 값 = {@code getInt(int)} 등 절대 접근 (JDK 1.4+).</li>
 *   <li>원자 연산 = {@link MethodHandles#byteBufferViewVarHandle} (int/long). byte/short 는 감싸는 정렬 int 에 CAS 루프.</li>
 *   <li>grow 는 페이지를 덧붙이기만 한다. wait/notify 는 주소별 ReentrantLock+Condition.</li>
 * </ul>
 *
 * <p><b>heap 페이지와 원자 연산</b>: JDK 11~21 은 heap ByteBuffer VarHandle 원자 접근을 지원하지만 JDK 22+ 는
 * "Atomic access not supported for heap buffer" 로 막았다 ({@link #HEAP_ATOMICS} 로 감지).
 * 그 JVM 에서 heap 페이지는 비공유 메모리(스레드 하나 → 원자 연산 = 일반 접근)만 허용하고, 공유 메모리면 생성 시 거부한다 —
 * JDK 22+ 의 공유 heap 메모리는 {@code SegmentMemory} ({@code long[]} 세그먼트).
 */
public final class NioBufferMemory implements Memory {
    /** 페이지 저장소. */
    public enum Pages {
        /** {@link ByteBuffer#allocateDirect} — 힙 밖, {@code -XX:MaxDirectMemorySize} 안, 원자 연산 모든 JDK. */
        DIRECT,
        /** {@link ByteBuffer#allocate} — JVM 힙, GC 회수. 공유 메모리는 JDK 11~21 에서만 ({@link #HEAP_ATOMICS}). */
        HEAP
    }

    private static final int PAGE_SHIFT = 16;
    private static final int PAGE_MASK = PAGE_SIZE - 1;
    private static final VarHandle INT = MethodHandles.byteBufferViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG = MethodHandles.byteBufferViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final byte[] ZEROS = new byte[PAGE_SIZE];

    /** {@code ByteBuffer.get(int, byte[], int, int)} (JDK 13+), 없으면 null. 타입 (ByteBuffer,int,byte[],int,int)void. */
    private static final MethodHandle ABS_GET = findAbsolute("get", byte[].class);
    /** {@code ByteBuffer.put(int, byte[], int, int)} (JDK 13+), 없으면 null. */
    private static final MethodHandle ABS_PUT = findAbsolute("put", byte[].class);
    /** {@code ByteBuffer.put(int, ByteBuffer, int, int)} (JDK 16+), 없으면 null. 타입 (ByteBuffer,int,ByteBuffer,int,int)void. */
    private static final MethodHandle ABS_PUT_BUF = findAbsolute("put", ByteBuffer.class);
    /** 이 JVM 에서 heap ByteBuffer 의 VarHandle 원자 접근이 되는가 (JDK 11~21 true, 22+ false). */
    public static final boolean HEAP_ATOMICS = probeHeapAtomics();

    private static MethodHandle findAbsolute(String name, Class<?> src) {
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

    private final MemoryLimits limits;
    private final Pages kind;
    /** false = 원자 연산을 일반 접근으로 (heap 페이지 + 원자 미지원 JVM + 비공유 메모리일 때만). */
    private final boolean atomic;
    private final ByteBuffer[] pages;
    private volatile int nPages;
    private final ReentrantLock growLock = new ReentrantLock();
    private DataSegment[] dataSegments;

    public NioBufferMemory(MemoryLimits limits) { this(limits, Pages.DIRECT); }

    public NioBufferMemory(MemoryLimits limits, Pages kind) {
        this.atomic = kind == Pages.DIRECT || HEAP_ATOMICS;
        if (!atomic && limits.shared())
            throw new UnsupportedOperationException("shared memory with HEAP pages needs heap ByteBuffer atomics, unsupported on Java "
                    + Runtime.version().feature() + " (22+): use Pages.DIRECT or SegmentMemory");
        this.limits = limits;
        this.kind = kind;
        this.pages = new ByteBuffer[min(limits.maximumPages(), RUNTIME_MAX_PAGES)];
        for (int i = 0; i < limits.initialPages(); i++) pages[i] = newPage();
        this.nPages = limits.initialPages();
    }

    public Pages pagesKind() { return kind; }

    private ByteBuffer newPage() {
        ByteBuffer b = kind == Pages.DIRECT ? ByteBuffer.allocateDirect(PAGE_SIZE) : ByteBuffer.allocate(PAGE_SIZE);
        return b.order(ByteOrder.LITTLE_ENDIAN);
    }

    // ---- 절대 벌크 (JDK 13/16+ 은 MethodHandle, 아니면 호출 지역 duplicate) ----

    private static RuntimeException rethrow(Throwable t) {
        if (t instanceof RuntimeException) return (RuntimeException) t;
        if (t instanceof Error) throw (Error) t;
        return new IllegalStateException(t);
    }

    private static void getBytes(ByteBuffer page, int po, byte[] dst, int off, int n) {
        if (ABS_GET != null) {
            try { ABS_GET.invokeExact(page, po, dst, off, n); } catch (Throwable t) { throw rethrow(t); }
        } else {
            ByteBuffer d = page.duplicate();
            d.position(po);
            d.get(dst, off, n);
        }
    }

    private static void putBytes(ByteBuffer page, int po, byte[] src, int off, int n) {
        if (ABS_PUT != null) {
            try { ABS_PUT.invokeExact(page, po, src, off, n); } catch (Throwable t) { throw rethrow(t); }
        } else {
            ByteBuffer d = page.duplicate();
            d.position(po);
            d.put(src, off, n);
        }
    }

    /** 페이지 안 조각 복사 (겹쳐도 됨 = memmove). */
    private static void copyChunk(ByteBuffer dst, int dpo, ByteBuffer src, int spo, int n) {
        if (ABS_PUT_BUF != null) {
            try { ABS_PUT_BUF.invokeExact(dst, dpo, src, spo, n); } catch (Throwable t) { throw rethrow(t); }
        } else {
            byte[] tmp = new byte[n]; // 먼저 다 읽으므로 겹침 안전
            getBytes(src, spo, tmp, 0, n);
            putBytes(dst, dpo, tmp, 0, n);
        }
    }

    // ---- 크기 ----

    @Override public int pages() { return nPages; }
    @Override public int initialPages() { return limits.initialPages(); }
    @Override public int maximumPages() { return min(limits.maximumPages(), RUNTIME_MAX_PAGES); }
    @Override public boolean shared() { return limits.shared(); }
    private int sizeInBytes() { return PAGE_SIZE * nPages; }

    @Override
    public int grow(int size) {
        growLock.lock();
        try {
            int prev = nPages, n = prev + size;
            if (n > maximumPages() || n < prev) return -1;
            for (int i = prev; i < n; i++) pages[i] = newPage();
            nPages = n; // volatile 발행
            return prev;
        } finally {
            growLock.unlock();
        }
    }

    // ---- 초기화 ----

    @Override
    public void initialize(Instance instance, DataSegment[] dataSegments) { initialize(instance, dataSegments, 0); }

    @Override
    public void initialize(Instance instance, DataSegment[] dataSegments, int memoryIndex) {
        this.dataSegments = dataSegments;
        if (dataSegments == null) return;
        for (DataSegment s : dataSegments) {
            if (s instanceof ActiveDataSegment) {
                ActiveDataSegment seg = (ActiveDataSegment) s;
                if (seg.index() != memoryIndex) continue;
                byte[] data = seg.data();
                int offset = (int) computeConstantValue(instance, seg.offsetInstructions())[0];
                if (offset < 0 || (long) offset + data.length > sizeInBytes())
                    throw new UninstantiableException("out of bounds memory access: data segment at " + offset);
                write(offset, data, 0, data.length);
            } else if (!(s instanceof PassiveDataSegment)) {
                throw new WasmEngineException("Data segment should be active or passive: " + s);
            }
        }
    }

    @Override
    public void initPassiveSegment(int segmentId, int dest, int offset, int size) {
        write(dest, dataSegments[segmentId].data(), offset, size);
    }

    @Override
    public void drop(int segment) { dataSegments[segment] = PassiveDataSegment.EMPTY; }

    // ---- 경계 ----

    private void checkBounds(int addr, int size) {
        if (addr < 0 || size < 0 || (long) addr + size > sizeInBytes()) throw oob(addr, size);
    }

    private WasmRuntimeException oob(int addr, int size) {
        return new WasmRuntimeException("out of bounds memory access: attempted to access address: " + addr
                + " but limit is: " + sizeInBytes() + " and size: " + size);
    }

    private RuntimeException wrap(RuntimeException e, int addr, int size) {
        return (e instanceof IndexOutOfBoundsException || e instanceof NullPointerException) ? oob(addr, size) : e;
    }

    /** 경계 검사 없이 — 할당 안 된 칸은 null 이라 NPE/IOOBE 를 [wrap] 이 out of bounds 로 바꾼다 (핫패스 volatile 읽기 제거). */
    private ByteBuffer page(int addr) { return pages[addr >>> PAGE_SHIFT]; }

    // ---- 벌크 ----

    @Override
    public void write(int addr, byte[] data, int offset, int size) {
        if (offset < 0 || size < 0 || offset + size > data.length) throw oob(offset, size);
        checkBounds(addr, size);
        while (size > 0) {
            int po = addr & PAGE_MASK, chunk = min(size, PAGE_SIZE - po);
            putBytes(pages[addr >>> PAGE_SHIFT], po, data, offset, chunk);
            addr += chunk; offset += chunk; size -= chunk;
        }
    }

    @Override
    public byte[] readBytes(int addr, int len) {
        checkBounds(addr, len);
        byte[] out = new byte[len];
        int d = 0;
        while (len > 0) {
            int po = addr & PAGE_MASK, chunk = min(len, PAGE_SIZE - po);
            getBytes(pages[addr >>> PAGE_SHIFT], po, out, d, chunk);
            addr += chunk; d += chunk; len -= chunk;
        }
        return out;
    }

    @Override
    public void zero() { fill((byte) 0, 0, sizeInBytes()); }

    @Override
    public void fill(byte value, int fromIndex, int toIndex) {
        int addr = fromIndex, rem = toIndex - fromIndex;
        checkBounds(addr, rem);
        byte[] src = value == 0 ? ZEROS : filled(value, min(rem, PAGE_SIZE));
        while (rem > 0) {
            int po = addr & PAGE_MASK, chunk = min(rem, PAGE_SIZE - po);
            putBytes(pages[addr >>> PAGE_SHIFT], po, src, 0, chunk);
            addr += chunk; rem -= chunk;
        }
    }

    private static byte[] filled(byte v, int n) {
        byte[] b = new byte[n];
        java.util.Arrays.fill(b, v);
        return b;
    }

    @Override
    public void copy(int dest, int src, int size) {
        checkBounds(dest, size);
        checkBounds(src, size);
        if (dest > src && dest < src + size) {
            // 겹침, dest 가 뒤: 뒤에서부터 페이지 단위 조각
            dest += size; src += size;
            while (size > 0) {
                int da = (dest & PAGE_MASK) == 0 ? PAGE_SIZE : dest & PAGE_MASK;
                int sa = (src & PAGE_MASK) == 0 ? PAGE_SIZE : src & PAGE_MASK;
                int chunk = min(size, min(da, sa));
                dest -= chunk; src -= chunk; size -= chunk;
                copyChunk(pages[dest >>> PAGE_SHIFT], dest & PAGE_MASK, pages[src >>> PAGE_SHIFT], src & PAGE_MASK, chunk);
            }
        } else {
            while (size > 0) {
                int chunk = min(size, PAGE_SIZE - Math.max(dest & PAGE_MASK, src & PAGE_MASK));
                copyChunk(pages[dest >>> PAGE_SHIFT], dest & PAGE_MASK, pages[src >>> PAGE_SHIFT], src & PAGE_MASK, chunk);
                dest += chunk; src += chunk; size -= chunk;
            }
        }
    }

    // ---- 단일 값 (페이지 경계를 넘으면 바이트 조립) ----

    @Override
    public byte read(int addr) {
        try { return page(addr).get(addr & PAGE_MASK); } catch (RuntimeException e) { throw wrap(e, addr, 1); }
    }

    @Override
    public void writeByte(int addr, byte data) {
        try { page(addr).put(addr & PAGE_MASK, data); } catch (RuntimeException e) { throw wrap(e, addr, 1); }
    }

    @Override
    public short readShort(int addr) {
        int off = addr & PAGE_MASK;
        if (off + 2 <= PAGE_SIZE) {
            try { return page(addr).getShort(off); } catch (RuntimeException e) { throw wrap(e, addr, 2); }
        }
        return (short) ((read(addr) & 0xFF) | (read(addr + 1) << 8));
    }

    @Override
    public void writeShort(int addr, short data) {
        int off = addr & PAGE_MASK;
        if (off + 2 <= PAGE_SIZE) {
            try { page(addr).putShort(off, data); return; } catch (RuntimeException e) { throw wrap(e, addr, 2); }
        }
        checkBounds(addr, 2);
        writeByte(addr, (byte) data);
        writeByte(addr + 1, (byte) (data >>> 8));
    }

    @Override public long readU16(int addr) { return readShort(addr) & 0xFFFFL; }

    @Override
    public int readInt(int addr) {
        int off = addr & PAGE_MASK;
        if (off + 4 <= PAGE_SIZE) {
            try { return page(addr).getInt(off); } catch (RuntimeException e) { throw wrap(e, addr, 4); }
        }
        checkBounds(addr, 4);
        int v = 0;
        for (int i = 3; i >= 0; i--) v = (v << 8) | (read(addr + i) & 0xFF);
        return v;
    }

    @Override
    public void writeI32(int addr, int data) {
        int off = addr & PAGE_MASK;
        if (off + 4 <= PAGE_SIZE) {
            try { page(addr).putInt(off, data); return; } catch (RuntimeException e) { throw wrap(e, addr, 4); }
        }
        checkBounds(addr, 4);
        for (int i = 0; i < 4; i++) writeByte(addr + i, (byte) (data >>> (8 * i)));
    }

    @Override
    public long readLong(int addr) {
        int off = addr & PAGE_MASK;
        if (off + 8 <= PAGE_SIZE) {
            try { return page(addr).getLong(off); } catch (RuntimeException e) { throw wrap(e, addr, 8); }
        }
        checkBounds(addr, 8);
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (read(addr + i) & 0xFFL);
        return v;
    }

    @Override
    public void writeLong(int addr, long data) {
        int off = addr & PAGE_MASK;
        if (off + 8 <= PAGE_SIZE) {
            try { page(addr).putLong(off, data); return; } catch (RuntimeException e) { throw wrap(e, addr, 8); }
        }
        checkBounds(addr, 8);
        for (int i = 0; i < 8; i++) writeByte(addr + i, (byte) (data >>> (8 * i)));
    }

    @Override public void writeF32(int addr, float data) { writeI32(addr, Float.floatToRawIntBits(data)); }
    @Override public long readF32(int addr) { return readInt(addr); }
    @Override public float readFloat(int addr) { return Float.intBitsToFloat(readInt(addr)); }
    @Override public void writeF64(int addr, double data) { writeLong(addr, Double.doubleToRawLongBits(data)); }
    @Override public double readDouble(int addr) { return Double.longBitsToDouble(readLong(addr)); }
    @Override public long readF64(int addr) { return readLong(addr); }

    // ---- 원자 연산: int/long = VarHandle (atomic=false 면 일반 접근), byte/short = 감싸는 int 에 CAS ----
    // wasm 원자 연산은 자연 정렬 필수(어긋나면 trap). 페이지가 64KiB 라 페이지 안 정렬 = 전역 정렬.

    private static final int ADD = 0, AND = 1, OR = 2, XOR = 3, XCHG = 4;

    @Override public void atomicFence() { VarHandle.fullFence(); }

    /** 경계 + 정렬 검사 후 페이지. 정렬되어 있으면 원자 접근은 페이지 경계를 넘지 않는다. */
    private ByteBuffer apage(int addr, int size) {
        if (addr < 0 || (long) addr + size > sizeInBytes()) throw oob(addr, size);
        if ((addr & (size - 1)) != 0) throw new WasmRuntimeException("unaligned atomic");
        return pages[addr >>> PAGE_SHIFT];
    }

    private static int apply(int op, int old, int v) {
        switch (op) {
            case ADD: return old + v;
            case AND: return old & v;
            case OR: return old | v;
            case XOR: return old ^ v;
            default: return v;
        }
    }

    private static long apply(int op, long old, long v) {
        switch (op) {
            case ADD: return old + v;
            case AND: return old & v;
            case OR: return old | v;
            case XOR: return old ^ v;
            default: return v;
        }
    }

    private int rmw32(int a, int op, int v) {
        ByteBuffer p = apage(a, 4);
        int off = a & PAGE_MASK;
        if (!atomic) { int old = p.getInt(off); p.putInt(off, apply(op, old, v)); return old; }
        switch (op) {
            case ADD: return (int) INT.getAndAdd(p, off, v);
            case AND: return (int) INT.getAndBitwiseAnd(p, off, v);
            case OR: return (int) INT.getAndBitwiseOr(p, off, v);
            case XOR: return (int) INT.getAndBitwiseXor(p, off, v);
            default: return (int) INT.getAndSet(p, off, v);
        }
    }

    private long rmw64(int a, int op, long v) {
        ByteBuffer p = apage(a, 8);
        int off = a & PAGE_MASK;
        if (!atomic) { long old = p.getLong(off); p.putLong(off, apply(op, old, v)); return old; }
        switch (op) {
            case ADD: return (long) LONG.getAndAdd(p, off, v);
            case AND: return (long) LONG.getAndBitwiseAnd(p, off, v);
            case OR: return (long) LONG.getAndBitwiseOr(p, off, v);
            case XOR: return (long) LONG.getAndBitwiseXor(p, off, v);
            default: return (long) LONG.getAndSet(p, off, v);
        }
    }

    private int ldInt(ByteBuffer p, int off) { return atomic ? (int) INT.getVolatile(p, off) : p.getInt(off); }

    private int caxInt(ByteBuffer p, int off, int e, int r) {
        if (atomic) return (int) INT.compareAndExchange(p, off, e, r);
        int cur = p.getInt(off);
        if (cur == e) p.putInt(off, r);
        return cur;
    }

    @Override public int atomicReadInt(int a) { return ldInt(apage(a, 4), a & PAGE_MASK); }
    @Override public long atomicReadLong(int a) {
        ByteBuffer p = apage(a, 8);
        return atomic ? (long) LONG.getVolatile(p, a & PAGE_MASK) : p.getLong(a & PAGE_MASK);
    }
    @Override public void atomicWriteInt(int a, int v) {
        ByteBuffer p = apage(a, 4);
        if (atomic) INT.setVolatile(p, a & PAGE_MASK, v); else p.putInt(a & PAGE_MASK, v);
    }
    @Override public void atomicWriteLong(int a, long v) {
        ByteBuffer p = apage(a, 8);
        if (atomic) LONG.setVolatile(p, a & PAGE_MASK, v); else p.putLong(a & PAGE_MASK, v);
    }
    @Override public int atomicAddInt(int a, int d) { return rmw32(a, ADD, d); }
    @Override public long atomicAddLong(int a, long d) { return rmw64(a, ADD, d); }
    @Override public int atomicAndInt(int a, int m) { return rmw32(a, AND, m); }
    @Override public long atomicAndLong(int a, long m) { return rmw64(a, AND, m); }
    @Override public int atomicOrInt(int a, int m) { return rmw32(a, OR, m); }
    @Override public long atomicOrLong(int a, long m) { return rmw64(a, OR, m); }
    @Override public int atomicXorInt(int a, int m) { return rmw32(a, XOR, m); }
    @Override public long atomicXorLong(int a, long m) { return rmw64(a, XOR, m); }
    @Override public int atomicXchgInt(int a, int v) { return rmw32(a, XCHG, v); }
    @Override public long atomicXchgLong(int a, long v) { return rmw64(a, XCHG, v); }
    @Override public int atomicCmpxchgInt(int a, int e, int r) { return caxInt(apage(a, 4), a & PAGE_MASK, e, r); }
    @Override public long atomicCmpxchgLong(int a, long e, long r) {
        ByteBuffer p = apage(a, 8);
        int off = a & PAGE_MASK;
        if (atomic) return (long) LONG.compareAndExchange(p, off, e, r);
        long cur = p.getLong(off);
        if (cur == e) p.putLong(off, r);
        return cur;
    }

    /** 좁은(byte/short) 원자 RMW — 감싸는 정렬 int 에 CAS 루프. @return 이전 값(부호 없는 width 비트) */
    private int narrowRmw(int a, int width, int operand, int op) {
        ByteBuffer p = apage(a, width >>> 3);
        int off = a & PAGE_MASK, word = off & ~3, shift = (off & 3) * 8;
        int mask = (width == 8 ? 0xFF : 0xFFFF) << shift;
        while (true) {
            int cur = ldInt(p, word);
            int old = (cur & mask) >>> shift;
            int next = (cur & ~mask) | ((apply(op, old, operand) << shift) & mask);
            if (caxInt(p, word, cur, next) == cur) return old;
        }
    }

    private int narrowCmpxchg(int a, int width, int expected, int replacement) {
        ByteBuffer p = apage(a, width >>> 3);
        int off = a & PAGE_MASK, word = off & ~3, shift = (off & 3) * 8;
        int m = width == 8 ? 0xFF : 0xFFFF, mask = m << shift;
        expected &= m;
        while (true) {
            int cur = ldInt(p, word);
            int old = (cur & mask) >>> shift;
            if (old != expected) return old;
            int next = (cur & ~mask) | ((replacement & m) << shift);
            if (caxInt(p, word, cur, next) == cur) return old;
        }
    }

    private int narrowRead(int a, int width) {
        ByteBuffer p = apage(a, width >>> 3);
        int off = a & PAGE_MASK;
        return (ldInt(p, off & ~3) >>> ((off & 3) * 8)) & (width == 8 ? 0xFF : 0xFFFF);
    }

    @Override public byte atomicReadByte(int a) { return (byte) narrowRead(a, 8); }
    @Override public short atomicReadShort(int a) { return (short) narrowRead(a, 16); }
    @Override public void atomicWriteByte(int a, byte v) { narrowRmw(a, 8, v, XCHG); }
    @Override public void atomicWriteShort(int a, short v) { narrowRmw(a, 16, v, XCHG); }
    @Override public byte atomicAddByte(int a, byte d) { return (byte) narrowRmw(a, 8, d, ADD); }
    @Override public short atomicAddShort(int a, short d) { return (short) narrowRmw(a, 16, d, ADD); }
    @Override public byte atomicAndByte(int a, byte m) { return (byte) narrowRmw(a, 8, m, AND); }
    @Override public short atomicAndShort(int a, short m) { return (short) narrowRmw(a, 16, m, AND); }
    @Override public byte atomicOrByte(int a, byte m) { return (byte) narrowRmw(a, 8, m, OR); }
    @Override public short atomicOrShort(int a, short m) { return (short) narrowRmw(a, 16, m, OR); }
    @Override public byte atomicXorByte(int a, byte m) { return (byte) narrowRmw(a, 8, m, XOR); }
    @Override public short atomicXorShort(int a, short m) { return (short) narrowRmw(a, 16, m, XOR); }
    @Override public byte atomicXchgByte(int a, byte v) { return (byte) narrowRmw(a, 8, v, XCHG); }
    @Override public short atomicXchgShort(int a, short v) { return (short) narrowRmw(a, 16, v, XCHG); }
    @Override public byte atomicCmpxchgByte(int a, byte e, byte r) { return (byte) narrowCmpxchg(a, 8, e, r); }
    @Override public short atomicCmpxchgShort(int a, short e, short r) { return (short) narrowCmpxchg(a, 16, e, r); }

    // ---- wait / notify (memory.atomic.wait32/64, notify) ----

    private static final class WaitState {
        final ReentrantLock lock = new ReentrantLock();
        final Condition cond = lock.newCondition();
        int waiters;
        int pending; // 깨우기로 한 수 (0 <= pending <= waiters)
    }

    private final ConcurrentHashMap<Integer, WaitState> waitStates = new ConcurrentHashMap<>();

    @Override
    public Lock lock(int address) {
        if (!shared()) {
            throw new UnsupportedOperationException();
        }
        return this.waitStates.computeIfAbsent(address, (k) -> new WaitState()).lock;
    }

    @Override public int atomicWait(int addr, int expected, long timeout) { return await(addr, () -> atomicReadInt(addr) == expected, timeout); }
    @Override public int atomicWait(int addr, long expected, long timeout) { return await(addr, () -> atomicReadLong(addr) == expected, timeout); }
    @Override @SuppressWarnings("removal") public int waitOn(int addr, int expected, long timeout) { return atomicWait(addr, expected, timeout); }
    @Override @SuppressWarnings("removal") public int waitOn(int addr, long expected, long timeout) { return atomicWait(addr, expected, timeout); }
    @Override public int atomicNotify(int addr, int maxThreads) { return wake(addr, maxThreads); }
    @Override @SuppressWarnings("removal") public int notify(int addr, int maxThreads) { return wake(addr, maxThreads); }

    private int await(int addr, java.util.function.BooleanSupplier stillEqual, long timeoutNanos) {
        if (!shared()) throw new WasmEngineException("Attempt to wait on a non-shared memory, not supported.");
        long deadline = timeoutNanos < 0 ? Long.MAX_VALUE : System.nanoTime() + timeoutNanos;
        WaitState s = waitStates.computeIfAbsent(addr, k -> new WaitState());
        s.lock.lock();
        try {
            if (!stillEqual.getAsBoolean()) return 1; // not-equal
            s.waiters++;
            try {
                while (s.pending == 0) {
                    long rem = deadline - System.nanoTime();
                    if (rem <= 0) return 2; // timed-out
                    try {
                        if (deadline == Long.MAX_VALUE) s.cond.await(); else s.cond.awaitNanos(rem);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new WasmInterruptedException("Thread interrupted");
                    }
                }
                return 0; // ok
            } finally {
                if (s.pending > 0) s.pending--;
                s.waiters--;
            }
        } finally {
            s.lock.unlock();
        }
    }

    private int wake(int addr, int maxThreads) {
        if (!shared()) return 0;
        WaitState s = waitStates.get(addr);
        if (s == null) return 0;
        s.lock.lock();
        try {
            int idle = s.waiters - s.pending;
            if (idle == 0) return 0;
            int n = maxThreads < 0 ? idle : min(idle, maxThreads);
            s.pending += n;
            s.cond.signalAll();
            return n;
        } finally {
            s.lock.unlock();
        }
    }
}

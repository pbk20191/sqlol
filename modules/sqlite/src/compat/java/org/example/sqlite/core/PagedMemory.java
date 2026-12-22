package org.example.sqlite.core;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import static java.lang.Math.min;
import static run.endive.runtime.ConstantEvaluators.computeConstantValue;

import java.lang.invoke.VarHandle;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import run.endive.runtime.Instance;
import run.endive.runtime.Memory;
import run.endive.runtime.WasmRuntimeException;
import run.endive.wasm.UninstantiableException;
import run.endive.wasm.WasmEngineException;
import run.endive.wasm.types.ActiveDataSegment;
import run.endive.wasm.types.DataSegment;
import run.endive.wasm.types.MemoryLimits;
import run.endive.wasm.types.PassiveDataSegment;

/**
 * 스레드 안전한 페이지 표 linear memory (BUILD §31) — 64KiB {@link Page} 배열. 페이지 백엔드는 {@link PageAllocator} 로 고른다
 * ({@link BufferPage#direct()}, {@link BufferPage#heap()}, {@link ArrayPage#allocator()}, {@code SegmentPage.heap()}).
 *
 * <p><b>최저 JVM = 11</b> — {@code src/compat} 소스셋 ({@code --release 11}): Java 14+ 문법·JDK 12+ API 정적 참조 금지.
 *
 * <p>여기 있는 것: 경계 검사, 페이지를 걸치는 단일 값(바이트 조립, LE)·벌크·copy·fill 의 페이지 단위 분할, grow,
 * 원자 연산의 정렬 검사, 좁은(byte/short) 원자 연산 = 감싸는 정렬 int 에 CAS 루프, wait/notify(주소별 ReentrantLock+Condition),
 * 데이터 세그먼트, C 문자열 (페이지가 못 끝내면 SWAR strlen + 벌크). 페이지 안의 접근은 전부 {@link Page} 가 한다.
 *
 * <p>공유 메모리인데 allocator 가 원자 연산을 못 하면 생성 시 거부한다.
 */
@NullMarked
public final class PagedMemory implements Memory {
    private static final int PAGE_SHIFT = 16;
    private static final int PAGE_MASK = PAGE_SIZE - 1;

    private final MemoryLimits limits;
    private final PageAllocator alloc;
    /** [0, nPages) 는 항상 채워져 있고, 그 위는 null (grow 전) — 핫 경로는 null 을 NPE → out of bounds 로 바꾼다. */
    private final @Nullable Page[] pages;
    private volatile int nPages;
    private final ReentrantLock growLock = new ReentrantLock();
    private DataSegment @Nullable [] dataSegments;

    public PagedMemory(MemoryLimits limits, PageAllocator alloc) {
        if (limits.shared() && !alloc.atomic())
            throw new UnsupportedOperationException("shared memory needs atomic pages; " + alloc + " has no atomic access on Java "
                    + Runtime.version().feature() + " (22+ heap byte[]/ByteBuffer): use BufferPage.direct() or SegmentPage.heap()");
        this.limits = limits;
        this.alloc = alloc;
        this.pages = new Page[min(limits.maximumPages(), RUNTIME_MAX_PAGES)];
        for (int i = 0; i < limits.initialPages(); i++) {
            Page p = alloc.allocate();
            if (limits.shared() && !p.atomic())
                throw new UnsupportedOperationException("shared memory needs atomic pages; " + alloc + " returned a non-atomic page");
            pages[i] = p;
        }
        this.nPages = limits.initialPages();
    }

    public PageAllocator allocator() { return alloc; }

    /** 테스트 전용 — 페이지 하나를 다른 종류로 바꾼다 (혼합 페이지 검증). 공유 메모리면 원자 페이지만. */
    void replacePage(int index, Page p) {
        if (shared() && !p.atomic()) throw new IllegalArgumentException("shared memory needs atomic pages");
        if (index < 0 || index >= nPages) throw new IndexOutOfBoundsException("page " + index);
        pages[index] = p;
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
            Page[] fresh = new Page[size];
            for (int i = 0; i < size; i++) {
                try {
                    fresh[i] = alloc.allocate();
                } catch (OutOfMemoryError | RuntimeException e) {
                    return -1;   // 예: "Direct buffer memory" — memory.grow 실패로 (아직 아무것도 공개하지 않았다)
                }
                // 공유 메모리에 원자 불가 페이지가 조용히 섞이지 않게 (allocator 의 atomic() 만 믿지 않는다).
                // 예외 대신 -1 — memory.grow 실패는 wasm 의 정상 결과라 Java 예외가 wasm 프레임을 넘지 않는다.
                if (shared() && !fresh[i].atomic()) return -1;
            }
            System.arraycopy(fresh, 0, pages, prev, size);
            nPages = n; // volatile 발행 — 페이지를 다 넣은 뒤
            return prev;
        } finally {
            growLock.unlock();
        }
    }

    // ---- 초기화 ----

    @Override
    public void initialize(Instance instance, DataSegment @Nullable [] dataSegments) { initialize(instance, dataSegments, 0); }

    @Override
    public void initialize(Instance instance, DataSegment @Nullable [] dataSegments, int memoryIndex) {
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
    private Page page(int addr) { return pages[addr >>> PAGE_SHIFT]; }

    /** {@code [addr, addr+len)} 이 통째로 들어 있는 페이지. 페이지를 걸치거나 할당 범위 밖이면 null. */
    @Nullable Page pageOfRange(int addr, int len) {
        int i = addr >>> PAGE_SHIFT;
        return len > PAGE_SIZE - (addr & PAGE_MASK) || i >= pages.length ? null : pages[i];
    }

    // ---- 벌크 ----

    @Override
    public void write(int addr, byte[] data, int offset, int size) {
        if (offset < 0 || size < 0 || offset + size > data.length) throw oob(offset, size);
        checkBounds(addr, size);
        while (size > 0) {
            int po = addr & PAGE_MASK, chunk = min(size, PAGE_SIZE - po);
            pages[addr >>> PAGE_SHIFT].write(po, data, offset, chunk);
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
            pages[addr >>> PAGE_SHIFT].read(po, out, d, chunk);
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
        while (rem > 0) {
            int po = addr & PAGE_MASK, chunk = min(rem, PAGE_SIZE - po);
            pages[addr >>> PAGE_SHIFT].fill(po, chunk, value);
            addr += chunk; rem -= chunk;
        }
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
                pages[src >>> PAGE_SHIFT].copyTo(src & PAGE_MASK, pages[dest >>> PAGE_SHIFT], dest & PAGE_MASK, chunk);
            }
        } else {
            while (size > 0) {
                int chunk = min(size, PAGE_SIZE - Math.max(dest & PAGE_MASK, src & PAGE_MASK));
                pages[src >>> PAGE_SHIFT].copyTo(src & PAGE_MASK, pages[dest >>> PAGE_SHIFT], dest & PAGE_MASK, chunk);
                dest += chunk; src += chunk; size -= chunk;
            }
        }
    }

    // ---- 단일 값 (페이지 경계를 넘으면 바이트 조립) ----

    @Override
    public byte read(int addr) {
        try { return page(addr).get8(addr & PAGE_MASK); } catch (RuntimeException e) { throw wrap(e, addr, 1); }
    }

    @Override
    public void writeByte(int addr, byte data) {
        try { page(addr).set8(addr & PAGE_MASK, data); } catch (RuntimeException e) { throw wrap(e, addr, 1); }
    }

    @Override
    public short readShort(int addr) {
        int off = addr & PAGE_MASK;
        if (off + 2 <= PAGE_SIZE) {
            try { return page(addr).get16(off); } catch (RuntimeException e) { throw wrap(e, addr, 2); }
        }
        checkBounds(addr, 2);
        return (short) ((read(addr) & 0xFF) | (read(addr + 1) << 8));
    }

    @Override
    public void writeShort(int addr, short data) {
        int off = addr & PAGE_MASK;
        if (off + 2 <= PAGE_SIZE) {
            try { page(addr).set16(off, data); return; } catch (RuntimeException e) { throw wrap(e, addr, 2); }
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
            try { return page(addr).get32(off); } catch (RuntimeException e) { throw wrap(e, addr, 4); }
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
            try { page(addr).set32(off, data); return; } catch (RuntimeException e) { throw wrap(e, addr, 4); }
        }
        checkBounds(addr, 4);
        for (int i = 0; i < 4; i++) writeByte(addr + i, (byte) (data >>> (8 * i)));
    }

    @Override
    public long readLong(int addr) {
        int off = addr & PAGE_MASK;
        if (off + 8 <= PAGE_SIZE) {
            try { return page(addr).get64(off); } catch (RuntimeException e) { throw wrap(e, addr, 8); }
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
            try { page(addr).set64(off, data); return; } catch (RuntimeException e) { throw wrap(e, addr, 8); }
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

    // ---- C 문자열 (0 바이트 하나가 종단자 — endive 의미) ----

    /** {@code addr} 의 NUL 종단 문자열 바이트 길이. 페이지마다 {@link Page#indexOfZero}. 메모리 끝까지 없으면 out of bounds. */
    private int strlen(int addr) {
        int end = sizeInBytes();
        if (addr < 0 || addr >= end) throw oob(addr, 1);
        int a = addr;
        while (true) {
            int z = pages[a >>> PAGE_SHIFT].indexOfZero(a & PAGE_MASK);
            if (z >= 0) return (a & ~PAGE_MASK) + z - addr;
            a = (a & ~PAGE_MASK) + PAGE_SIZE;
            if (a >= end) throw oob(addr, a - addr);
        }
    }

    @Override public String readCString(int addr) { return readCString(addr, StandardCharsets.UTF_8); }

    @Override
    public String readCString(int addr, Charset charset) {
        if (addr >= 0 && addr < sizeInBytes()) {
            String s = pages[addr >>> PAGE_SHIFT].readCString(addr & PAGE_MASK, charset);
            if (s != null) return s;
        }
        int n = strlen(addr);
        return n == 0 ? "" : new String(readBytes(addr, n), charset);
    }

    @Override public void writeCString(int addr, String str) { writeCString(addr, str, StandardCharsets.UTF_8); }

    @Override
    public void writeCString(int addr, String str, Charset charset) {
        if (addr >= 0 && addr < sizeInBytes() && pages[addr >>> PAGE_SHIFT].writeCString(addr & PAGE_MASK, str, charset)) return;
        byte[] b = str.getBytes(charset);
        checkBounds(addr, b.length + 1);
        write(addr, b, 0, b.length);
        writeByte(addr + b.length, (byte) 0);
    }

    // ---- 원자 연산 — wasm 원자 연산은 자연 정렬 필수(어긋나면 trap). 페이지가 64KiB 라 페이지 안 정렬 = 전역 정렬. ----

    private static final int ADD = 0, AND = 1, OR = 2, XOR = 3, XCHG = 4;

    @Override public void atomicFence() { VarHandle.fullFence(); }

    /** 경계 + 정렬 검사 후 페이지. 정렬되어 있으면 원자 접근은 페이지 경계를 넘지 않는다. */
    private Page apage(int addr, int size) {
        if (addr < 0 || (long) addr + size > sizeInBytes()) throw oob(addr, size);
        if ((addr & (size - 1)) != 0) throw new WasmRuntimeException("unaligned atomic");
        return pages[addr >>> PAGE_SHIFT];
    }

    private static int po(int a) { return a & PAGE_MASK; }

    @Override public int atomicReadInt(int a) { return apage(a, 4).getVolatile32(po(a)); }
    @Override public long atomicReadLong(int a) { return apage(a, 8).getVolatile64(po(a)); }
    @Override public void atomicWriteInt(int a, int v) { apage(a, 4).setVolatile32(po(a), v); }
    @Override public void atomicWriteLong(int a, long v) { apage(a, 8).setVolatile64(po(a), v); }
    @Override public int atomicAddInt(int a, int d) { return apage(a, 4).getAndAdd32(po(a), d); }
    @Override public long atomicAddLong(int a, long d) { return apage(a, 8).getAndAdd64(po(a), d); }
    @Override public int atomicAndInt(int a, int m) { return apage(a, 4).getAndAnd32(po(a), m); }
    @Override public long atomicAndLong(int a, long m) { return apage(a, 8).getAndAnd64(po(a), m); }
    @Override public int atomicOrInt(int a, int m) { return apage(a, 4).getAndOr32(po(a), m); }
    @Override public long atomicOrLong(int a, long m) { return apage(a, 8).getAndOr64(po(a), m); }
    @Override public int atomicXorInt(int a, int m) { return apage(a, 4).getAndXor32(po(a), m); }
    @Override public long atomicXorLong(int a, long m) { return apage(a, 8).getAndXor64(po(a), m); }
    @Override public int atomicXchgInt(int a, int v) { return apage(a, 4).getAndSet32(po(a), v); }
    @Override public long atomicXchgLong(int a, long v) { return apage(a, 8).getAndSet64(po(a), v); }
    @Override public int atomicCmpxchgInt(int a, int e, int r) { return apage(a, 4).compareAndExchange32(po(a), e, r); }
    @Override public long atomicCmpxchgLong(int a, long e, long r) { return apage(a, 8).compareAndExchange64(po(a), e, r); }

    private static int apply(int op, int old, int v) {
        switch (op) {
            case ADD: return old + v;
            case AND: return old & v;
            case OR: return old | v;
            case XOR: return old ^ v;
            default: return v;
        }
    }

    /** 좁은(byte/short) 원자 RMW — 감싸는 정렬 int 에 CAS 루프. @return 이전 값(부호 없는 width 비트) */
    private int narrowRmw(int a, int width, int operand, int op) {
        Page p = apage(a, width >>> 3);
        int off = a & PAGE_MASK, word = off & ~3, shift = (off & 3) * 8;
        int mask = (width == 8 ? 0xFF : 0xFFFF) << shift;
        while (true) {
            int cur = p.getVolatile32(word);
            int old = (cur & mask) >>> shift;
            int next = (cur & ~mask) | ((apply(op, old, operand) << shift) & mask);
            if (p.compareAndExchange32(word, cur, next) == cur) return old;
        }
    }

    private int narrowCmpxchg(int a, int width, int expected, int replacement) {
        Page p = apage(a, width >>> 3);
        int off = a & PAGE_MASK, word = off & ~3, shift = (off & 3) * 8;
        int m = width == 8 ? 0xFF : 0xFFFF, mask = m << shift;
        expected &= m;
        while (true) {
            int cur = p.getVolatile32(word);
            int old = (cur & mask) >>> shift;
            if (old != expected) return old;
            int next = (cur & ~mask) | ((replacement & m) << shift);
            if (p.compareAndExchange32(word, cur, next) == cur) return old;
        }
    }

    private int narrowRead(int a, int width) {
        Page p = apage(a, width >>> 3);
        int off = a & PAGE_MASK;
        return (p.getVolatile32(off & ~3) >>> ((off & 3) * 8)) & (width == 8 ? 0xFF : 0xFFFF);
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
        int pending;     // 깨우기로 한 수 (0 <= pending <= waiters)
        long generation; // 깨우는 notify 마다 +1 — 그 뒤에 온 대기자는 이 깨움을 못 가져간다 (endive ByteArrayMemory 와 같음, §48)
        boolean dead;    // 맵에서 뺐다 — 잡은 쪽은 맵에서 다시 얻는다
    }

    private final ConcurrentHashMap<Integer, WaitState> waitStates = new ConcurrentHashMap<>();
    /** [lock] 용 — 대기 상태와 달리 지우지 않는다 (지우면 쥔 쪽과 새로 얻은 쪽의 락이 달라져 배타가 깨진다). */
    private final ConcurrentHashMap<Integer, ReentrantLock> addrLocks = new ConcurrentHashMap<>();

    @Override
    @SuppressWarnings("removal")   // endive Memory 의 추상 메서드 (폐기 예정이지만 구현은 필수)
    public Lock lock(int address) {
        if (!shared()) throw new UnsupportedOperationException();
        return addrLocks.computeIfAbsent(address, k -> new ReentrantLock());
    }

    @Override public int atomicWait(int addr, int expected, long timeout) { return await(addr, () -> atomicReadInt(addr) == expected, timeout); }
    @Override public int atomicWait(int addr, long expected, long timeout) { return await(addr, () -> atomicReadLong(addr) == expected, timeout); }
    @Override @SuppressWarnings("removal") public int waitOn(int addr, int expected, long timeout) { return atomicWait(addr, expected, timeout); }
    @Override @SuppressWarnings("removal") public int waitOn(int addr, long expected, long timeout) { return atomicWait(addr, expected, timeout); }
    @Override public int atomicNotify(int addr, int maxThreads) { return wake(addr, maxThreads); }
    @Override @SuppressWarnings("removal") public int notify(int addr, int maxThreads) { return wake(addr, maxThreads); }

    private int await(int addr, BooleanSupplier stillEqual, long timeoutNanos) {
        if (!shared()) throw new WasmEngineException("Attempt to wait on a non-shared memory, not supported.");
        long now = System.nanoTime();
        long deadline = timeoutNanos < 0 || now + timeoutNanos < now ? Long.MAX_VALUE : now + timeoutNanos; // 포화 덧셈
        // §49: 인터럽트로 대기를 끊지 않는다 — 게스트의 뮤텍스·join 대기 도중 예외로 빠지면 잠긴 상태가 남는다.
        // 끝까지 기다리고 플래그만 되살린다 (문장 중단은 progress handler 가 SQLITE_INTERRUPT 로).
        boolean interrupted = false;
        try {
        while (true) {
            WaitState s = waitStates.computeIfAbsent(addr, k -> new WaitState());
            s.lock.lock();
            try {
                if (s.dead) continue; // 방금 맵에서 빠진 상태 — 새로 얻는다
                if (!stillEqual.getAsBoolean()) return 1; // not-equal
                s.waiters++;
                final long arrival = s.generation;
                try {
                    while (s.pending == 0 || s.generation == arrival) {
                        long rem = deadline - System.nanoTime();
                        if (rem <= 0) return 2; // timed-out
                        try {
                            if (deadline == Long.MAX_VALUE) s.cond.await(); else s.cond.awaitNanos(rem);
                        } catch (InterruptedException ie) {
                            interrupted = true;   // 플래그는 지워졌다 — 다시 기다린다
                        }
                    }
                    return 0; // ok
                } finally {
                    // 기다리는 동안 생긴 깨움만 가져간다 — 늦게 온 대기자가 남의 깨움을 가로채지 않게 (§48)
                    if (s.pending > 0 && s.generation != arrival) s.pending--;
                    s.waiters--;
                    // 아무도 없으면 맵에서 뺀다 — malloc 한 뮤텍스 주소가 바뀌며 상태가 끝없이 쌓이지 않게
                    if (s.waiters == 0 && s.pending == 0) { s.dead = true; waitStates.remove(addr, s); }
                }
            } finally {
                s.lock.unlock();
            }
        }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private int wake(int addr, int maxThreads) {
        if (!shared()) return 0;
        while (true) {
            WaitState s = waitStates.get(addr);
            if (s == null) return 0;
            s.lock.lock();
            try {
                if (s.dead) continue;
                int idle = s.waiters - s.pending;
                if (idle == 0) return 0;
                int n = maxThreads < 0 ? idle : min(idle, maxThreads);
                s.pending += n;
                s.generation++;
                s.cond.signalAll();
                return n;
            } finally {
                s.lock.unlock();
            }
        }
    }
}

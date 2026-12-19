package org.example.sqlite.core;

import static java.lang.Math.min;
import static run.endive.runtime.ConstantEvaluators.computeConstantValue;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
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
 * 힙 byte[] linear memory, 원자 연산은 주소 구간별 j.u.c 락 (BUILD §26).
 *
 * <p>JDK 22+ 에선 byte[] 뷰 VarHandle 이 int/long 원자 접근을 지원하지 않고(endive ByteArrayMemory 가 주소별 모니터로 가는 이유),
 * 힙 ByteBuffer 도 원자 접근이 막혀 있다. 그래서 원자 연산만 64개 {@link ReentrantLock} 줄무늬(8바이트 블록 단위)로 감싼다.
 * 같은 8바이트 안의 byte/short/int/long 원자 연산은 같은 락이라 서로 원자적이다. 일반 읽기·쓰기는 락 없이 byte[] 뷰 VarHandle.
 *
 * <p>커넥션별 메모리 모드(§21)처럼 한 메모리를 사실상 한 스레드가 쓰면 락은 경합 없는 CAS 한 번이다.
 * 페이지가 JVM 힙에 있으니 런타임을 닫으면 GC 가 바로 가져간다 (direct 메모리처럼 Cleaner 를 기다리지 않는다).
 */
public final class HeapMemory implements Memory {
    private static final int PAGE_SHIFT = 16;
    private static final int PAGE_MASK = PAGE_SIZE - 1;
    private static final VarHandle SHORT = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final int STRIPES = 64; // 2의 거듭제곱

    private final MemoryLimits limits;
    private final byte[][] pages;
    private volatile int nPages;
    private final ReentrantLock growLock = new ReentrantLock();
    private final ReentrantLock[] stripes = new ReentrantLock[STRIPES];
    private DataSegment[] dataSegments;

    public HeapMemory(MemoryLimits limits) {
        this.limits = limits;
        this.pages = new byte[min(limits.maximumPages(), RUNTIME_MAX_PAGES)][];
        for (int i = 0; i < limits.initialPages(); i++) pages[i] = new byte[PAGE_SIZE];
        this.nPages = limits.initialPages();
        for (int i = 0; i < STRIPES; i++) stripes[i] = new ReentrantLock();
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
            try {
                for (int i = prev; i < n; i++) pages[i] = new byte[PAGE_SIZE];
            } catch (OutOfMemoryError oom) {
                // wasm 규칙: 못 키우면 -1 → malloc 이 NULL → SQLITE_NOMEM. Error 를 던지면 dlmalloc 이 libc 락을 쥔 채
                // guest 를 빠져나가 다른 커넥션의 다음 malloc 이 영원히 막힌다 (리뷰 2026-12-19).
                for (int i = prev; i < n; i++) pages[i] = null;
                return -1;
            }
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
        for (var s : dataSegments) {
            if (s instanceof ActiveDataSegment seg) {
                if (seg.index() != memoryIndex) continue;
                var data = seg.data();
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

    /**
     * 경계 검사 없이 페이지 — 할당 안 된 페이지 칸은 null 이라(페이지는 한번 만들면 바뀌지 않음) 호출측 접근이
     * NPE/AIOOBE 로 떨어지고 [wrap] 이 wasm 의 out of bounds 로 바꾼다 (핫패스에서 volatile nPages 읽기 제거).
     */
    private byte[] page(int addr) { return pages[addr >>> PAGE_SHIFT]; }

    private RuntimeException wrap(RuntimeException e, int addr, int size) {
        return (e instanceof IndexOutOfBoundsException || e instanceof NullPointerException) ? oob(addr, size) : e;
    }

    // ---- 벌크 ----

    @Override
    public void write(int addr, byte[] data, int offset, int size) {
        if (offset < 0 || size < 0 || offset + size > data.length) throw oob(offset, size);
        checkBounds(addr, size);
        while (size > 0) {
            int po = addr & PAGE_MASK, chunk = min(size, PAGE_SIZE - po);
            System.arraycopy(data, offset, pages[addr >>> PAGE_SHIFT], po, chunk);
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
            System.arraycopy(pages[addr >>> PAGE_SHIFT], po, out, d, chunk);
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
            java.util.Arrays.fill(pages[addr >>> PAGE_SHIFT], po, po + chunk, value);
            addr += chunk; rem -= chunk;
        }
    }

    @Override
    public void copy(int dest, int src, int size) {
        checkBounds(dest, size);
        checkBounds(src, size);
        if (dest > src && dest < src + size) {
            dest += size; src += size;
            while (size > 0) {
                int da = (dest & PAGE_MASK) == 0 ? PAGE_SIZE : dest & PAGE_MASK;
                int sa = (src & PAGE_MASK) == 0 ? PAGE_SIZE : src & PAGE_MASK;
                int chunk = min(size, min(da, sa));
                dest -= chunk; src -= chunk; size -= chunk;
                System.arraycopy(pages[src >>> PAGE_SHIFT], src & PAGE_MASK, pages[dest >>> PAGE_SHIFT], dest & PAGE_MASK, chunk);
            }
        } else {
            while (size > 0) {
                int chunk = min(size, PAGE_SIZE - Math.max(dest & PAGE_MASK, src & PAGE_MASK));
                System.arraycopy(pages[src >>> PAGE_SHIFT], src & PAGE_MASK, pages[dest >>> PAGE_SHIFT], dest & PAGE_MASK, chunk);
                dest += chunk; src += chunk; size -= chunk;
            }
        }
    }

    // ---- 단일 값 (페이지 경계를 넘으면 바이트 조립) ----

    @Override
    public byte read(int addr) {
        try { return page(addr)[addr & PAGE_MASK]; } catch (RuntimeException e) { throw wrap(e, addr, 1); }
    }

    @Override
    public void writeByte(int addr, byte data) {
        try { page(addr)[addr & PAGE_MASK] = data; } catch (RuntimeException e) { throw wrap(e, addr, 1); }
    }

    @Override
    public short readShort(int addr) {
        int off = addr & PAGE_MASK;
        if (off + 2 <= PAGE_SIZE) try { return (short) SHORT.get(page(addr), off); } catch (RuntimeException e) { throw wrap(e, addr, 2); }
        return (short) ((read(addr) & 0xFF) | (read(addr + 1) << 8));
    }

    @Override
    public void writeShort(int addr, short data) {
        int off = addr & PAGE_MASK;
        if (off + 2 <= PAGE_SIZE) { try { SHORT.set(page(addr), off, data); return; } catch (RuntimeException e) { throw wrap(e, addr, 2); } }
        checkBounds(addr, 2);
        writeByte(addr, (byte) data);
        writeByte(addr + 1, (byte) (data >>> 8));
    }

    @Override public long readU16(int addr) { return readShort(addr) & 0xFFFFL; }

    @Override
    public int readInt(int addr) {
        int off = addr & PAGE_MASK;
        if (off + 4 <= PAGE_SIZE) try { return (int) INT.get(page(addr), off); } catch (RuntimeException e) { throw wrap(e, addr, 4); }
        checkBounds(addr, 4);
        int v = 0;
        for (int i = 3; i >= 0; i--) v = (v << 8) | (read(addr + i) & 0xFF);
        return v;
    }

    @Override
    public void writeI32(int addr, int data) {
        int off = addr & PAGE_MASK;
        if (off + 4 <= PAGE_SIZE) { try { INT.set(page(addr), off, data); return; } catch (RuntimeException e) { throw wrap(e, addr, 4); } }
        checkBounds(addr, 4);
        for (int i = 0; i < 4; i++) writeByte(addr + i, (byte) (data >>> (8 * i)));
    }

    @Override
    public long readLong(int addr) {
        int off = addr & PAGE_MASK;
        if (off + 8 <= PAGE_SIZE) try { return (long) LONG.get(page(addr), off); } catch (RuntimeException e) { throw wrap(e, addr, 8); }
        checkBounds(addr, 8);
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (read(addr + i) & 0xFFL);
        return v;
    }

    @Override
    public void writeLong(int addr, long data) {
        int off = addr & PAGE_MASK;
        if (off + 8 <= PAGE_SIZE) { try { LONG.set(page(addr), off, data); return; } catch (RuntimeException e) { throw wrap(e, addr, 8); } }
        checkBounds(addr, 8);
        for (int i = 0; i < 8; i++) writeByte(addr + i, (byte) (data >>> (8 * i)));
    }

    @Override public void writeF32(int addr, float data) { writeI32(addr, Float.floatToRawIntBits(data)); }
    @Override public long readF32(int addr) { return readInt(addr); }
    @Override public float readFloat(int addr) { return Float.intBitsToFloat(readInt(addr)); }
    @Override public void writeF64(int addr, double data) { writeLong(addr, Double.doubleToRawLongBits(data)); }
    @Override public double readDouble(int addr) { return Double.longBitsToDouble(readLong(addr)); }
    @Override public long readF64(int addr) { return readLong(addr); }

    // ---- 원자 연산: 8바이트 블록 단위 줄무늬 락. 읽기는 락 + 일반 읽기, 쓰기·RMW 는 락 안에서 읽고 쓴다. ----
    // wasm 원자 연산은 자연 정렬 필수 → 접근 전체가 한 8바이트 블록 안이라 락 하나로 충분.

    @Override public void atomicFence() { VarHandle.fullFence(); }

    private ReentrantLock stripe(int a) { return stripes[(a >>> 3) & (STRIPES - 1)]; }

    private void checkAligned(int a, int size) {
        if ((a & (size - 1)) != 0) throw new WasmRuntimeException("unaligned atomic");
        checkBounds(a, size);
    }

    /** 정수 원자 연산 공통 (width 바이트 1/2/4/8). op: 0 add 1 and 2 or 3 xor 4 xchg 5 load 6 store. @return 이전 값 (부호 없는 width) */
    private long rmw(int a, int width, long operand, int op) {
        checkAligned(a, width);
        ReentrantLock l = stripe(a);
        l.lock();
        try {
            long old = load(a, width);
            if (op == 5) return old;
            long nv = switch (op) {
                case 0 -> old + operand;
                case 1 -> old & operand;
                case 2 -> old | operand;
                case 3 -> old ^ operand;
                default -> operand;
            };
            store(a, width, nv);
            return old;
        } finally {
            l.unlock();
        }
    }

    private long cmpxchg(int a, int width, long expected, long replacement) {
        checkAligned(a, width);
        long mask = width == 8 ? -1L : (1L << (width * 8)) - 1;
        ReentrantLock l = stripe(a);
        l.lock();
        try {
            long old = load(a, width);
            if (old == (expected & mask)) store(a, width, replacement);
            return old;
        } finally {
            l.unlock();
        }
    }

    private long load(int a, int width) {
        byte[] p = pages[a >>> PAGE_SHIFT];
        int off = a & PAGE_MASK;
        return switch (width) {
            case 1 -> p[off] & 0xFFL;
            case 2 -> (short) SHORT.get(p, off) & 0xFFFFL;
            case 4 -> (int) INT.get(p, off) & 0xFFFFFFFFL;
            default -> (long) LONG.get(p, off);
        };
    }

    private void store(int a, int width, long v) {
        byte[] p = pages[a >>> PAGE_SHIFT];
        int off = a & PAGE_MASK;
        switch (width) {
            case 1 -> p[off] = (byte) v;
            case 2 -> SHORT.set(p, off, (short) v);
            case 4 -> INT.set(p, off, (int) v);
            default -> LONG.set(p, off, v);
        }
    }

    @Override public byte atomicReadByte(int a) { return (byte) rmw(a, 1, 0, 5); }
    @Override public short atomicReadShort(int a) { return (short) rmw(a, 2, 0, 5); }
    @Override public int atomicReadInt(int a) { return (int) rmw(a, 4, 0, 5); }
    @Override public long atomicReadLong(int a) { return rmw(a, 8, 0, 5); }
    @Override public void atomicWriteByte(int a, byte v) { rmw(a, 1, v, 6); }
    @Override public void atomicWriteShort(int a, short v) { rmw(a, 2, v, 6); }
    @Override public void atomicWriteInt(int a, int v) { rmw(a, 4, v, 6); }
    @Override public void atomicWriteLong(int a, long v) { rmw(a, 8, v, 6); }
    @Override public byte atomicAddByte(int a, byte d) { return (byte) rmw(a, 1, d, 0); }
    @Override public short atomicAddShort(int a, short d) { return (short) rmw(a, 2, d, 0); }
    @Override public int atomicAddInt(int a, int d) { return (int) rmw(a, 4, d, 0); }
    @Override public long atomicAddLong(int a, long d) { return rmw(a, 8, d, 0); }
    @Override public byte atomicAndByte(int a, byte m) { return (byte) rmw(a, 1, m, 1); }
    @Override public short atomicAndShort(int a, short m) { return (short) rmw(a, 2, m, 1); }
    @Override public int atomicAndInt(int a, int m) { return (int) rmw(a, 4, m, 1); }
    @Override public long atomicAndLong(int a, long m) { return rmw(a, 8, m, 1); }
    @Override public byte atomicOrByte(int a, byte m) { return (byte) rmw(a, 1, m, 2); }
    @Override public short atomicOrShort(int a, short m) { return (short) rmw(a, 2, m, 2); }
    @Override public int atomicOrInt(int a, int m) { return (int) rmw(a, 4, m, 2); }
    @Override public long atomicOrLong(int a, long m) { return rmw(a, 8, m, 2); }
    @Override public byte atomicXorByte(int a, byte m) { return (byte) rmw(a, 1, m, 3); }
    @Override public short atomicXorShort(int a, short m) { return (short) rmw(a, 2, m, 3); }
    @Override public int atomicXorInt(int a, int m) { return (int) rmw(a, 4, m, 3); }
    @Override public long atomicXorLong(int a, long m) { return rmw(a, 8, m, 3); }
    @Override public byte atomicXchgByte(int a, byte v) { return (byte) rmw(a, 1, v, 4); }
    @Override public short atomicXchgShort(int a, short v) { return (short) rmw(a, 2, v, 4); }
    @Override public int atomicXchgInt(int a, int v) { return (int) rmw(a, 4, v, 4); }
    @Override public long atomicXchgLong(int a, long v) { return rmw(a, 8, v, 4); }
    @Override public byte atomicCmpxchgByte(int a, byte e, byte r) { return (byte) cmpxchg(a, 1, e, r); }
    @Override public short atomicCmpxchgShort(int a, short e, short r) { return (short) cmpxchg(a, 2, e, r); }
    @Override public int atomicCmpxchgInt(int a, int e, int r) { return (int) cmpxchg(a, 4, e, r); }
    @Override public long atomicCmpxchgLong(int a, long e, long r) { return cmpxchg(a, 8, e, r); }

    // ---- wait / notify (memory.atomic.wait32/64, notify) ----

    private static final class WaitState {
        final ReentrantLock lock = new ReentrantLock();
        final Condition cond = lock.newCondition();
        int waiters;
        int pending;     // 깨우기로 한 수 (0 <= pending <= waiters)
        long generation; // 깨우는 notify 마다 +1 — 그 뒤에 온 대기자는 이 깨움을 못 가져간다 (endive 1.1.0 ByteArrayMemory 와 같음)
        boolean dead;    // 맵에서 뺐다 — 잡은 쪽은 맵에서 다시 얻는다
    }

    private final ConcurrentHashMap<Integer, WaitState> waitStates = new ConcurrentHashMap<>();

    @Override
    public Object lock(int address) { throw new UnsupportedOperationException(); }

    @Override public int atomicWait(int addr, int expected, long timeout) { return await(addr, () -> atomicReadInt(addr) == expected, timeout); }
    @Override public int atomicWait(int addr, long expected, long timeout) { return await(addr, () -> atomicReadLong(addr) == expected, timeout); }
    @Override @SuppressWarnings("removal") public int waitOn(int addr, int expected, long timeout) { return atomicWait(addr, expected, timeout); }
    @Override @SuppressWarnings("removal") public int waitOn(int addr, long expected, long timeout) { return atomicWait(addr, expected, timeout); }
    @Override public int atomicNotify(int addr, int maxThreads) { return wake(addr, maxThreads); }
    @Override @SuppressWarnings("removal") public int notify(int addr, int maxThreads) { return wake(addr, maxThreads); }

    private int await(int addr, java.util.function.BooleanSupplier stillEqual, long timeoutNanos) {
        if (!shared()) throw new WasmEngineException("Attempt to wait on a non-shared memory, not supported.");
        long now = System.nanoTime();
        long deadline = timeoutNanos < 0 || now + timeoutNanos < now ? Long.MAX_VALUE : now + timeoutNanos; // 포화 덧셈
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
                            Thread.currentThread().interrupt();
                            throw new WasmInterruptedException("Thread interrupted");
                        }
                    }
                    return 0; // ok
                } finally {
                    // 기다리는 동안 생긴 깨움만 가져간다 — 늦게 온 대기자가 남의 깨움을 가로채지 않게 (리뷰 2026-12-19)
                    if (s.pending > 0 && s.generation != arrival) s.pending--;
                    s.waiters--;
                    // 아무도 없으면 맵에서 뺀다 — malloc 한 뮤텍스 주소가 바뀌며 상태가 끝없이 쌓이지 않게
                    if (s.waiters == 0 && s.pending == 0) { s.dead = true; waitStates.remove(addr, s); }
                }
            } finally {
                s.lock.unlock();
            }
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

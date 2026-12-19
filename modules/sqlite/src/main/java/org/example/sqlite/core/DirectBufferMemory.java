package org.example.sqlite.core;

import static java.lang.Math.min;
import static run.endive.runtime.ConstantEvaluators.computeConstantValue;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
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
 * 스레드 안전한 ByteBuffer 기반 linear memory (BUILD §25).
 *
 * <p>endive 의 {@code ByteBufferMemory} 는 벌크 read/write 를 {@code position(off); put/get(...)} 상대 연산으로 한다.
 * position 은 버퍼(페이지) 하나에 하나뿐이라 두 스레드가 같은 페이지에 벌크 접근하면 서로의 위치로 쓴다 (공유 메모리에서 오염).
 * 또 원자 연산을 구현하지 않아 {@code Memory} 기본값({@code synchronized (lock(addr))}, 주소마다 객체 생성)으로 간다.
 *
 * <p>여기서는:
 * <ul>
 *   <li>모든 접근이 절대 인덱스 — {@code get/put(int index, byte[] , int, int)} (JDK 16+), {@code getInt(off)} 등. position/limit 을 건드리지 않는다.</li>
 *   <li>페이지 = 64KiB direct ByteBuffer (힙 ByteBuffer 는 VarHandle 원자 접근이 안 된다: "Atomic access not supported for heap buffer").</li>
 *   <li>원자 연산 = {@link MethodHandles#byteBufferViewVarHandle} (int/long). byte/short 는 감싸는 정렬 int 에 CAS 루프. 모니터 없음.</li>
 *   <li>grow 는 페이지를 덧붙이기만 한다 (기존 페이지 복사 없음). wait/notify 는 주소별 ReentrantLock+Condition.</li>
 * </ul>
 */
public final class DirectBufferMemory implements Memory {
    private static final int PAGE_SHIFT = 16;
    private static final int PAGE_MASK = PAGE_SIZE - 1;
    private static final VarHandle INT = MethodHandles.byteBufferViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG = MethodHandles.byteBufferViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final byte[] ZEROS = new byte[PAGE_SIZE];

    private final MemoryLimits limits;
    private final ByteBuffer[] pages;
    private volatile int nPages;
    private final ReentrantLock growLock = new ReentrantLock();
    private DataSegment[] dataSegments;

    public DirectBufferMemory(MemoryLimits limits) {
        this.limits = limits;
        this.pages = new ByteBuffer[min(limits.maximumPages(), RUNTIME_MAX_PAGES)];
        for (int i = 0; i < limits.initialPages(); i++) pages[i] = newPage();
        this.nPages = limits.initialPages();
    }

    private static ByteBuffer newPage() {
        return ByteBuffer.allocateDirect(PAGE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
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
                for (int i = prev; i < n; i++) pages[i] = newPage();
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

    private RuntimeException wrap(RuntimeException e, int addr, int size) {
        return (e instanceof IndexOutOfBoundsException || e instanceof NullPointerException) ? oob(addr, size) : e;
    }

    /** 경계 검사 없이 — 할당 안 된 칸은 null 이라 NPE/IOOBE 를 [wrap] 이 out of bounds 로 바꾼다 (핫패스 volatile 읽기 제거). */
    private ByteBuffer page(int addr) { return pages[addr >>> PAGE_SHIFT]; }

    // ---- 벌크 (절대 인덱스) ----

    @Override
    public void write(int addr, byte[] data, int offset, int size) {
        if (offset < 0 || size < 0 || offset + size > data.length) throw oob(offset, size);
        checkBounds(addr, size);
        while (size > 0) {
            int po = addr & PAGE_MASK, chunk = min(size, PAGE_SIZE - po);
            pages[addr >>> PAGE_SHIFT].put(po, data, offset, chunk);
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
            pages[addr >>> PAGE_SHIFT].get(po, out, d, chunk);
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
            pages[addr >>> PAGE_SHIFT].put(po, src, 0, chunk);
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
            // 겹침, dest 가 뒤: 뒤에서부터 (페이지 단위 조각, 조각 안은 put(ByteBuffer) = memmove)
            dest += size; src += size;
            while (size > 0) {
                int da = (dest & PAGE_MASK) == 0 ? PAGE_SIZE : dest & PAGE_MASK;
                int sa = (src & PAGE_MASK) == 0 ? PAGE_SIZE : src & PAGE_MASK;
                int chunk = min(size, min(da, sa));
                dest -= chunk; src -= chunk; size -= chunk;
                pages[dest >>> PAGE_SHIFT].put(dest & PAGE_MASK, pages[src >>> PAGE_SHIFT], src & PAGE_MASK, chunk);
            }
        } else {
            while (size > 0) {
                int chunk = min(size, PAGE_SIZE - Math.max(dest & PAGE_MASK, src & PAGE_MASK));
                pages[dest >>> PAGE_SHIFT].put(dest & PAGE_MASK, pages[src >>> PAGE_SHIFT], src & PAGE_MASK, chunk);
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

    // ---- 원자 연산: int/long = VarHandle, byte/short = 감싸는 int 에 CAS ----
    // wasm 원자 연산은 자연 정렬이 필수(어긋나면 trap) — [apage] 가 검사한다.

    @Override public void atomicFence() { VarHandle.fullFence(); }

    private ByteBuffer apage(int addr, int size) {
        if (addr < 0 || (long) addr + size > sizeInBytes()) throw oob(addr, size);
        // wasm 원자 연산은 자연 정렬 필수 — 어긋나면 trap (VarHandle 의 IllegalStateException·16비트 마스크 넘침 대신, HeapMemory 와 같게)
        if ((addr & (size - 1)) != 0) throw new WasmRuntimeException("unaligned atomic");
        return pages[addr >>> PAGE_SHIFT];
    }

    @Override public int atomicReadInt(int a) { return (int) INT.getVolatile(apage(a, 4), a & PAGE_MASK); }
    @Override public long atomicReadLong(int a) { return (long) LONG.getVolatile(apage(a, 8), a & PAGE_MASK); }
    @Override public void atomicWriteInt(int a, int v) { INT.setVolatile(apage(a, 4), a & PAGE_MASK, v); }
    @Override public void atomicWriteLong(int a, long v) { LONG.setVolatile(apage(a, 8), a & PAGE_MASK, v); }
    @Override public int atomicAddInt(int a, int d) { return (int) INT.getAndAdd(apage(a, 4), a & PAGE_MASK, d); }
    @Override public long atomicAddLong(int a, long d) { return (long) LONG.getAndAdd(apage(a, 8), a & PAGE_MASK, d); }
    @Override public int atomicAndInt(int a, int m) { return (int) INT.getAndBitwiseAnd(apage(a, 4), a & PAGE_MASK, m); }
    @Override public long atomicAndLong(int a, long m) { return (long) LONG.getAndBitwiseAnd(apage(a, 8), a & PAGE_MASK, m); }
    @Override public int atomicOrInt(int a, int m) { return (int) INT.getAndBitwiseOr(apage(a, 4), a & PAGE_MASK, m); }
    @Override public long atomicOrLong(int a, long m) { return (long) LONG.getAndBitwiseOr(apage(a, 8), a & PAGE_MASK, m); }
    @Override public int atomicXorInt(int a, int m) { return (int) INT.getAndBitwiseXor(apage(a, 4), a & PAGE_MASK, m); }
    @Override public long atomicXorLong(int a, long m) { return (long) LONG.getAndBitwiseXor(apage(a, 8), a & PAGE_MASK, m); }
    @Override public int atomicXchgInt(int a, int v) { return (int) INT.getAndSet(apage(a, 4), a & PAGE_MASK, v); }
    @Override public long atomicXchgLong(int a, long v) { return (long) LONG.getAndSet(apage(a, 8), a & PAGE_MASK, v); }
    @Override public int atomicCmpxchgInt(int a, int e, int r) { return (int) INT.compareAndExchange(apage(a, 4), a & PAGE_MASK, e, r); }
    @Override public long atomicCmpxchgLong(int a, long e, long r) { return (long) LONG.compareAndExchange(apage(a, 8), a & PAGE_MASK, e, r); }

    /** 좁은(byte/short) 원자 연산 — 감싸는 정렬 int 에 CAS 루프. op: 0 add, 1 and, 2 or, 3 xor, 4 xchg. @return 이전 값(부호 없는 width 비트) */
    private int narrowRmw(int a, int width, int operand, int op) {
        ByteBuffer p = apage(a, width >>> 3);
        int off = a & PAGE_MASK, word = off & ~3, shift = (off & 3) * 8;
        int mask = (width == 8 ? 0xFF : 0xFFFF) << shift;
        while (true) {
            int cur = (int) INT.getVolatile(p, word);
            int old = (cur & mask) >>> shift;
            int nv = switch (op) {
                case 0 -> old + operand;
                case 1 -> old & operand;
                case 2 -> old | operand;
                case 3 -> old ^ operand;
                default -> operand;
            };
            int next = (cur & ~mask) | ((nv << shift) & mask);
            if ((int) INT.compareAndExchange(p, word, cur, next) == cur) return old;
        }
    }

    private int narrowCmpxchg(int a, int width, int expected, int replacement) {
        ByteBuffer p = apage(a, width >>> 3);
        int off = a & PAGE_MASK, word = off & ~3, shift = (off & 3) * 8;
        int m = width == 8 ? 0xFF : 0xFFFF, mask = m << shift;
        expected &= m;
        while (true) {
            int cur = (int) INT.getVolatile(p, word);
            int old = (cur & mask) >>> shift;
            if (old != expected) return old;
            int next = (cur & ~mask) | ((replacement & m) << shift);
            if ((int) INT.compareAndExchange(p, word, cur, next) == cur) return old;
        }
    }

    private int narrowRead(int a, int width) {
        ByteBuffer p = apage(a, width >>> 3);
        int off = a & PAGE_MASK;
        int cur = (int) INT.getVolatile(p, off & ~3);
        return (cur >>> ((off & 3) * 8)) & (width == 8 ? 0xFF : 0xFFFF);
    }

    @Override public byte atomicReadByte(int a) { return (byte) narrowRead(a, 8); }
    @Override public short atomicReadShort(int a) { return (short) narrowRead(a, 16); }
    @Override public void atomicWriteByte(int a, byte v) { narrowRmw(a, 8, v, 4); }
    @Override public void atomicWriteShort(int a, short v) { narrowRmw(a, 16, v, 4); }
    @Override public byte atomicAddByte(int a, byte d) { return (byte) narrowRmw(a, 8, d, 0); }
    @Override public short atomicAddShort(int a, short d) { return (short) narrowRmw(a, 16, d, 0); }
    @Override public byte atomicAndByte(int a, byte m) { return (byte) narrowRmw(a, 8, m, 1); }
    @Override public short atomicAndShort(int a, short m) { return (short) narrowRmw(a, 16, m, 1); }
    @Override public byte atomicOrByte(int a, byte m) { return (byte) narrowRmw(a, 8, m, 2); }
    @Override public short atomicOrShort(int a, short m) { return (short) narrowRmw(a, 16, m, 2); }
    @Override public byte atomicXorByte(int a, byte m) { return (byte) narrowRmw(a, 8, m, 3); }
    @Override public short atomicXorShort(int a, short m) { return (short) narrowRmw(a, 16, m, 3); }
    @Override public byte atomicXchgByte(int a, byte v) { return (byte) narrowRmw(a, 8, v, 4); }
    @Override public short atomicXchgShort(int a, short v) { return (short) narrowRmw(a, 16, v, 4); }
    @Override public byte atomicCmpxchgByte(int a, byte e, byte r) { return (byte) narrowCmpxchg(a, 8, e, r); }
    @Override public short atomicCmpxchgShort(int a, short e, short r) { return (short) narrowCmpxchg(a, 16, e, r); }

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

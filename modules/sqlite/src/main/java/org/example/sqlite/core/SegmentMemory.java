package org.example.sqlite.core;

import static java.lang.Math.min;
import static run.endive.runtime.ConstantEvaluators.computeConstantValue;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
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
 * JVM 힙 linear memory — 페이지 = {@code long[]} 를 감싼 MemorySegment, 원자 연산 락 없음 (JDK 22+).
 * 힙 밖이 필요하면 {@link NioBufferMemory} (direct ByteBuffer 가 같은 일을 한다 — 별도 off-heap 세그먼트 구현은 두지 않는다).
 *
 * <p>JDK 22+ 에서 힙 원자 접근이 막히는 이유는 정렬이다: {@code byte[]} 힙 세그먼트의 최대 정렬은 1 이라
 * {@code JAVA_INT}/{@code JAVA_LONG} 원자 접근이 "incompatible with alignment constraint" 로 거부되고,
 * 힙 ByteBuffer 는 아예 "Atomic access not supported for heap buffer". {@code long[]} 로 만든 힙 세그먼트는
 * 8바이트 정렬이 보장되므로 int/long 원자 연산이 락 없이 VarHandle 로 된다.
 * {@code ofArray(long[]).asByteBuffer()} 는 UnsupportedOperationException 이라 ByteBuffer 로 되돌리지 않는다.
 *
 * <ul>
 *   <li>일반 읽기·쓰기 = {@code *_UNALIGNED} LE 레이아웃 (wasm 은 정렬 안 된 load/store 허용).</li>
 *   <li>원자 = 정렬 {@code JAVA_INT}/{@code JAVA_LONG} LE VarHandle. 어긋난 주소는 직접 검사해 trap.
 *       byte/short 원자 RMW 는 세그먼트 VarHandle 이 지원하지 않아 감싸는 정렬 int 에 CAS 루프.</li>
 *   <li>벌크 = {@link MemorySegment#copy} (같은 세그먼트 겹침은 memmove), fill = {@link MemorySegment#fill}.</li>
 *   <li>grow 는 페이지를 덧붙이기만 한다. wait/notify 는 주소별 ReentrantLock+Condition.</li>
 * </ul>
 * 바이트 순서는 항상 LE 레이아웃으로만 접근한다 — 바탕 {@code long[]} 를 long 으로 직접 읽지 말 것.
 */
public final class SegmentMemory implements Memory {
    private static final int PAGE_SHIFT = 16;
    private static final int PAGE_MASK = PAGE_SIZE - 1;
    private static final ByteOrder LE = ByteOrder.LITTLE_ENDIAN;

    private static final ValueLayout.OfByte U8 = ValueLayout.JAVA_BYTE;
    private static final ValueLayout.OfShort U16 = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(LE);
    private static final ValueLayout.OfInt U32 = ValueLayout.JAVA_INT_UNALIGNED.withOrder(LE);
    private static final ValueLayout.OfLong U64 = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(LE);
    /** 좌표 (MemorySegment, long offset). */
    private static final VarHandle INT = ValueLayout.JAVA_INT.withOrder(LE).varHandle();
    private static final VarHandle LONG = ValueLayout.JAVA_LONG.withOrder(LE).varHandle();

    private final MemoryLimits limits;
    private final MemorySegment[] pages;
    private volatile int nPages;
    private final ReentrantLock growLock = new ReentrantLock();
    private DataSegment[] dataSegments;

    public SegmentMemory(MemoryLimits limits) {
        this.limits = limits;
        this.pages = new MemorySegment[min(limits.maximumPages(), RUNTIME_MAX_PAGES)];
        for (int i = 0; i < limits.initialPages(); i++) pages[i] = newPage();
        this.nPages = limits.initialPages();
    }

    /** JVM 힙 {@code long[]} 페이지 (8바이트 정렬) — GC 가 회수, 원자 연산 락 없음. */
    private static MemorySegment newPage() { return MemorySegment.ofArray(new long[PAGE_SIZE / Long.BYTES]); }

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

    /** 경계 검사 없이 — 할당 안 된 칸은 null 이라 NPE/IOOBE 를 [wrap] 이 out of bounds 로 바꾼다. */
    private MemorySegment page(int addr) { return pages[addr >>> PAGE_SHIFT]; }

    // ---- 벌크 ----

    @Override
    public void write(int addr, byte[] data, int offset, int size) {
        if (offset < 0 || size < 0 || offset + size > data.length) throw oob(offset, size);
        checkBounds(addr, size);
        while (size > 0) {
            int po = addr & PAGE_MASK, chunk = min(size, PAGE_SIZE - po);
            MemorySegment.copy(data, offset, pages[addr >>> PAGE_SHIFT], U8, po, chunk);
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
            MemorySegment.copy(pages[addr >>> PAGE_SHIFT], U8, po, out, d, chunk);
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
            MemorySegment p = pages[addr >>> PAGE_SHIFT];
            (po == 0 && chunk == PAGE_SIZE ? p : p.asSlice(po, chunk)).fill(value);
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
                MemorySegment.copy(pages[src >>> PAGE_SHIFT], src & PAGE_MASK, pages[dest >>> PAGE_SHIFT], dest & PAGE_MASK, chunk);
            }
        } else {
            while (size > 0) {
                int chunk = min(size, PAGE_SIZE - Math.max(dest & PAGE_MASK, src & PAGE_MASK));
                MemorySegment.copy(pages[src >>> PAGE_SHIFT], src & PAGE_MASK, pages[dest >>> PAGE_SHIFT], dest & PAGE_MASK, chunk);
                dest += chunk; src += chunk; size -= chunk;
            }
        }
    }

    // ---- 문자열 (C 문자열은 MemorySegment 의 getString/setString 을 페이지 안에서) ----
    // 길이를 아는 readString 은 기본(readBytes + new String)이 최선이다: 공개 API 로는 String 이 byte[] 를 복사 없이 넘겨받을 수 없고,
    // JDK 25 에는 길이를 받는 getString 이 없다. 특화하는 건 NUL 종단 쪽:
    //  - 읽기: endive 기본은 바이트마다 read(int) 로 NUL 을 찾는다 → 페이지 세그먼트 getString (JDK 의 SWAR strlen).
    //  - 쓰기: endive 기본은 writeString(addr, s + "\0") (문자열 연결 + getBytes) → setString 은 ASCII 호환 String 이면
    //    String 내부 바이트를 바로 복사한다 (할당 없음).
    // getString/setString 의 종단자 폭은 charset 을 따른다 (UTF-16 이면 2바이트). endive 의미는 항상 0 바이트 하나라서
    // 한 바이트 종단 charset 만 세그먼트 경로로 보내고 나머지는 strlen + 기본 경로.

    private static final long LO = 0x0101010101010101L;
    private static final long HI = 0x8080808080808080L;

    /** 0 바이트 하나가 종단자인 charset 의 문자당 최대 바이트 수, 아니면 0. */
    private static int maxBytesPerChar(Charset cs) {
        if (cs == StandardCharsets.UTF_8) return 3; // 보충 문자 = char 2개 → 4바이트, char 당 3 이하
        if (cs == StandardCharsets.US_ASCII || cs == StandardCharsets.ISO_8859_1) return 1;
        return 0;
    }

    /**
     * {@code addr} 의 NUL 종단 문자열 바이트 길이 (0 바이트 하나 기준). 페이지를 넘는 문자열·한 바이트 종단이 아닌 charset 용.
     * {@code addr} 를 감싸는 정렬 8바이트 워드부터 SWAR 영바이트 검사 — 첫 워드의 {@code addr} 앞 바이트는 0xFF 로 덮어 무시.
     * 정렬 워드는 페이지(64KiB)를 넘지 않는다. 메모리 끝까지 없으면 out of bounds.
     */
    private int strlen(int addr) {
        int end = sizeInBytes();
        if (addr < 0 || addr >= end) throw oob(addr, 1);
        int w = addr & ~7;
        long v = pages[w >>> PAGE_SHIFT].get(U64, w & PAGE_MASK) | ((1L << ((addr & 7) << 3)) - 1);
        while (true) {
            long z = (v - LO) & ~v & HI; // 가장 낮은 표시 바이트는 정확 (오탐은 진짜 0 보다 위 바이트에서만)
            if (z != 0) return w + (Long.numberOfTrailingZeros(z) >>> 3) - addr;
            w += 8;
            if (w >= end) throw oob(addr, w - addr);
            v = pages[w >>> PAGE_SHIFT].get(U64, w & PAGE_MASK);
        }
    }

    @Override public String readCString(int addr) { return readCString(addr, StandardCharsets.UTF_8); }

    @Override
    public String readCString(int addr, Charset charset) {
        if (maxBytesPerChar(charset) != 0 && addr >= 0 && addr < sizeInBytes()) {
            try {
                return pages[addr >>> PAGE_SHIFT].getString(addr & PAGE_MASK, charset);
            } catch (IndexOutOfBoundsException pageEndBeforeNul) {
                // 페이지 안에 NUL 이 없음 (페이지를 넘는 문자열) → 아래
            }
        }
        int n = strlen(addr);
        return n == 0 ? "" : new String(readBytes(addr, n), charset);
    }

    @Override public void writeCString(int addr, String str) { writeCString(addr, str, StandardCharsets.UTF_8); }

    @Override
    public void writeCString(int addr, String str, Charset charset) {
        int k = maxBytesPerChar(charset);
        int po = addr & PAGE_MASK;
        // 최악 길이 + NUL 이 이 페이지·메모리 안에 확실히 들어갈 때만 — 쓰다가 경계에서 실패하는 부분 쓰기가 없다.
        if (k != 0 && addr >= 0 && (long) str.length() * k + 1 <= PAGE_SIZE - po && addr < sizeInBytes()) {
            pages[addr >>> PAGE_SHIFT].setString(po, str, charset);
            return;
        }
        byte[] b = str.getBytes(charset);
        checkBounds(addr, b.length + 1);
        write(addr, b, 0, b.length);
        writeByte(addr + b.length, (byte) 0);
    }

    // ---- 단일 값 (페이지 경계를 넘으면 바이트 조립) ----

    @Override
    public byte read(int addr) {
        try { return page(addr).get(U8, addr & PAGE_MASK); } catch (RuntimeException e) { throw wrap(e, addr, 1); }
    }

    @Override
    public void writeByte(int addr, byte data) {
        try { page(addr).set(U8, addr & PAGE_MASK, data); } catch (RuntimeException e) { throw wrap(e, addr, 1); }
    }

    @Override
    public short readShort(int addr) {
        int off = addr & PAGE_MASK;
        if (off + 2 <= PAGE_SIZE) {
            try { return page(addr).get(U16, off); } catch (RuntimeException e) { throw wrap(e, addr, 2); }
        }
        return (short) ((read(addr) & 0xFF) | (read(addr + 1) << 8));
    }

    @Override
    public void writeShort(int addr, short data) {
        int off = addr & PAGE_MASK;
        if (off + 2 <= PAGE_SIZE) {
            try { page(addr).set(U16, off, data); return; } catch (RuntimeException e) { throw wrap(e, addr, 2); }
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
            try { return page(addr).get(U32, off); } catch (RuntimeException e) { throw wrap(e, addr, 4); }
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
            try { page(addr).set(U32, off, data); return; } catch (RuntimeException e) { throw wrap(e, addr, 4); }
        }
        checkBounds(addr, 4);
        for (int i = 0; i < 4; i++) writeByte(addr + i, (byte) (data >>> (8 * i)));
    }

    @Override
    public long readLong(int addr) {
        int off = addr & PAGE_MASK;
        if (off + 8 <= PAGE_SIZE) {
            try { return page(addr).get(U64, off); } catch (RuntimeException e) { throw wrap(e, addr, 8); }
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
            try { page(addr).set(U64, off, data); return; } catch (RuntimeException e) { throw wrap(e, addr, 8); }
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

    // ---- 원자 연산: int/long = 정렬 VarHandle, byte/short = 감싸는 int 에 CAS ----
    // wasm 원자 연산은 자연 정렬 필수(어긋나면 trap). 페이지가 64KiB 라 페이지 안 정렬 = 전역 정렬.

    @Override public void atomicFence() { VarHandle.fullFence(); }

    /** 경계 + 정렬 검사 후 페이지. 정렬되어 있으면 원자 접근은 페이지 경계를 넘지 않는다. */
    private MemorySegment apage(int addr, int size) {
        if (addr < 0 || (long) addr + size > sizeInBytes()) throw oob(addr, size);
        if ((addr & (size - 1)) != 0) throw new WasmRuntimeException("unaligned atomic");
        return pages[addr >>> PAGE_SHIFT];
    }

    private static long po(int a) { return a & PAGE_MASK; }

    @Override public int atomicReadInt(int a) { return (int) INT.getVolatile(apage(a, 4), po(a)); }
    @Override public long atomicReadLong(int a) { return (long) LONG.getVolatile(apage(a, 8), po(a)); }
    @Override public void atomicWriteInt(int a, int v) { INT.setVolatile(apage(a, 4), po(a), v); }
    @Override public void atomicWriteLong(int a, long v) { LONG.setVolatile(apage(a, 8), po(a), v); }
    @Override public int atomicAddInt(int a, int d) { return (int) INT.getAndAdd(apage(a, 4), po(a), d); }
    @Override public long atomicAddLong(int a, long d) { return (long) LONG.getAndAdd(apage(a, 8), po(a), d); }
    @Override public int atomicAndInt(int a, int m) { return (int) INT.getAndBitwiseAnd(apage(a, 4), po(a), m); }
    @Override public long atomicAndLong(int a, long m) { return (long) LONG.getAndBitwiseAnd(apage(a, 8), po(a), m); }
    @Override public int atomicOrInt(int a, int m) { return (int) INT.getAndBitwiseOr(apage(a, 4), po(a), m); }
    @Override public long atomicOrLong(int a, long m) { return (long) LONG.getAndBitwiseOr(apage(a, 8), po(a), m); }
    @Override public int atomicXorInt(int a, int m) { return (int) INT.getAndBitwiseXor(apage(a, 4), po(a), m); }
    @Override public long atomicXorLong(int a, long m) { return (long) LONG.getAndBitwiseXor(apage(a, 8), po(a), m); }
    @Override public int atomicXchgInt(int a, int v) { return (int) INT.getAndSet(apage(a, 4), po(a), v); }
    @Override public long atomicXchgLong(int a, long v) { return (long) LONG.getAndSet(apage(a, 8), po(a), v); }
    @Override public int atomicCmpxchgInt(int a, int e, int r) { return (int) INT.compareAndExchange(apage(a, 4), po(a), e, r); }
    @Override public long atomicCmpxchgLong(int a, long e, long r) { return (long) LONG.compareAndExchange(apage(a, 8), po(a), e, r); }

    /** 좁은(byte/short) 원자 RMW — 감싸는 정렬 int 에 CAS 루프. op: 0 add, 1 and, 2 or, 3 xor, 4 xchg. @return 이전 값(부호 없는 width 비트) */
    private int narrowRmw(int a, int width, int operand, int op) {
        MemorySegment p = apage(a, width >>> 3);
        int off = a & PAGE_MASK, shift = (off & 3) * 8;
        long word = off & ~3;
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
        MemorySegment p = apage(a, width >>> 3);
        int off = a & PAGE_MASK, shift = (off & 3) * 8;
        long word = off & ~3;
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
        MemorySegment p = apage(a, width >>> 3);
        int off = a & PAGE_MASK;
        int cur = (int) INT.getVolatile(p, (long) (off & ~3));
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
        int pending; // 깨우기로 한 수 (0 <= pending <= waiters)
    }

    private final ConcurrentHashMap<Integer, WaitState> waitStates = new ConcurrentHashMap<>();

    /** Memory 의 기본 원자 연산(synchronized (lock(addr)))만 부르는데 전부 위에서 덮었다 — 도달 불가. */
    @Override
    public Lock lock(int address) {
//        throw new UnsupportedOperationException();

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

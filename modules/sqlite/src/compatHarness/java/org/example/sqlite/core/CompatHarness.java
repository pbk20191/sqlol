package org.example.sqlite.core;

import org.jspecify.annotations.NullMarked;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import run.endive.runtime.Memory;
import run.endive.runtime.WasmRuntimeException;
import run.endive.wasm.types.MemoryLimits;

/**
 * compat 소스셋(PagedMemory·BufferPage·ArrayPage)을 JDK 11/17/21 에서 실제로 돌리는 하네스 (BUILD §31).
 * JUnit 테스트는 JDK 25 바이트코드라 옛 JVM 에서 못 돈다 — 이 파일만 {@code --release 11}.
 * JDK 25 테스트 JVM 이 못 밟는 분기를 덮는다: heap ByteBuffer·byte[] 원자 연산 true 경로 (11~21), 절대 벌크 MethodHandle 이
 * 없을 때의 duplicate() 대체 경로 (11/12). 실패하면 종료 코드 1.
 *
 * <p>실행: {@code ./gradlew :modules:sqlite:compatHarness} (JDK 11, 17, 21 각각).
 */
@NullMarked
public final class CompatHarness {
    private static int failures;

    private static void check(boolean ok, String what) {
        if (!ok) { failures++; System.out.println("  FAIL " + what); }
    }

    private interface Body { void run() throws Exception; }

    private static void traps(String what, Body b) {
        try { b.run(); check(false, what + ": no trap"); }
        catch (WasmRuntimeException expected) { /* ok */ }
        catch (Exception e) { check(false, what + ": " + e); }
    }

    public static void main(String[] args) throws Exception {
        int feature = Runtime.version().feature();
        System.out.println("[compat] " + BufferPage.capabilities() + " arrayAtomics=" + ArrayPage.ATOMICS);
        check(BufferPage.HEAP_ATOMICS == (feature <= 21), "HEAP_ATOMICS on Java " + feature);
        check(ArrayPage.ATOMICS == (feature <= 21), "ArrayPage.ATOMICS on Java " + feature);

        List<PageAllocator> shared = new ArrayList<>();
        shared.add(BufferPage.direct());
        if (BufferPage.HEAP_ATOMICS) shared.add(BufferPage.heap());
        if (ArrayPage.ATOMICS) shared.add(ArrayPage.allocator());

        for (PageAllocator a : shared) {
            System.out.println(" shared " + a);
            check(bulkRace(new PagedMemory(new MemoryLimits(4, 64, true), a)) == 0, a + " bulk race");
            narrowAtomics(new PagedMemory(new MemoryLimits(4, 64, true), a), a.toString());
            plain(new PagedMemory(new MemoryLimits(4, 64, true), a), a.toString());
        }
        for (PageAllocator a : new PageAllocator[] {BufferPage.heap(), ArrayPage.allocator()}) {
            System.out.println(" non-shared " + a);
            plain(new PagedMemory(new MemoryLimits(4, 64, false), a), a + " non-shared");
            if (!a.atomic()) {
                try { new PagedMemory(new MemoryLimits(4, 64, true), a); check(false, a + " shared must be refused"); }
                catch (UnsupportedOperationException expected) { /* ok */ }
            }
        }
        System.out.println(failures == 0 ? "[compat] OK on Java " + feature : "[compat] " + failures + " FAILURES on Java " + feature);
        System.exit(failures == 0 ? 0 : 1);
    }

    /** 8 스레드가 같은 페이지의 서로 다른 구간에 벌크 쓰기·읽기 — 엇갈린 수. */
    private static int bulkRace(Memory m) throws Exception {
        int threads = 8, len = 64;
        CyclicBarrier bar = new CyclicBarrier(threads);
        AtomicInteger bad = new AtomicInteger();
        Thread[] ts = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int id = t;
            ts[t] = new Thread(() -> {
                byte[] mine = new byte[len];
                Arrays.fill(mine, (byte) (id + 1));
                int base = 1024 + id * len;
                try { bar.await(); } catch (Exception e) { throw new RuntimeException(e); }
                for (int r = 0; r < 20_000; r++) {
                    m.write(base, mine, 0, len);
                    for (byte x : m.readBytes(base, len)) if (x != (byte) (id + 1)) { bad.incrementAndGet(); break; }
                }
            });
            ts[t].start();
        }
        for (Thread t : ts) t.join();
        return bad.get();
    }

    private static void narrowAtomics(Memory m, String a) throws Exception {
        int n = 100_000;
        Thread[] ts = {
            new Thread(() -> { for (int i = 0; i < n; i++) m.atomicAddByte(4096, (byte) 1); }),
            new Thread(() -> { for (int i = 0; i < n; i++) m.atomicAddByte(4097, (byte) 1); }),
            new Thread(() -> { for (int i = 0; i < n; i++) m.atomicAddShort(4098, (short) 1); }),
            new Thread(() -> { for (int i = 0; i < n; i++) m.atomicAddLong(8192, 3); }),
            new Thread(() -> { for (int i = 0; i < n; i++) m.atomicAddInt(12288, 1); }),
            new Thread(() -> { for (int i = 0; i < n; i++) m.atomicAddInt(12288, 1); }),
        };
        for (Thread t : ts) t.start();
        for (Thread t : ts) t.join();
        check(m.atomicReadByte(4096) == (byte) n, a + " atomic byte 0");
        check(m.atomicReadByte(4097) == (byte) n, a + " atomic byte 1");
        check(m.atomicReadShort(4098) == (short) n, a + " atomic short");
        check(m.atomicReadLong(8192) == 3L * n, a + " atomic long");
        check(m.atomicReadInt(12288) == 2 * n, a + " atomic int contended");
        check(m.atomicCmpxchgInt(12288, 2 * n, 7) == 2 * n && m.readInt(12288) == 7, a + " cmpxchg int");
        m.atomicWriteInt(65532, -1);
        check(m.atomicCmpxchgByte(65535, (byte) 0xFF, (byte) 1) == (byte) 0xFF && m.atomicReadInt(65532) == 0x01FFFFFF, a + " page-end narrow");
    }

    /** 일반 접근·trap·LE·겹치는 copy·fill·C 문자열 — 원자 불가 페이지면 원자 연산 = 일반 접근으로 같은 결과. */
    private static void plain(Memory m, String a) {
        traps(a + " unaligned atomic", () -> m.atomicAddInt(2, 1));
        traps(a + " oob read", () -> m.readInt(4 * 65536 - 2));
        m.writeLong(65536 - 3, 0x0807060504030201L);
        check(m.readLong(65536 - 3) == 0x0807060504030201L && m.read(65536) == 4, a + " page-crossing LE");
        check(m.atomicAddInt(8, 3) == 0 && m.atomicAddInt(8, 4) == 3 && m.atomicReadInt(8) == 7, a + " atomic add");
        byte[] ref = new byte[3 * 65536];
        for (int i = 0; i < ref.length; i++) ref[i] = (byte) ((i * 31) % 253);
        m.write(0, ref, 0, ref.length);
        m.copy(65536 + 30, 65536 - 20, 70_000);
        System.arraycopy(ref, 65536 - 20, ref, 65536 + 30, 70_000);
        m.copy(5, 7, 65_600);
        System.arraycopy(ref, 7, ref, 5, 65_600);
        m.fill((byte) 0x5A, 65536 - 9, 2 * 65536 + 11);
        Arrays.fill(ref, 65536 - 9, 2 * 65536 + 11, (byte) 0x5A);
        check(Arrays.equals(ref, m.readBytes(0, ref.length)), a + " copy/fill");
        String s = "héllo ✓ " + "x".repeat(65536);
        m.writeCString(65536 - 40, s);
        check(s.equals(m.readCString(65536 - 40)), a + " C string across pages");
        check(m.read(65536 - 40 + s.getBytes(StandardCharsets.UTF_8).length) == 0, a + " C string NUL");
    }
}

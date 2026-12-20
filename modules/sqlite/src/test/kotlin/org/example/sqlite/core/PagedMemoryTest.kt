package org.example.sqlite.core

import run.endive.runtime.Memory
import run.endive.runtime.WasmRuntimeException
import run.endive.wasm.types.MemoryLimits
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** §31 PagedMemory — 페이지 백엔드(Page) 마다 같은 계약: 병렬 벌크, 원자 연산, trap·LE, grow 동시성, 겹치는 copy. */
class PagedMemoryTest {
    private fun lim() = MemoryLimits(4, 64, true)

    /** 공유 메모리에 쓸 수 있는 allocator (이 JVM 에서 원자 연산이 되는 것). */
    private val sharedAllocs: List<PageAllocator> = buildList {
        add(BufferPage.direct())
        add(HeapPages.heap())   // §39: 21 = ArrayPage, 22+ = SegmentPage
        if (BufferPage.HEAP_ATOMICS) add(BufferPage.heap())
        if (ArrayPage.ATOMICS) add(ArrayPage.allocator())
    }

    /** 8 스레드가 **같은 페이지**의 서로 다른 구간에 벌크 쓰기·읽기를 반복 — 엇갈린 바이트 수. */
    private fun bulkRace(m: Memory, rounds: Int = 20_000): Int {
        val threads = 8; val len = 64
        val bar = CyclicBarrier(threads)
        val bad = AtomicInteger()
        (0 until threads).map { t ->
            thread {
                val mine = ByteArray(len) { (t + 1).toByte() }
                val base = 1024 + t * len   // 모두 페이지 0
                bar.await()
                repeat(rounds) {
                    m.write(base, mine, 0, len)
                    val got = m.readBytes(base, len)
                    if (got.any { it != (t + 1).toByte() }) bad.incrementAndGet()
                }
            }
        }.forEach { it.join() }
        for (t in 0 until threads) {
            val got = m.readBytes(1024 + t * len, len)
            if (got.any { it != (t + 1).toByte() }) bad.incrementAndGet()
        }
        return bad.get()
    }

    private fun narrowAtomics(m: Memory) {
        val n = 100_000
        val ts = listOf(
            thread { repeat(n) { m.atomicAddByte(4096, 1) } },
            thread { repeat(n) { m.atomicAddByte(4097, 1) } },
            thread { repeat(n) { m.atomicAddShort(4098, 1) } },
            thread { repeat(n) { m.atomicAddLong(8192, 3) } },
        )
        ts.forEach { it.join() }
        assertEquals((n % 256).toByte(), m.atomicReadByte(4096))
        assertEquals((n % 256).toByte(), m.atomicReadByte(4097))
        assertEquals(n.toShort(), m.atomicReadShort(4098))
        assertEquals(3L * n, m.atomicReadLong(8192))
        m.atomicXchgByte(4096, 5)
        assertEquals(5.toByte(), m.atomicCmpxchgByte(4096, 4, 9), "기대값 불일치면 바꾸지 않고 현재값")
        assertEquals(5.toByte(), m.atomicCmpxchgByte(4096, 5, 9))
        assertEquals(9.toByte(), m.atomicReadByte(4096))
        assertEquals((n % 256).toByte(), m.atomicReadByte(4097), "이웃 바이트 보존")
        // 페이지 마지막 정렬 워드
        m.atomicWriteInt(65532, -1)
        assertEquals(0xFF.toByte(), m.atomicCmpxchgByte(65535, 0xFF.toByte(), 1))
        assertEquals(0x01FFFFFF, m.atomicReadInt(65532))
        m.atomicWriteInt(65524, 0x0BADBEEF)
        m.atomicWriteLong(65528, 10)
        assertEquals(10L, m.atomicAddLong(65528, 5))
        assertEquals(15L, m.readLong(65528))
        assertEquals(0x0BADBEEF, m.readInt(65524), "long 원자 연산 앞 이웃 int")
    }

    private fun trapsAndLe(m: Memory) {
        assertFailsWith<WasmRuntimeException> { m.atomicAddInt(2, 1) }
        assertFailsWith<WasmRuntimeException> { m.atomicCmpxchgLong(4, 0, 1) }
        assertFailsWith<WasmRuntimeException> { m.atomicAddShort(1, 1) }
        assertFailsWith<WasmRuntimeException> { m.readInt(4 * 65536 - 2) }
        assertFailsWith<WasmRuntimeException> { m.read(4 * 65536) }
        assertFailsWith<WasmRuntimeException> { m.atomicReadInt(4 * 65536) }
        m.writeLong(65536 - 3, 0x0807060504030201L)          // 페이지 0/1 경계 걸침
        assertEquals(0x0807060504030201L, m.readLong(65536 - 3))
        assertEquals(0x04.toByte(), m.read(65536))
        m.writeI32(13, 0x11223344)                              // 정렬 안 된 일반 쓰기
        assertEquals(0x44.toByte(), m.read(13))
        assertEquals(0x11223344, m.readInt(13))
        m.writeShort(65535, 0x2211)
        assertEquals(0x2211.toShort(), m.readShort(65535))
        m.atomicWriteInt(16, -2)
        assertEquals(-2, m.readInt(16))
        assertEquals(4, m.grow(2)); assertEquals(6, m.pages())
        m.fill(7, 65536 * 4 + 10, 65536 * 6)
        assertEquals(7.toByte(), m.read(65536 * 6 - 1))
        assertEquals(0.toByte(), m.read(65536 * 4 + 9))
    }

    /** 겹치는 copy 양방향, 페이지 경계 걸침 — 기대값은 ByteArray 에서 같은 연산. */
    private fun overlappingCopies(m: Memory) {
        val size = 3 * 65536
        val ref = ByteArray(size) { ((it * 31) % 253).toByte() }
        m.write(0, ref, 0, size)
        fun copy(dest: Int, src: Int, n: Int) {
            m.copy(dest, src, n)
            System.arraycopy(ref, src, ref, dest, n)   // arraycopy 는 겹침을 memmove 로
            assertEquals(ref.toList(), m.readBytes(0, size).toList(), "copy($dest, $src, $n)")
        }
        copy(65536 - 100, 65536 - 150, 300)      // dest 뒤, 경계 걸침
        copy(65536 - 150, 65536 - 100, 300)      // dest 앞
        copy(65536 + 30, 65536 - 20, 70_000)     // 큰 겹침, 경계 둘
        copy(5, 7, 65_600)                        // 앞으로 당김, 경계 걸침
    }

    @Test
    fun `병렬 벌크 접근 정확`() {
        for (a in sharedAllocs) assertEquals(0, bulkRace(PagedMemory(lim(), a)), "$a")
    }

    @Test
    fun `좁은·넓은 원자 연산 이웃 보존과 페이지 끝`() {
        for (a in sharedAllocs) narrowAtomics(PagedMemory(lim(), a))
    }

    @Test
    fun `어긋난 원자·경계 밖 trap, 페이지 걸친 일반 접근 LE`() {
        for (a in sharedAllocs) trapsAndLe(PagedMemory(lim(), a))
    }

    @Test
    fun `copy 겹침 양방향·페이지 걸침`() {
        for (a in sharedAllocs) overlappingCopies(PagedMemory(lim(), a))
    }

    @Test
    fun `grow 중 동시 접근 - 새 페이지는 pages 공개 전에 준비`() {
        for (a in sharedAllocs) {
            val m = PagedMemory(lim(), a)
            val err = AtomicReference<Throwable>()
            val done = java.util.concurrent.atomic.AtomicBoolean()
            val readers = (0 until 4).map { t ->
                thread {
                    try {
                        while (!done.get()) {
                            val addr = m.pages() * 65536 - 8 - t * 16
                            m.writeLong(addr, addr.toLong())
                            assertEquals(addr.toLong(), m.readLong(addr))
                            m.atomicAddInt(addr and 3.inv(), 0)
                        }
                    } catch (e: Throwable) { err.compareAndSet(null, e) }
                }
            }
            repeat(60) { assertEquals(4 + it, m.grow(1)) }
            done.set(true)
            readers.forEach { it.join() }
            assertNull(err.get(), "$a: ${err.get()}")
            assertEquals(-1, m.grow(1), "최대 64 페이지")
        }
    }

    @Test
    fun `heap BufferPage - 원자 불가 JVM 은 공유 거부, 비공유는 일반 접근`() {
        println("[BufferPage] ${BufferPage.capabilities()}")
        nonSharedPlainAtomics(BufferPage.heap())
        if (BufferPage.HEAP_ATOMICS) {
            val shared = PagedMemory(lim(), BufferPage.heap())
            assertEquals(0, bulkRace(shared))
            narrowAtomics(shared)
        } else {
            assertFailsWith<UnsupportedOperationException> { PagedMemory(lim(), BufferPage.heap()) }
        }
    }

    @Test
    fun `ArrayPage - 원자 불가 JVM 은 공유 거부, 비공유는 일반 접근`() {
        println("[ArrayPage] atomics=${ArrayPage.ATOMICS}")
        nonSharedPlainAtomics(ArrayPage.allocator())
        if (ArrayPage.ATOMICS) {
            val shared = PagedMemory(lim(), ArrayPage.allocator())
            assertEquals(0, bulkRace(shared))
            narrowAtomics(shared)
        } else {
            assertFailsWith<UnsupportedOperationException> { PagedMemory(lim(), ArrayPage.allocator()) }
        }
    }

    private fun nonSharedPlainAtomics(a: PageAllocator) {
        val m = PagedMemory(MemoryLimits(4, 64, false), a)
        assertEquals(7, m.atomicAddInt(8, 3).let { m.atomicAddInt(8, 4) + 4 })
        assertEquals(2.toByte(), m.atomicCmpxchgByte(9, 0, 2).let { m.atomicReadByte(9) })
        assertEquals(0x207L, m.atomicReadLong(8))
        assertFailsWith<WasmRuntimeException> { m.atomicAddInt(10, 1) }
        trapsAndLe(PagedMemory(MemoryLimits(4, 64, false), a))
        overlappingCopies(PagedMemory(MemoryLimits(4, 64, false), a))
    }

    /** C 문자열 — 페이지 안·걸침·메모리 끝·charset, endive 기본 구현과 같은 결과. [m] 은 4페이지 메모리. */
    private fun cStrings(m: Memory) {
        val dflt = object : Memory by m {}   // Kotlin 위임은 Java default 를 넘기지 않음 → endive 기본 readCString/writeCString
        fun put(a: Int, s: String) { val b = s.toByteArray(); m.write(a, b, 0, b.size); m.writeByte(a + b.size, 0) }
        val cases = listOf(1003 to "", 2001 to "a", 3005 to "héllo wörld ✓", 4096 to "x".repeat(1000),
            65536 - 5 to "cross-page-string", 2 * 65536 - 1 to "z".repeat(70_000))   // 마지막: 페이지 둘을 넘음
        for ((a, s) in cases) {
            put(a, s)
            assertEquals(s, m.readCString(a), "readCString @$a")
            assertEquals(dflt.readCString(a), m.readCString(a), "endive 기본과 같음 @$a")
            assertEquals(s, m.cstr(a), "CStrings.cstr @$a")
        }
        m.write(500, byteArrayOf(0x41, 0, 0x42, 0, 0, 0), 0, 6)
        assertEquals(dflt.readCString(500, Charsets.UTF_16LE), m.readCString(500, Charsets.UTF_16LE))
        m.fill(1, 4 * 65536 - 16, 4 * 65536)
        assertFailsWith<WasmRuntimeException> { m.readCString(4 * 65536 - 16) }
        assertFailsWith<WasmRuntimeException> { m.readCString(4 * 65536) }
        for ((a, s) in listOf(7000 to "plain ascii", 9000 to "한글 ✓ \uD83D\uDE00", 65536 - 3 to "spans pages", 0 to "")) {
            m.writeCString(a, s)
            assertEquals(s, m.readCString(a), "writeCString @$a")
            assertEquals(0.toByte(), m.read(a + s.toByteArray().size), "NUL @$a")
        }
        assertFailsWith<WasmRuntimeException> { m.writeCString(4 * 65536 - 3, "abc") }
    }

    @Test
    fun `C 문자열 - 페이지 안·걸침·메모리 끝·charset·endive 기본과 같은 결과`() {
        for (a in sharedAllocs) cStrings(PagedMemory(lim(), a))
        cStrings(PagedMemory(MemoryLimits(4, 64, false), ArrayPage.allocator()))
        cStrings(PagedMemory(MemoryLimits(4, 64, false), BufferPage.heap()))
    }

    /** 페이지 0 = SegmentPage, 1 = BufferPage(direct), 2 = ArrayPage, 3 = SegmentPage — 경계마다 종류가 바뀐다. */
    private fun mixed(): PagedMemory = PagedMemory(MemoryLimits(4, 64, false), HeapPages.heap()).also {
        it.replacePage(1, BufferPage.direct().allocate())
        it.replacePage(2, ArrayPage.allocator().allocate())
    }

    @Test
    fun `혼합 페이지 - 경계 걸친 단일 값·copy·fill·C 문자열`() {
        trapsAndLe(mixed())
        overlappingCopies(mixed())
        cStrings(mixed())
        val m = mixed()
        m.writeLong(2 * 65536 - 4, 0x1122334455667788L)                    // Buffer/Array 경계
        assertEquals(0x1122334455667788L, m.readLong(2 * 65536 - 4))
        val ref = ByteArray(4 * 65536)
        m.write(0, ByteArray(4 * 65536), 0, 4 * 65536)
        m.fill(9, 65536 - 10, 2 * 65536 + 10); java.util.Arrays.fill(ref, 65536 - 10, 2 * 65536 + 10, 9)
        m.copy(3 * 65536 - 50, 65536 - 100, 200); System.arraycopy(ref, 65536 - 100, ref, 3 * 65536 - 50, 200)
        assertEquals(ref.toList(), m.readBytes(0, 4 * 65536).toList())
        val s = "x".repeat(65536 + 40)                                       // Segment → Buffer → Array 로 이어지는 C 문자열
        m.writeCString(65536 - 20, s)
        assertEquals(s, m.readCString(65536 - 20))
        if (!ArrayPage.ATOMICS) assertFailsWith<IllegalArgumentException>("공유 메모리에 원자 불가 페이지") {
            PagedMemory(lim(), HeapPages.heap()).replacePage(1, ArrayPage.allocator().allocate())
        }
    }

    @Test
    fun `공유 메모리 - allocator 가 atomic 이라고 해도 원자 불가 페이지는 거부`() {
        assumeJdk22()
        if (ArrayPage.ATOMICS) return
        var handOut = 0
        val lying = object : PageAllocator {
            override fun allocate(): Page = if (handOut++ < 4) SegmentPage.heap().allocate() else ArrayPage.allocator().allocate()
            override fun atomic() = true
        }
        val m = PagedMemory(lim(), lying)                       // 처음 4장은 진짜 원자 페이지
        assertEquals(-1, m.grow(1), "grow 가 원자 불가 페이지를 받으면 실패")
        assertEquals(4, m.pages())
        assertFailsWith<WasmRuntimeException> { m.read(4 * 65536) }
        handOut = 4
        assertFailsWith<UnsupportedOperationException> { PagedMemory(MemoryLimits(5, 64, true), lying) }
    }

    @Test
    fun `fill 0 아닌 값 - 페이지마다 배열을 새로 만들지 않는다`() {
        val tmx = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        for (a in listOf(BufferPage.direct(), HeapPages.heap())) {
            val m = PagedMemory(MemoryLimits(64, 64, true), a)
            m.fill(0x5A, 0, 64 * 65536)                                    // 워밍업
            val tid = Thread.currentThread().threadId()
            val before = tmx.getThreadAllocatedBytes(tid)
            m.fill(0xFF.toByte(), 3, 64 * 65536 - 5)                        // 4MiB, 양 끝 정렬 안 됨
            val allocated = tmx.getThreadAllocatedBytes(tid) - before
            assertTrue(allocated < 16 * 1024, "$a: fill 4MiB 가 ${allocated}B 할당")
            assertEquals(0x5A.toByte(), m.read(2)); assertEquals(0xFF.toByte(), m.read(3))
            assertEquals(0xFF.toByte(), m.read(64 * 65536 - 6)); assertEquals(0x5A.toByte(), m.read(64 * 65536 - 5))
        }
    }

    @Test
    fun `BufferPage - 8바이트 정렬 안 된 direct 버퍼 거부`() {
        val raw = java.nio.ByteBuffer.allocateDirect(65536 + 8)
        assertFailsWith<IllegalArgumentException> { BufferPage(raw.slice(1, 65536)) }
        BufferPage(raw.slice(8, 65536))
    }

    @Test
    fun `grow 중 페이지 할당 실패 - 예외 대신 -1, 크기 그대로`() {
        var n = 0
        val flaky = object : PageAllocator {
            override fun allocate(): Page = if (n++ == 5) throw OutOfMemoryError("Direct buffer memory") else BufferPage.direct().allocate()
            override fun atomic() = true
        }
        val m = PagedMemory(lim(), flaky)          // 0..3
        assertEquals(-1, m.grow(3))                 // 4 성공, 5 실패
        assertEquals(4, m.pages())
        assertFailsWith<WasmRuntimeException> { m.read(4 * 65536) }
        assertEquals(4, m.grow(1))                  // 다음 grow 는 정상
        assertEquals(5, m.pages())
    }

    @Test
    fun `SegmentPage - 크기·정렬 위반 거부`() {
        assumeJdk22()
        assertFailsWith<IllegalArgumentException> { SegmentPage(java.lang.foreign.MemorySegment.ofArray(ByteArray(65536))) }
        assertFailsWith<IllegalArgumentException> { SegmentPage(java.lang.foreign.MemorySegment.ofArray(LongArray(10))) }
        SegmentPage(java.lang.foreign.MemorySegment.ofArray(LongArray(8192)))
    }

    @Test
    fun `DIRECT_BUFFER·HEAP 로 실제 DB - 동시 쓰기 4 스레드 후 무결성`() {
        realDb(LinearMemory.DIRECT_BUFFER)
        realDb(LinearMemory.HEAP)
    }

    private fun realDb(kind: LinearMemory) {
        SqliteDataSource(java.nio.file.Files.createTempDirectory("pm"), "d.db", SqliteOptions(linearMemory = kind)).use { ds ->
            ds.getConnection().use { it.execute("CREATE TABLE t(k INTEGER, v TEXT)") }
            (0 until 4).map { w ->
                thread {
                    ds.getConnection().use { c ->
                        c.execute("PRAGMA busy_timeout=5000")
                        repeat(200) { i -> c.execute("INSERT INTO t VALUES (?, ?)", w * 1000 + i, "v".repeat(100 + i)) }
                    }
                }
            }.forEach { it.join() }
            ds.getConnection().use { c ->
                assertEquals(800L, c.queryLong("SELECT count(DISTINCT k) FROM t"))
                c.execute("CREATE INDEX ix ON t(v)")
                assertEquals("ok", c.queryText("PRAGMA integrity_check"))
            }
        }
    }

    /** §39 SegmentPage(FFM) 는 jar 의 versions/22 에만 있다 — Java 21 실행(test21)에선 건너뜀. */
    private fun assumeJdk22() = org.junit.jupiter.api.Assumptions.assumeTrue(Runtime.version().feature() >= 22, "Java 22+ 전용 (SegmentPage)")
}

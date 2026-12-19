package org.example.sqlite.core

import run.endive.runtime.ByteBufferMemory
import run.endive.runtime.Memory
import run.endive.wasm.types.MemoryLimits
import java.nio.file.Files
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import run.endive.runtime.WasmRuntimeException

/** §25/§29 linear memory (NioBufferMemory, SegmentMemory) — 병렬 벌크 접근, 좁은 원자 연산, 실제 DB 실행. */
class NioBufferMemoryTest {
    private fun lim() = MemoryLimits(4, 64, true)

    /** 8 스레드가 **같은 페이지**의 서로 다른 구간에 벌크 쓰기·읽기를 반복 — 엇갈린 바이트 수. */
    private fun bulkRace(m: Memory, rounds: Int = 20_000): Int {
        val threads = 8; val len = 64
        val bar = CyclicBarrier(threads)
        val bad = java.util.concurrent.atomic.AtomicInteger()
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
        // 마지막 상태도 확인: 각 구간은 자기 값이어야
        for (t in 0 until threads) {
            val got = m.readBytes(1024 + t * len, len)
            if (got.any { it != (t + 1).toByte() }) bad.incrementAndGet()
        }
        return bad.get()
    }

    @Test
    fun `병렬 벌크 접근 - endive ByteBufferMemory 는 섞이고 NioBufferMemory·SegmentMemory 는 정확`() {
        val endiveBuf = bulkRace(ByteBufferMemory(lim()))
        val nio = bulkRace(NioBufferMemory(lim()))
        val seg = bulkRace(SegmentMemory(lim()))
        println("[bulk-race] 엇갈림 — endive ByteBufferMemory=$endiveBuf NioBufferMemory=$nio SegmentMemory=$seg")
        assertEquals(0, nio)
        assertEquals(0, seg)
    }

    @Test
    fun `좁은 원자 연산과 int 원자 연산이 서로 이웃 바이트를 깨지 않는다`() {
        narrowAtomics(NioBufferMemory(lim()))
        narrowAtomics(SegmentMemory(lim()))
    }

    @Test
    fun `SegmentMemory - 어긋난 원자 연산과 경계 밖 접근은 wasm trap, 페이지 경계 걸친 일반 접근은 LE`() {
        for (m in listOf<Memory>(SegmentMemory(lim()), NioBufferMemory(lim()))) {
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
            m.atomicWriteInt(16, -2)
            assertEquals(-2, m.readInt(16))
            assertEquals(4, m.grow(2)); assertEquals(6, m.pages())
            m.fill(7, 65536 * 4 + 10, 65536 * 6)
            assertEquals(7.toByte(), m.read(65536 * 6 - 1))
            assertEquals(0.toByte(), m.read(65536 * 4 + 9))
        }
    }

    private fun narrowAtomics(m: Memory) {
        val n = 100_000
        // 같은 int 워드 안 byte 0, byte 1, short(2..3) 을 서로 다른 스레드가 증가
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
        // 겹치는 copy (뒤로, 페이지 경계 걸침)
        val src = ByteArray(70_000) { (it % 251).toByte() }
        m.write(10, src, 0, src.size)
        m.copy(110, 10, src.size)
        assertEquals(src.toList(), m.readBytes(110, src.size).toList())
    }

    @Test
    fun `DIRECT_BUFFER·HEAP 로 실제 DB - 동시 쓰기 4 스레드 후 무결성`() {
        realDb(LinearMemory.DIRECT_BUFFER)
        realDb(LinearMemory.HEAP)
    }

    @Test
    fun `SegmentMemory C 문자열 - 페이지 안·페이지 걸침·메모리 끝·charset·endive 기본과 같은 결과`() {
        val m = SegmentMemory(lim())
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
        // 0 바이트 하나 기준 — UTF-16 도 endive 와 같은 의미 (세그먼트 경로를 타지 않음)
        m.write(500, byteArrayOf(0x41, 0, 0x42, 0, 0, 0), 0, 6)
        assertEquals(dflt.readCString(500, Charsets.UTF_16LE), m.readCString(500, Charsets.UTF_16LE))
        // NUL 없이 메모리 끝 → trap
        m.fill(1, 4 * 65536 - 16, 4 * 65536)
        assertFailsWith<WasmRuntimeException> { m.readCString(4 * 65536 - 16) }
        assertFailsWith<WasmRuntimeException> { m.readCString(4 * 65536) }
        // 쓰기: setString 경로(페이지 안), 페이지 걸침, 비 ASCII, 메모리 끝 넘침
        for ((a, s) in listOf(7000 to "plain ascii", 9000 to "한글 ✓ \uD83D\uDE00", 65536 - 3 to "spans pages", 0 to "")) {
            m.writeCString(a, s)
            assertEquals(s, m.readCString(a), "writeCString @$a")
            assertEquals(0.toByte(), m.read(a + s.toByteArray().size), "NUL @$a")
        }
        assertFailsWith<WasmRuntimeException> { m.writeCString(4 * 65536 - 3, "abc") }
    }

    @Test
    fun `NioBufferMemory HEAP 페이지 - 원자 미지원 JVM 에선 공유 거부, 비공유는 일반 접근으로 동작`() {
        println("[NioBufferMemory] ${NioBufferMemory.capabilities()}")
        val nonShared = NioBufferMemory(MemoryLimits(4, 64, false), NioBufferMemory.Pages.HEAP)
        assertEquals(7, nonShared.atomicAddInt(8, 3).let { nonShared.atomicAddInt(8, 4) + 4 })
        assertEquals(2.toByte(), nonShared.atomicCmpxchgByte(9, 0, 2).let { nonShared.atomicReadByte(9) })
        assertEquals(0x207L, nonShared.atomicReadLong(8))
        assertFailsWith<WasmRuntimeException> { nonShared.atomicAddInt(10, 1) }
        if (NioBufferMemory.HEAP_ATOMICS) {
            val shared = NioBufferMemory(lim(), NioBufferMemory.Pages.HEAP)
            assertEquals(0, bulkRace(shared))
            narrowAtomics(shared)
        } else {
            assertFailsWith<UnsupportedOperationException> { NioBufferMemory(lim(), NioBufferMemory.Pages.HEAP) }
        }
    }

    private fun realDb(kind: LinearMemory) {
        SqliteDataSource(Files.createTempDirectory("dbm"), "d.db", SqliteOptions(linearMemory = kind)).use { ds ->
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
                c.execute("CREATE INDEX ix ON t(v)")   // 정렬 (sorter)
                assertEquals("ok", c.queryText("PRAGMA integrity_check"))
            }
        }
    }
}

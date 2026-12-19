package org.example.sqlite.core

import run.endive.runtime.ByteArrayMemory
import run.endive.runtime.ByteBufferMemory
import run.endive.runtime.Memory
import run.endive.wasm.types.MemoryLimits
import java.nio.file.Files
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

/** §25 DirectBufferMemory — 병렬 벌크 접근, 좁은 원자 연산, 실제 DB 실행. */
class DirectBufferMemoryTest {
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
    fun `병렬 벌크 접근 - endive ByteBufferMemory 는 섞이고 DirectBufferMemory·ByteArrayMemory 는 정확`() {
        val endiveBuf = bulkRace(ByteBufferMemory(lim()))
        val direct = bulkRace(DirectBufferMemory(lim()))
        val array = bulkRace(ByteArrayMemory(lim()))
        val heap = bulkRace(HeapMemory(lim()))
        println("[bulk-race] 엇갈림 — endive ByteBufferMemory=$endiveBuf DirectBufferMemory=$direct ByteArrayMemory=$array HeapMemory=$heap")
        assertEquals(0, direct)
        assertEquals(0, heap)
        assertEquals(0, array)
    }

    @Test
    fun `좁은 원자 연산과 int 원자 연산이 서로 이웃 바이트를 깨지 않는다`() {
        narrowAtomics(DirectBufferMemory(lim()))
        narrowAtomics(HeapMemory(lim()))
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
    fun `DirectBufferMemory·HeapMemory 로 실제 DB - 동시 쓰기 4 스레드 후 무결성`() {
        realDb(LinearMemory.DIRECT_BUFFER)
        realDb(LinearMemory.HEAP)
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

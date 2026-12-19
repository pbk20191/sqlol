package org.example.sqlite.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import run.endive.runtime.ByteArrayMemory
import run.endive.runtime.Memory
import run.endive.wasm.types.MemoryLimits
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import kotlin.test.Test

/**
 * §25 ByteArrayMemory vs DirectBufferMemory — 극한 부하 비교. `-Dsqlol.bench=true -Dsqlol.benchHeap=2g`.
 * 지표: 시간, GC 누적 시간·횟수, 힙/힙 밖(direct) 사용량, linear memory 크기.
 */
class MemoryBackendBenchTest {
    /** `-Dsqlol.mems=HEAP,DIRECT_BUFFER` 로 고를 수 있다 (기본 전부). */
    private val kinds: List<LinearMemory> =
        System.getProperty("sqlol.mems")?.split(',')?.map { LinearMemory.valueOf(it.trim()) } ?: LinearMemory.entries

    private val direct = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java).first { it.name == "direct" }
    private fun gc() = ManagementFactory.getGarbageCollectorMXBeans().let { b -> b.sumOf { it.collectionTime } to b.sumOf { it.collectionCount } }
    private fun heapMiB(): Long { val r = Runtime.getRuntime(); return (r.totalMemory() - r.freeMemory()) shr 20 }

    private inline fun measure(tag: String, body: () -> String) {
        System.gc(); Thread.sleep(200)
        val (gt0, gc0) = gc(); val d0 = direct.memoryUsed
        val t0 = System.nanoTime()
        val extra = body()
        val ms = (System.nanoTime() - t0) / 1e6
        val (gt1, gc1) = gc()
        println("[mem $tag] ${"%.0f".format(ms)}ms, GC ${gt1 - gt0}ms/${gc1 - gc0}회, 힙(끝) ${heapMiB()}MiB, direct +${(direct.memoryUsed - d0) shr 20}MiB. $extra")
    }

    private fun seed(ds: SqliteDataSource, rows: Int) = ds.getConnection().use { c ->
        c.execute("CREATE TABLE t(k INTEGER PRIMARY KEY, g INTEGER, v TEXT)")
        c.execute("BEGIN")
        c.execute("WITH RECURSIVE s(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM s WHERE i < $rows) " +
            "INSERT INTO t SELECT i, i % 97, printf('%08d-%s', (i * 7919) % $rows, hex(randomblob(40))) FROM s")
        c.execute("COMMIT")
    }

    /** C 개 커넥션(플랫폼 스레드)이 동시에 큰 스캔 + 정렬 + GROUP BY 를 반복. */
    private fun concurrent(kind: LinearMemory, conns: Int, rounds: Int) {
        SqliteDataSource(Files.createTempDirectory("mb"), "m.db", SqliteOptions(linearMemory = kind)).use { ds ->
            seed(ds, 100_000)
            val cs = (1..conns).map { ds.getConnection() }
            measure("$kind C=$conns") {
                val bar = CyclicBarrier(conns)
                cs.map { c -> thread {
                    bar.await()
                    repeat(rounds) {
                        c.queryLong("SELECT count(*) FROM t WHERE v LIKE '%AB%'")
                        c.queryLong("SELECT k FROM t ORDER BY v DESC LIMIT 1 OFFSET 500")      // 10만 행 정렬
                        c.queryLong("SELECT count(*) FROM (SELECT g, group_concat(v) FROM t GROUP BY g)")
                    }
                } }.forEach { it.join() }
                "linear ${ds.rt.mem.pages() / 16}MiB, 쿼리 ${conns * rounds * 3}건"
            }
            cs.forEach { it.close() }
        }
    }

    @Test
    fun `동시 커넥션 24·64 - 스캔·정렬·그룹`() {
        assumeTrue(System.getProperty("sqlol.bench") == "true")
        for (kind in kinds) concurrent(kind, 8, 2)   // 워밍업
        for (c in listOf(24, 64)) for (kind in kinds) concurrent(kind, c, 3)
    }

    /** memory.grow 가 잦은 부하 — 큰 메모리 정렬(temp_store=MEMORY, 캐시 크게)로 linear memory 를 수백 MiB 까지 키운다. */
    @Test
    fun `grow 많은 부하 - 큰 인메모리 정렬`() {
        assumeTrue(System.getProperty("sqlol.bench") == "true")
        for (kind in kinds + kinds) {
            SqliteDataSource(Files.createTempDirectory("mg"), "g.db", SqliteOptions(linearMemory = kind, jvmPageCache = false)).use { ds ->
                seed(ds, 300_000)
                ds.getConnection().use { c ->
                    c.execute("PRAGMA cache_size=-400000"); c.execute("PRAGMA temp_store=MEMORY")
                    val p0 = ds.rt.mem.pages()
                    measure("$kind grow") {
                        c.queryLong("SELECT count(*) FROM (SELECT v, k FROM t ORDER BY v, k)")
                        c.queryLong("SELECT count(*) FROM (SELECT DISTINCT v || k FROM t)")
                        "linear ${p0 / 16}→${ds.rt.mem.pages() / 16}MiB"
                    }
                }
            }
        }
    }

    /** 메모리 연산만 — 순차 int 읽기/쓰기, 4KiB 벌크, 8 스레드 경합 원자 증가, grow 1페이지씩 4096회. */
    @Test
    fun `메모리 연산 마이크로`() {
        assumeTrue(System.getProperty("sqlol.bench") == "true")
        val impls: List<Pair<String, () -> Memory>> = listOf(
            "BYTE_ARRAY" to { ByteArrayMemory(MemoryLimits(256, 8192, true)) },
            "DIRECT_BUFFER" to { DirectBufferMemory(MemoryLimits(256, 8192, true)) },
            "HEAP" to { HeapMemory(MemoryLimits(256, 8192, true)) },
        )
        repeat(2) { pass ->
            for ((name, mk) in impls) {
                val m = mk(); val n = 256 * 65536
                var t = System.nanoTime(); var s = 0L
                repeat(4) { var a = 0; while (a < n) { m.writeI32(a, a); a += 4 } }
                repeat(4) { var a = 0; while (a < n) { s += m.readInt(a); a += 4 } }
                val seqMs = (System.nanoTime() - t) / 1e6
                val buf = ByteArray(4096)
                t = System.nanoTime()
                repeat(16) { var a = 0; while (a + 4096 <= n) { m.write(a, buf, 0, 4096); m.readBytes(a, 4096); a += 4096 } }
                val bulkMs = (System.nanoTime() - t) / 1e6
                t = System.nanoTime()
                (0 until 8).map { i -> thread { repeat(1_000_000) { m.atomicAddInt(64 + (i and 1) * 4, 1) } } }.forEach { it.join() }
                val atomMs = (System.nanoTime() - t) / 1e6
                t = System.nanoTime()
                val g = mk(); repeat(4096) { g.grow(1) }
                val growMs = (System.nanoTime() - t) / 1e6
                if (pass == 1) println("[mem micro $name] 순차 int 16MiB×8: ${"%.0f".format(seqMs)}ms, 4KiB 벌크 쓰기+읽기 256MiB×2: ${"%.0f".format(bulkMs)}ms, " +
                    "원자 증가 8M(경합): ${"%.0f".format(atomMs)}ms, grow 4096페이지: ${"%.0f".format(growMs)}ms (chk $s)")
            }
        }
    }
}

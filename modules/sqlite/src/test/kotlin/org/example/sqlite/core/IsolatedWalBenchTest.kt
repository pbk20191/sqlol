package org.example.sqlite.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * §21 측정: 공유 메모리 기본 모드 vs 커넥션별 메모리 모드. 같은 워커 실행 경로·같은 busy_timeout·같은 재시도.
 * `-Dsqlol.bench=true` 일 때만.
 */
class IsolatedWalBenchTest {

    private interface Conn : AutoCloseable {
        fun exec(sql: String): Int
        fun execRetry(sql: String): Int
        fun queryLong(sql: String): Long
    }

    private companion object {
        /** §25/§26 비교용: `-Dsqlol.mem=BYTE_ARRAY|DIRECT_BUFFER|HEAP` (기본 DIRECT_BUFFER, 두 모드 모두에 적용). */
        val benchMem: LinearMemory = System.getProperty("sqlol.mem")?.let { LinearMemory.valueOf(it) } ?: LinearMemory.DIRECT_BUFFER
    }

    private interface Mode : AutoCloseable {
        val name: String
        fun connect(): Conn
        fun memoryBytes(conns: List<Conn>): Long
        fun stats(): String = ""
    }

    private class SharedMode(dir: java.nio.file.Path) : Mode {
        override val name = "공유"
        private val h = SqliteDataSource.openRuntimeHandle(dir, "b.db", linearMemory = benchMem)
        override fun connect(): Conn {
            val w = h.rt.newWorker(h.guestPath)
            return object : Conn {
                override fun exec(sql: String) = w.run { it.exec(sql) }
                override fun execRetry(sql: String) = retryExec(30_000) { w.run { s ->
                    s.exec(sql).also { if (it and 0xff in TRANSIENT) s.exec("ROLLBACK") }
                } }
                override fun queryLong(sql: String) = w.run(sql, isQuery = true).also { check(it.rc == 0) }.long
                override fun close() = w.stop()
            }
        }
        override fun memoryBytes(conns: List<Conn>) = h.rt.mem.pages().toLong() * 65536
        override fun close() = h.close()
    }

    private class IsoMode(dir: java.nio.file.Path) : Mode {
        override val name = "커넥션별"
        val g = IsolatedWalGroup(dir, "b.db", linearMemory = benchMem)
        private val byConn = HashMap<Conn, IsolatedWalGroup.Connection>()
        override fun connect(): Conn {
            val c = g.connect()
            val conn = object : Conn {
                override fun exec(sql: String) = c.exec(sql)
                override fun execRetry(sql: String) = c.execRetry(sql)
                override fun queryLong(sql: String) = c.queryLong(sql)
                override fun close() { c.close(); byConn.remove(this) }   // 닫은 커넥션을 붙잡지 않는다 (회수 측정)
            }
            byConn[conn] = c
            return conn
        }
        override fun memoryBytes(conns: List<Conn>) = conns.sumOf { byConn[it]!!.linearMemoryBytes() }
        fun reset() { with(g.shared.hub) { listOf(syncs, skipped, syncNanos, holdNanos, bytesPushed, bytesPulled).forEach { it.set(0) } } }
        override fun stats(): String = with(g.shared.hub) {
            val n = syncs.get()
            "sync ${n}회(건너뜀 ${skipped.get()}), 락 안 평균 ${holdNanos.get() / maxOf(1, n) / 1000}µs, " +
                "대기 포함 평균 ${syncNanos.get() / maxOf(1, n) / 1000}µs, 합계 락 안 ${holdNanos.get() / 1_000_000}ms / 대기 포함 ${syncNanos.get() / 1_000_000}ms, " +
                "밀기 ${bytesPushed.get() / 1024}KiB 당기기 ${bytesPulled.get() / 1024}KiB"
        }
        override fun close() = g.close()
    }

    private fun heapUsed(): Long {
        repeat(3) { System.gc(); Thread.sleep(50) }
        return ManagementFactory.getMemoryMXBean().heapMemoryUsage.used
    }

    private fun run(mode: Mode, writers: Int, perWriter: Int, readers: Int): String {
        val all = ArrayList<Conn>()
        val heap0 = heapUsed()
        val wc = (1..writers).map { mode.connect().also { all += it } }
        val rc = (1..readers).map { mode.connect().also { all += it } }
        val heap1 = heapUsed()
        val c0 = wc.first()
        c0.execRetry("CREATE TABLE IF NOT EXISTS t(id INTEGER PRIMARY KEY, w INTEGER, k INTEGER, pad TEXT)")
        c0.execRetry("DELETE FROM t")
        (mode as? IsoMode)?.reset()
        val stop = AtomicBoolean(false)
        val reads = AtomicLong()
        val start = CountDownLatch(1)
        val pool = Executors.newCachedThreadPool()   // 플랫폼 스레드: wasm 안 스핀이 VT 캐리어를 붙잡아 writer 가 굶는 것 방지 (§21)
        val wf = wc.mapIndexed { wi, c -> pool.submit {
            start.await()
            for (k in 0 until perWriter) {
                val r = c.execRetry("BEGIN IMMEDIATE; INSERT INTO t(w,k,pad) VALUES ($wi,$k,printf('%.200c','x')); COMMIT")
                check(r == 0) { "${mode.name} writer $wi k=$k rc=$r" }
            }
        } }
        val rf = rc.mapIndexed { ri, c -> pool.submit {
            start.await()
            var i = 0L
            while (!stop.get()) {
                c.queryLong("SELECT pad IS NULL FROM t WHERE id = ${1 + (i++ * 7919 + ri) % maxOf(1, writers * perWriter)}")
                reads.incrementAndGet()
            }
        } }
        val t0 = System.nanoTime()
        start.countDown()
        wf.forEach { it.get() }
        val ms = (System.nanoTime() - t0) / 1e6
        stop.set(true); rf.forEach { it.get() }
        pool.close()
        assertEquals((writers * perWriter).toLong(), c0.queryLong("SELECT count(*) FROM t"))
        val mem = mode.memoryBytes(all)
        val line = "[bench ${mode.name}] ${writers}w×$perWriter + ${readers}r: ${"%.0f".format(ms)}ms, " +
            "쓰기 ${"%.0f".format(writers * perWriter / (ms / 1000))}tx/s, 읽기 ${"%.0f".format(reads.get() / (ms / 1000))}q/s, " +
            "선형 메모리 ${mem / 1024 / 1024}MiB, 커넥션 연 뒤 힙 +${(heap1 - heap0) / 1024 / 1024}MiB. ${mode.stats()}"
        all.forEach { it.close() }
        return line
    }

    @Test
    fun `공유 메모리 vs 커넥션별 메모리 - 동시 처리량과 동기화 비용`() {
        assumeTrue(java.lang.Boolean.getBoolean("sqlol.bench"))
        val shapes = listOf(Triple(1, 2000, 0), Triple(0, 0, 0), Triple(4, 500, 4), Triple(1, 1000, 8))
        for ((w, n, r) in shapes) {
            if (w == 0) {   // 읽기 전용 단일 커넥션: 점 조회 2만 번
                for (mk in listOf<(java.nio.file.Path) -> Mode>({ SharedMode(it) }, { IsoMode(it) })) {
                    mk(Files.createTempDirectory("isob")).use { m ->
                        val c = m.connect()
                        c.execRetry("CREATE TABLE t(id INTEGER PRIMARY KEY, pad TEXT)")
                        c.execRetry("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<5000) INSERT INTO t SELECT i, printf('%.200c','x') FROM r")
                        (m as? IsoMode)?.reset()
                        repeat(2000) { c.queryLong("SELECT length(pad) FROM t WHERE id=${1 + it % 5000}") }
                        val t0 = System.nanoTime()
                        repeat(20000) { c.queryLong("SELECT length(pad) FROM t WHERE id=${1 + it % 5000}") }
                        val us = (System.nanoTime() - t0) / 1e3 / 20000
                        println("[bench ${m.name}] 단일 커넥션 점 조회: ${"%.1f".format(us)}µs/건. ${m.stats()}")
                        c.close()
                    }
                }
                continue
            }
            for (mk in listOf<(java.nio.file.Path) -> Mode>({ SharedMode(it) }, { IsoMode(it) }, { SharedMode(it) }, { IsoMode(it) })) {
                mk(Files.createTempDirectory("isob")).use { m -> println(run(m, w, n, r)) }
            }
        }
    }

    private fun useBig(m: Mode, keep: Conn): Pair<Long, Long> {
        val big = m.connect()
        big.exec("PRAGMA cache_size=-65536")   // 64MiB 페이지 캐시 + 큰 정렬 → 선형 메모리가 커진다
        big.queryLong("SELECT count(*) FROM (SELECT x, pad FROM t ORDER BY x, pad)")
        big.queryLong("SELECT sum(length(pad)) FROM t")
        val r = m.memoryBytes(listOf(keep, big)) to heapUsed()
        big.close()
        return r
    }

    @Test
    fun `메모리 회수 - 큰 정렬 뒤 커넥션을 닫으면 선형 메모리가 JVM 으로 돌아오나`() {
        assumeTrue(java.lang.Boolean.getBoolean("sqlol.bench"))
        for (mk in listOf<(java.nio.file.Path) -> Mode>({ SharedMode(it) }, { IsoMode(it) })) {
            mk(Files.createTempDirectory("isor")).use { m ->
                val keep = m.connect()
                keep.execRetry("CREATE TABLE t(x, pad)")
                keep.execRetry("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<200000) INSERT INTO t SELECT (i*7919)%200003, printf('%.100c','x') FROM r")
                val h0 = heapUsed(); val l0 = m.memoryBytes(listOf(keep))
                // 큰 커넥션은 함수 안에서만 참조한다 (지역 변수가 프레임에 남아 닫은 메모리를 붙잡지 않게)
                val (lPeak, hPeak) = useBig(m, keep)
                val l1 = m.memoryBytes(listOf(keep)); val h1 = heapUsed()
                val dpool = ManagementFactory.getPlatformMXBeans(java.lang.management.BufferPoolMXBean::class.java).first { it.name == "direct" }
                println("[bench ${m.name} $benchMem] 회수: 선형 메모리 ${l0 shr 20}→${lPeak shr 20}→${l1 shr 20}MiB, 힙 ${h0 shr 20}→${hPeak shr 20}→${h1 shr 20}MiB, direct 지금 ${dpool.memoryUsed shr 20}MiB (큰 커넥션 연 뒤→닫은 뒤)")
                keep.close()
            }
        }
    }

    @Test
    fun `커넥션별 모드 가상 스레드 4r+4w - 양보 N 별 writer 진행`() {
        assumeTrue(java.lang.Boolean.getBoolean("sqlol.bench"))
        for (n in listOf(0, 10_000, 1000, 100)) {
            IsolatedWalGroup(Files.createTempDirectory("isvt"), "v.db", yieldEveryOps = n).use { g ->
                g.connect().use { it.exec("CREATE TABLE t(id INTEGER PRIMARY KEY, w INTEGER, k INTEGER, pad TEXT)") }
                val wc = (1..4).map { g.connect() }; val rc = (1..4).map { g.connect() }
                val stop = AtomicBoolean(false); val wrote = AtomicLong(); val reads = AtomicLong()
                val pool = Executors.newVirtualThreadPerTaskExecutor()
                val t0 = System.nanoTime()
                val wf = wc.mapIndexed { wi, c -> pool.submit { repeat(300) { k ->
                    check(c.execRetry("BEGIN IMMEDIATE; INSERT INTO t(w,k,pad) VALUES ($wi,$k,printf('%.200c','x')); COMMIT") == 0)
                    wrote.incrementAndGet() } } }
                val rf = rc.map { c -> pool.submit { while (!stop.get()) {
                    c.queryLong("SELECT count(*) FROM (SELECT DISTINCT w, k FROM t)"); reads.incrementAndGet() } } }
                var doneMs = -1.0
                while (System.nanoTime() - t0 < 30_000_000_000L) {
                    if (wf.all { it.isDone }) { doneMs = (System.nanoTime() - t0) / 1e6; break }
                    Thread.sleep(10)
                }
                val wroteAt = wrote.get(); val secs = (System.nanoTime() - t0) / 1e9; val readsAt = reads.get()
                stop.set(true)
                wf.forEach { runCatching { it.get(120, java.util.concurrent.TimeUnit.SECONDS) } }
                rf.forEach { it.get(120, java.util.concurrent.TimeUnit.SECONDS) }
                pool.close()
                val yields = (wc + rc).sumOf { it.rt.vtYields.sum() }
                println("[iso-vt N=$n] " + (if (doneMs >= 0) "writer 1200건 ${"%.0f".format(doneMs)}ms" else "writer 30초 안에 못 끝냄 ($wroteAt/1200)") +
                    ", 읽기 ${"%.0f".format(readsAt / secs)}q/s, 양보 ${yields}회")
                (wc + rc).forEach { it.close() }
            }
        }
    }
}

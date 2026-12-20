package org.example.sqlite.core

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** §21 시제품: 커넥션마다 자기 선형 메모리, wal-index 는 JVM 원본 + 사본 동기화. */
class IsolatedWalTest {

    @Test
    fun `커넥션별 메모리 - 한 쪽이 쓴 커밋을 다른 쪽이 본다`() {
        val dir = Files.createTempDirectory("isowal")
        IsolatedWalGroup(dir, "a.db").use { g ->
            g.connect().use { a ->
                g.connect().use { b ->
                    assertEquals("wal", a.queryText("PRAGMA journal_mode"))
                    assertEquals(0, a.exec("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)"))
                    assertEquals(0, a.exec("INSERT INTO t(v) VALUES ('x'),('y')"))
                    assertEquals(2L, b.queryLong("SELECT count(*) FROM t"))
                    assertEquals(0, b.exec("INSERT INTO t(v) VALUES ('z')"))
                    assertEquals(3L, a.queryLong("SELECT count(*) FROM t"))
                    assertTrue(a.rt.mem !== b.rt.mem, "메모리가 커넥션마다 따로")
                    // 읽기 스냅샷: a 가 트랜잭션을 연 동안 b 의 커밋은 a 에게 안 보인다
                    assertEquals(0, a.exec("BEGIN"))
                    assertEquals(3L, a.queryLong("SELECT count(*) FROM t"))
                    assertEquals(0, b.exec("INSERT INTO t(v) VALUES ('w')"))
                    assertEquals(3L, a.queryLong("SELECT count(*) FROM t"))
                    assertEquals(0, a.exec("COMMIT"))
                    assertEquals(4L, a.queryLong("SELECT count(*) FROM t"))
                }
            }
        }
    }

    @Test
    fun `동시 writer 와 reader - 유실 없음, 읽기는 단조 증가, 무결성`() {
        val writers = 4; val perWriter = 300; val readers = 4
        val dir = Files.createTempDirectory("isowal")
        IsolatedWalGroup(dir, "c.db").use { g ->
            g.connect().use { it.exec("CREATE TABLE t(id INTEGER PRIMARY KEY, w INTEGER, k INTEGER, pad TEXT)") }
            val wc = (1..writers).map { g.connect() }
            val rc = (1..readers).map { g.connect() }
            val stop = AtomicBoolean(false)
            val err = AtomicReference<Throwable?>()
            val reads = AtomicLong()
            val start = CountDownLatch(1)
            val pool = Executors.newCachedThreadPool()   // 플랫폼 스레드: wasm 안 스핀이 VT 캐리어를 붙잡아 writer 가 굶는 것 방지 (§21)
            val wf = wc.mapIndexed { wi, c ->
                pool.submit {
                    start.await()
                    for (k in 0 until perWriter) {
                        val r = c.execRetry("BEGIN IMMEDIATE; INSERT INTO t(w,k,pad) VALUES ($wi,$k,printf('%.200c','x')); COMMIT")
                        check(r == 0) { "writer $wi k=$k rc=$r" }
                    }
                }
            }
            val rf = rc.map { c ->
                pool.submit {
                    start.await()
                    var last = 0L
                    try {
                        while (!stop.get()) {
                            val n = c.queryLong("SELECT count(*) FROM t")
                            check(n >= last) { "읽기 역행 $last -> $n" }
                            val s = c.queryLong("SELECT count(*) FROM (SELECT DISTINCT w, k FROM t)")
                            check(s >= n) { "중복 행 n=$n distinct=$s" }
                            last = n; reads.incrementAndGet()
                        }
                    } catch (t: Throwable) { err.compareAndSet(null, t) }
                }
            }
            val t0 = System.nanoTime()
            start.countDown()
            wf.forEach { it.get() }
            val ms = (System.nanoTime() - t0) / 1e6
            stop.set(true); rf.forEach { it.get() }
            pool.close()
            err.get()?.let { throw it }
            val c = wc[0]
            assertEquals((writers * perWriter).toLong(), c.queryLong("SELECT count(*) FROM t"))
            assertEquals((writers * perWriter).toLong(), c.queryLong("SELECT count(*) FROM (SELECT DISTINCT w, k FROM t)"))
            assertEquals("ok", c.queryText("PRAGMA integrity_check"))
            println("[iso] ${writers}w×$perWriter + ${readers}r: ${"%.0f".format(ms)}ms, 읽기 ${reads.get()}회, " +
                "sync ${g.shared.hub.syncs.get()}회 (건너뜀 ${g.shared.hub.skipped.get()}) 평균 ${g.shared.hub.syncNanos.get() / maxOf(1, g.shared.hub.syncs.get())}ns (락 안 ${g.shared.hub.holdNanos.get() / maxOf(1, g.shared.hub.syncs.get())}ns), " +
                "밀기 ${g.shared.hub.bytesPushed.get()}B 당기기 ${g.shared.hub.bytesPulled.get()}B, 커넥션당 메모리 ${wc.map { it.linearMemoryBytes() / 1024 }}KiB")
            (wc + rc).forEach { it.close() }
        }
    }

    @Test
    fun `체크포인트와 재오픈 - 다른 커넥션이 쓴 것도 디스크에 남는다`() {
        val dir = Files.createTempDirectory("isowal")
        IsolatedWalGroup(dir, "k.db").use { g ->
            g.connect().use { a ->
                g.connect().use { b ->
                    a.exec("CREATE TABLE t(x)")
                    repeat(50) { i -> (if (i % 2 == 0) a else b).execRetry("INSERT INTO t VALUES ($i)") }
                    assertEquals(0, b.exec("PRAGMA wal_checkpoint(TRUNCATE)"))
                    assertEquals(50L, a.queryLong("SELECT count(*) FROM t"))
                    a.exec("INSERT INTO t VALUES (99)")
                    assertEquals(51L, b.queryLong("SELECT count(*) FROM t"))
                }
            }
        }
        // 그룹을 닫고 새 그룹으로 다시 열기 (wal-index 원본은 새로 만들어진다 → WAL 복구 경로)
        IsolatedWalGroup(dir, "k.db").use { g ->
            g.connect().use { c ->
                assertEquals(51L, c.queryLong("SELECT count(*) FROM t"))
                assertEquals("ok", c.queryText("PRAGMA integrity_check"))
            }
        }
    }

    @Test
    fun `커넥션 안의 sorter 스레드도 자기 메모리로 돈다`() {
        val dir = Files.createTempDirectory("isowal")
        IsolatedWalGroup(dir, "s.db").use { g ->
            g.connect().use { c ->
                c.exec("PRAGMA threads=4")
                c.exec("CREATE TABLE t(x)")
                c.exec("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<200000) INSERT INTO t SELECT (i*7919)%200003 FROM r")
                c.exec("PRAGMA cache_size=-256")
                assertEquals(200000L, c.queryLong("SELECT count(*) FROM (SELECT x FROM t ORDER BY x)"))
                println("[iso-sort] delegated spawns=${c.rt.delegatedSpawns.get()}, mem=${c.linearMemoryBytes() / 1024}KiB")
            }
        }
    }

    @Test
    fun `커넥션별 메모리 묶음이 연 파일은 다른 DataSource 가 ATTACH 하거나 따로 열 수 없다 (§24)`() {
        val dir = Files.createTempDirectory("isoatt")
        IsolatedWalGroup(dir, "b.db").use { g ->
            g.connect().use { a -> g.connect().use { b ->   // 같은 묶음의 두 런타임은 같은 소유자라 함께 연다
                assertEquals(0, a.exec("CREATE TABLE t(x)"))
                assertEquals(0, b.exec("INSERT INTO t VALUES (1)"))
            } }
            kotlin.test.assertFailsWith<IllegalStateException> { SqliteDataSource(dir, "b.db") }
            SqliteDataSource(dir, "a.db").use { ds ->
                ds.getConnection().use { c ->
                    kotlin.test.assertFailsWith<IllegalStateException> { c.execute("ATTACH '/db/b.db' AS b") }
                }
            }
        }
        SqliteDataSource(dir, "b.db").use { ds -> ds.getConnection().use { assertEquals(1L, it.queryLong("SELECT count(*) FROM t")) } }
    }

    @Test
    fun `생성 실패해도 소유 락이 남지 않는다`() {
        val dir = Files.createTempDirectory("isowal-fail")
        val tmp = Files.createFile(dir.resolve(".tmp"))                 // 디렉터리여야 할 자리에 파일 → createDirectories 실패
        assertTrue(runCatching { IsolatedWalGroup(dir, "a.db") }.isFailure)
        Files.delete(tmp)
        IsolatedWalGroup(dir, "a.db").use { g -> g.connect().use { assertEquals("wal", it.queryText("PRAGMA journal_mode")) } }
    }
}

package org.example.sqlite.core

import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** §27 커넥션별 메모리 모드(DataSource 수준) — WAL 스트레스, 체크포인트, 크래시 복구, ATTACH, UDF/UDAF, 확장. */
class PerConnectionModeTest {
    private val opts = SqliteOptions(memoryMode = MemoryMode.default().takeIf { it.perConnection } ?: MemoryMode.PER_CONNECTION, yieldEveryOps = 1000)

    private fun SqliteConnection.retry(sql: String, vararg p: Any?) {
        repeat(200) {
            try { execute(sql, *p); return } catch (e: Exception) {
                val m = e.message.orEmpty()
                if (!m.contains("rc=5") && !m.contains("rc=6") && !m.contains("BUSY") && !m.contains("locked")) throw e
                runCatching { execute("ROLLBACK") }
                Thread.sleep(2)
            }
        }
        error("retry 고갈: $sql")
    }

    @Test
    fun `WAL 스트레스 - 쓰기 4·읽기 4·체크포인트 1 동시, 유실 없음, 읽기 단조, 무결성`() {
        val dir = Files.createTempDirectory("pcw")
        SqliteDataSource(dir, "w.db", opts).use { ds ->
            ds.getConnection().use { it.execute("CREATE TABLE t(w INTEGER, k INTEGER, pad TEXT, PRIMARY KEY(w, k))") }
            val writers = 4; val per = 300
            val stop = AtomicBoolean(false); val bad = AtomicInteger(); val ckpts = AtomicInteger()
            val go = CountDownLatch(1)
            val ws = (0 until writers).map { w -> Thread.ofVirtual().start {
                ds.getConnection().use { c ->
                    c.execute("PRAGMA busy_timeout=5000")
                    go.await()
                    for (k in 0 until per) {
                        if (k % 10 == 0) {   // 여러 행 트랜잭션도 섞는다
                            c.retry("BEGIN IMMEDIATE; INSERT INTO t VALUES ($w, $k, printf('%.300c','x')); COMMIT")
                        } else c.retry("INSERT INTO t VALUES (?, ?, printf('%.300c','y'))", w, k)
                    }
                }
            } }
            val rs = (0 until 4).map { Thread.ofVirtual().start {
                ds.getConnection().use { c ->
                    go.await(); var last = 0L
                    while (!stop.get()) {
                        val n = c.queryLong("SELECT count(*) FROM t")
                        if (n < last) bad.incrementAndGet()
                        last = n
                        // 각 writer 의 k 는 빈틈 없이 0..max 여야 (커밋 단위가 보인다)
                        val gaps = c.queryLong("SELECT count(*) FROM (SELECT w, max(k) - count(*) + 1 AS g FROM t GROUP BY w) WHERE g != 0")
                        if (gaps != 0L) bad.incrementAndGet()
                    }
                }
            } }
            val cp = Thread.ofVirtual().start {
                ds.getConnection().use { c ->
                    c.execute("PRAGMA busy_timeout=5000")
                    go.await()
                    while (!stop.get()) {
                        runCatching { c.execute("PRAGMA wal_checkpoint(PASSIVE)"); ckpts.incrementAndGet() }
                        Thread.sleep(5)
                    }
                    c.execute("PRAGMA wal_checkpoint(TRUNCATE)")
                }
            }
            go.countDown()
            ws.forEach { it.join() }
            stop.set(true); rs.forEach { it.join() }; cp.join()
            ds.getConnection().use { c ->
                assertEquals((writers * per).toLong(), c.queryLong("SELECT count(*) FROM t"))
                assertEquals("ok", c.queryText("PRAGMA integrity_check"))
            }
            assertEquals(0, bad.get(), "읽기가 뒤로 가거나 커밋 중간이 보임")
            assertTrue(ckpts.get() > 0)
            println("[pc-wal] 체크포인트 ${ckpts.get()}회")
        }
        // 닫고 다시 열기 (공유 모드로도) — 같은 파일
        SqliteDataSource(dir, "w.db").use { ds -> ds.getConnection().use { assertEquals(1200L, it.queryLong("SELECT count(*) FROM t")) } }
    }

    @Test
    fun `크래시 복구 - 체크포인트 안 한 WAL 을 그대로 복사해 열면 커밋된 것만 전부 보인다`() {
        val dir = Files.createTempDirectory("pcc")
        val crash = Files.createTempDirectory("pcc2")
        SqliteDataSource(dir, "c.db", opts).use { ds ->
            ds.getConnection().use { c ->
                c.execute("PRAGMA wal_autocheckpoint=0")
                c.execute("CREATE TABLE t(i INTEGER PRIMARY KEY, v TEXT)")
                for (i in 1..500) c.execute("INSERT INTO t(v) VALUES (?)", "v$i")
                c.execute("BEGIN")
                for (i in 1..100) c.execute("INSERT INTO t(v) VALUES ('uncommitted')")
                // 커밋 전 — 열린 커넥션이 있는 상태에서 파일만 복사 = 프로세스가 죽은 순간의 디스크
                for (n in listOf("c.db", "c.db-wal")) Files.copy(dir.resolve(n), crash.resolve(n))
                c.execute("ROLLBACK")
            }
        }
        assertTrue(Files.size(crash.resolve("c.db-wal")) > 0, "WAL 에 프레임이 있어야 (체크포인트 안 함)")
        SqliteDataSource(crash, "c.db", opts).use { ds ->
            ds.getConnection().use { c ->
                assertEquals(500L, c.queryLong("SELECT count(*) FROM t"))
                assertEquals(0L, c.queryLong("SELECT count(*) FROM t WHERE v = 'uncommitted'"))
                assertEquals("ok", c.queryText("PRAGMA integrity_check"))
            }
        }
    }

    @Test
    fun `ATTACH - 여러 커넥션이 붙인 DB 에 동시 쓰기, 다시 열어 무결성`() {
        val dirA = Files.createTempDirectory("pca"); val dirB = Files.createTempDirectory("pcb")
        val b = SqliteOptions.attachPath(dirB.resolve("b.db"))
        SqliteDataSource(dirA, "a.db", opts.copy(attachDirs = listOf(dirB))).use { ds ->
            ds.getConnection().use { c ->
                c.execute("ATTACH '$b' AS b"); c.execute("PRAGMA b.journal_mode=WAL")
                c.execute("CREATE TABLE b.t(w INTEGER, k INTEGER)"); c.execute("CREATE TABLE main.m(x)")
            }
            (0 until 4).map { w -> thread {
                ds.getConnection().use { c ->
                    c.execute("PRAGMA busy_timeout=5000")
                    c.execute("ATTACH '$b' AS b")
                    repeat(150) { k -> c.retry("BEGIN IMMEDIATE; INSERT INTO b.t VALUES ($w, $k); INSERT INTO main.m VALUES ($k); COMMIT") }
                }
            } }.forEach { it.join() }
            ds.getConnection().use { c ->
                c.execute("ATTACH '$b' AS b")
                assertEquals(600L, c.queryLong("SELECT count(*) FROM b.t"))
                assertEquals(600L, c.queryLong("SELECT count(*) FROM main.m"))
            }
        }
        SqliteDataSource(dirB, "b.db").use { ds -> ds.getConnection().use { c ->
            assertEquals(600L, c.queryLong("SELECT count(DISTINCT w * 1000 + k) FROM t"))
            assertEquals("ok", c.queryText("PRAGMA integrity_check"))
        } }
    }

    @Test
    fun `UDF·UDAF·확장 - 커넥션마다 따로 등록, 동시 사용`() {
        SqliteDataSource(Files.createTempDirectory("pcu"), "u.db", opts).use { ds ->
            ds.getConnection().use { c ->
                c.execute("CREATE TABLE s(g TEXT, v INTEGER)")
                c.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<3000) INSERT INTO s SELECT 'g' || (i % 3), i FROM r")
                c.execute("CREATE VIRTUAL TABLE f USING fts5(body)")
                c.execute("INSERT INTO f VALUES ('hello world'), ('jvm sqlite wasm'), ('hello wasm')")
                c.execute("CREATE VIRTUAL TABLE rt USING rtree(id, x0, x1)")
                c.execute("INSERT INTO rt VALUES (1, 0, 10), (2, 5, 15), (3, 20, 30)")
            }
            val errors = ConcurrentHashMap.newKeySet<String>()
            (0 until 6).map { i -> thread {
                runCatching {
                    ds.getConnection().use { c ->
                        c.createFunction("plus_i", 1) { a -> a.getLong(0) + i }
                        c.createAggregate("j_sum", 1, SqlAggregate(init = { 0L }, step = { acc, a -> acc + a.getLong(0) }, finish = { it }))
                        repeat(20) {
                            assertEquals(3000L * 3001 / 2 + 3000L * i, c.queryLong("SELECT sum(plus_i(v)) FROM s"))
                            val rows = c.query("SELECT g, j_sum(v), sum(v) FROM s GROUP BY g")
                            rows.forEach { r -> assertEquals(r.getLong(2), r.getLong(1)) }
                            assertEquals(2L, c.queryLong("SELECT count(*) FROM f WHERE f MATCH 'hello'"))
                            assertEquals(2L, c.queryLong("SELECT count(*) FROM rt WHERE x0 <= 7 AND x1 >= 7"))
                        }
                    }
                }.onFailure { errors += "$i: $it" }
            } }.forEach { it.join() }
            assertTrue(errors.isEmpty(), errors.toString())
        }
    }

    @Test
    fun `커넥션을 닫으면 그 메모리도 사라진다`() {
        SqliteDataSource(Files.createTempDirectory("pcr"), "r.db", opts).use { ds ->
            val base = ds.runtimes().size
            val cs = (1..5).map { ds.getConnection() }
            assertEquals(base + 5, ds.runtimes().size)
            cs.forEach { it.close() }
            assertEquals(base, ds.runtimes().size)
        }
    }
}

package org.example.sqlite.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

/**
 * 메모리 절약 경로 검증 — 큰 정렬의 스필이 공유 선형 메모리 대신 JVM 힙(인메모리 FS)으로 가는지.
 *
 * 같은 데이터(약 50MB, 정렬 키 200바이트 × 25만 행)를 ORDER BY 로 끝까지 읽으면서
 *  A) `PRAGMA temp_store=MEMORY` — 스필이 SQLite 메모리 저널 = 선형 메모리로 → 선형 메모리가 커진다
 *  B) [TempStore.JVM_HEAP] + cacheSize 1MiB — 스필이 JVM 힙 파일로 → 선형 메모리가 거의 그대로
 * 를 비교한다. wasm 선형 메모리는 한 번 커지면 줄지 않으므로 B 가 운영에서 상한을 예측 가능하게 만든다.
 */
class HeapTempStoreTest {

    private val rows = 250_000

    @Test
    fun `jimfs 없이 동작한다 (§40 내장 HeapFileSystem)`() {
        assertTrue(runCatching { Class.forName("com.google.common.jimfs.Jimfs") }.isFailure, "jimfs 가 클래스패스에 남아 있다")
    }

    private fun runBigSort(ds: SqliteDataSource, pragma: String?): Pair<Long, Long> {
        ds.getConnection().use { con ->
            con.execute("CREATE TABLE IF NOT EXISTS big(id INTEGER PRIMARY KEY, k TEXT)")
            con.execute("WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x < $rows) " +
                "INSERT INTO big(k) SELECT hex(randomblob(100)) FROM c")
            pragma?.let { con.execute(it) }
            val before = ds.linearMemoryBytes()
            var n = 0; var prev = ""
            con.forEachRow("SELECT k FROM big ORDER BY k") {
                val k = it.getText(0)
                check(k >= prev) { "정렬 깨짐" }
                prev = k; n++; true
            }
            assertEquals(rows, n)
            // 임시 테이블 + 인덱스도 같은 경로 (임시 DB)
            con.execute("CREATE TEMP TABLE t2 AS SELECT k FROM big")
            con.execute("CREATE INDEX temp.t2k ON t2(k)")
            assertEquals(rows.toLong(), con.queryLong("SELECT count(*) FROM t2"))
            con.execute("DROP TABLE t2")
            return before to ds.linearMemoryBytes()
        }
    }

    @Test
    fun `큰 정렬 스필 - JVM 힙 임시 저장소는 선형 메모리를 키우지 않는다`() {
        // 공유 메모리가 커지는 것을 대조군으로 재는 테스트 — 커넥션별 모드(§27)는 커넥션을 닫을 때 메모리째 사라져 해당 없음
        // 공유 linear memory 의 성장을 재는 SHARED 전용 테스트 (기본값은 §44 부터 PER_CONNECTION)
        val mib = 1024L * 1024
        val (memBefore, memAfter) = SqliteDataSource(Files.createTempDirectory("tsmem"), "a.db", SqliteOptions(memoryMode = MemoryMode.SHARED)).use { ds ->
            runBigSort(ds, "PRAGMA temp_store=MEMORY")
        }
        val (heapBefore, heapAfter) = SqliteDataSource(
            Files.createTempDirectory("tsheap"), "b.db",
            SqliteOptions(memoryMode = MemoryMode.SHARED, tempStore = TempStore.JVM_HEAP, cacheSizeKiB = 1024),
        ).use { ds ->
            ds.getConnection().use { assertEquals(0L, it.queryLong("PRAGMA temp_store")) } // 기본 = 파일 → /tmp = 힙
            runBigSort(ds, null)
        }
        println("linear memory: temp_store=MEMORY ${memBefore / mib}→${memAfter / mib} MiB, " +
            "JVM_HEAP ${heapBefore / mib}→${heapAfter / mib} MiB")
        assertTrue(memAfter - memBefore >= 32 * mib, "대조군이 커지지 않음 — 테스트 데이터가 작다")
        assertTrue(heapAfter - heapBefore <= 4 * mib, "JVM_HEAP 인데 선형 메모리가 ${(heapAfter - heapBefore) / mib}MiB 커짐")
    }

    @Test
    fun `JVM 힙 임시 저장소 - WAL 다중 커넥션 동시 정렬`() {
        SqliteDataSource(Files.createTempDirectory("tsmt"), "c.db",
            SqliteOptions(tempStore = TempStore.JVM_HEAP, cacheSizeKiB = 512)).use { ds ->
            ds.getConnection().use { con ->
                con.execute("CREATE TABLE t(k TEXT)")
                con.execute("WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x < 40000) " +
                    "INSERT INTO t SELECT hex(randomblob(64)) FROM c")
            }
            val threads = (0 until 4).map { i ->
                Thread.ofVirtual().start {
                    ds.getConnection().use { con ->
                        repeat(3) {
                            if (i == 0) con.execute("INSERT INTO t SELECT hex(randomblob(64)) FROM t LIMIT 100")
                            var prev = ""; var n = 0
                            con.forEachRow("SELECT k FROM t ORDER BY k DESC") { r ->
                                val k = r.getText(0); check(prev.isEmpty() || k <= prev); prev = k; n++; true
                            }
                            check(n >= 40000)
                        }
                    }
                }
            }
            threads.forEach { it.join() }
            ds.getConnection().use { assertEquals("ok", it.queryText("PRAGMA integrity_check")) }
        }
    }

    /** §40 SQLite 의 임시 파일 경로 전부 (정렬 보조 스레드의 PMA, 임시 테이블, 큰 인덱스 빌드, VACUUM) — 두 메모리 모드. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = MemoryMode::class, names = ["SHARED", "PER_CONNECTION"])
    fun `JVM 힙 임시 저장소 - 보조 스레드 정렬·임시 테이블·인덱스·VACUUM`(mode: MemoryMode) {
        val pool = java.util.concurrent.Executors.newCachedThreadPool()
        try {
            SqliteDataSource(Files.createTempDirectory("tsall"), "d.db",
                SqliteOptions(tempStore = TempStore.JVM_HEAP, cacheSizeKiB = 256, memoryMode = mode, guestThreads = pool)).use { ds ->
                ds.getConnection().use { c ->
                    c.execute("PRAGMA threads=4")
                    c.execute("CREATE TABLE t(a INTEGER, b TEXT)")
                    c.execute("WITH RECURSIVE r(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM r WHERE x < 60000) " +
                        "INSERT INTO t SELECT x, hex(randomblob(40)) FROM r")
                    var prev = ""; var n = 0
                    c.forEachRow("SELECT b FROM t ORDER BY b") { r -> val k = r.getText(0); check(k >= prev); prev = k; n++; true }
                    assertEquals(60000, n)
                    c.execute("CREATE TEMP TABLE tt AS SELECT a, b FROM t WHERE a % 3 = 0")
                    assertEquals(20000L, c.queryLong("SELECT count(*) FROM tt"))
                    c.execute("CREATE INDEX t_b ON t(b)")
                    c.execute("DELETE FROM t WHERE a % 2 = 0")
                    c.execute("VACUUM")
                    assertEquals(30000L, c.queryLong("SELECT count(*) FROM t"))
                    assertEquals("ok", c.queryText("PRAGMA integrity_check"))
                }
            }
        } finally { pool.shutdownNow() }
    }
}

package org.example.sqlite.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * WasmGC 브리지(`wasm-lib/gc-bridge/sqlite_gc_bridge.wat`) 검증.
 *
 *  1. 결과 행 디코드 — GC 경로([SqliteConnection.queryGc])가 기존 경로([SqliteConnection.query])와 값/타입까지 동일
 *     (i31 부호 확장, 31비트 밖 정수, 실수 비트 보존, 8바이트 정렬 안 맞는 UTF-8/BLOB, 빈 값, NULL).
 *  2. 스트리밍 — typed function ref(call_ref) 호스트 싱크로 행마다 콜백, 조기 중단.
 *  3. 자바 람다 스칼라/집계(UDAF)/윈도우 함수 — 누적기는 externref 테이블, 그룹 종료 시 해제.
 *  4. GC 연동 — 쿼리가 끝나면 누적기가 JVM GC 로 회수된다 (WeakReference 로 확인).
 *  5. WAL + 멀티스레드 — 여러 커넥션이 동시에 쓰고, 동시에 람다 UDAF/GC 쿼리를 돌린다.
 */
class WasmGcBridgeTest {

    private fun ds(name: String) = SqliteDataSource(Files.createTempDirectory("gcbridge"), name)

    @Test
    fun `GC 경로 결과 = 기존 경로 결과 (전 타입, 경계값)`() {
        ds("rows.db").use { ds ->
            ds.getConnection().use { con ->
                con.execute("CREATE TABLE t(id INTEGER PRIMARY KEY, v)")
                val longs = listOf(0L, 1L, -1L, (1L shl 30) - 1, -(1L shl 30), 1L shl 30, -(1L shl 30) - 1,
                    Int.MAX_VALUE.toLong(), Int.MIN_VALUE.toLong(), Long.MAX_VALUE, Long.MIN_VALUE)
                val doubles = listOf(0.0, -0.0, 1.5, -2.25e300, Double.MIN_VALUE, Math.PI)
                val texts = listOf("", "a", "1234567", "12345678", "123456789", "héllo — 한글 🎉", "x".repeat(1000))
                val blobs = listOf(ByteArray(0), byteArrayOf(-1), ByteArray(8) { it.toByte() },
                    ByteArray(13) { (it * 37 - 128).toByte() }, ByteArray(4096) { (it % 251).toByte() })
                (longs + doubles + texts + blobs + listOf(null)).forEach { con.execute("INSERT INTO t(v) VALUES (?)", it) }

                val sql = "SELECT id, v, typeof(v) FROM t ORDER BY id"
                val a = con.query(sql)
                val b = con.queryGc(sql)
                assertEquals(a.size, b.size)
                for (i in a.indices) {
                    for (c in 0 until 3) {
                        val x = a[i].value(c); val y = b[i].value(c)
                        if (x is ByteArray) assertArrayEquals(x, y as ByteArray, "row $i col $c")
                        else if (x is Double) assertEquals(x.toRawBits(), (y as Double).toRawBits(), "row $i col $c")
                        else assertEquals(x, y, "row $i col $c")
                    }
                }
                assertEquals(listOf("id", "v", "typeof(v)"), (0 until 3).map { b[0].columnName(it) })
                assertEquals(Long.MIN_VALUE, b[longs.size - 1].getLong(1))
                assertNull(b.last().value(1))
                // 바인딩 + 빈 결과
                assertEquals(0, con.queryGc("SELECT v FROM t WHERE id < ?", 0).size)
                assertEquals(1, con.queryGc("SELECT v FROM t WHERE v = ?", "héllo — 한글 🎉").size)
            }
        }
    }

    @Test
    fun `스트리밍 - 행마다 콜백, 조기 중단 후 커넥션 재사용`() {
        ds("stream.db").use { ds ->
            ds.getConnection().use { con ->
                con.execute("CREATE TABLE t(i INTEGER)")
                con.execute("WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x < 5000) INSERT INTO t SELECT x FROM c")
                var sum = 0L
                assertEquals(5000, con.forEachRow("SELECT i FROM t") { sum += it.getLong(0); true })
                assertEquals(5000L * 5001 / 2, sum)
                val seen = ArrayList<Long>()
                assertEquals(3, con.forEachRow("SELECT i FROM t WHERE i > ? ORDER BY i", 10) { seen += it.getLong(0); seen.size < 3 })
                assertEquals(listOf(11L, 12L, 13L), seen)
                // 중단된 stmt 가 reset 되어 다음 실행/쓰기를 막지 않는다
                con.execute("INSERT INTO t VALUES (?)", 0)
                assertEquals(5001L, con.queryLong("SELECT count(*) FROM t"))
            }
        }
    }

    @Test
    fun `람다 스칼라 함수 - 전 타입 인자, 결과 매핑, 예외는 SQL 오류`() {
        ds("scalar.db").use { ds ->
            ds.getConnection().use { con ->
                con.createFunction("j_describe", -1) { a -> (0 until a.size).joinToString(",") { a.value(it)?.javaClass?.simpleName ?: "null" } }
                assertEquals("Long,Long,Double,String,byte[],null",
                    con.queryText("SELECT j_describe(1, 9223372036854775807, 2.5, 'x', x'00ff', NULL)"))
                con.createFunction("j_rev", 1) { a -> a.getText(0)?.reversed() }
                assertEquals("글한 olleh", con.queryText("SELECT j_rev('hello 한글')"))
                con.createFunction("j_blob", 1) { a -> a.getBlob(0)!!.reversedArray() }
                assertEquals("ff0001", con.queryText("SELECT lower(hex(j_blob(x'0100ff')))"))
                con.createFunction("j_half", 1) { a -> a.getLong(0) / 2.0 }
                assertEquals("real", con.queryText("SELECT typeof(j_half(3))"))
                con.createFunction("j_null", 0) { null }
                assertEquals("null", con.queryText("SELECT typeof(j_null())"))
                con.createFunction("j_boom", 0) { error("boom from lambda") }
                val e = runCatching { con.queryLong("SELECT j_boom()") }.exceptionOrNull()
                assertTrue(e != null && e.message!!.contains("boom from lambda"), "got $e")
                // 오류 뒤에도 커넥션 정상
                assertEquals(2L, con.queryLong("SELECT 1 + 1"))
                con.dropFunction("j_rev", 1)
                assertTrue(runCatching { con.queryText("SELECT j_rev('a')") }.isFailure)
            }
        }
    }

    @Test
    fun `람다 UDAF - GROUP BY, 빈 그룹, 불변 누적기, 예외 후 누수 없음`() {
        ds("udaf.db").use { ds ->
            ds.getConnection().use { con ->
                con.execute("CREATE TABLE s(g TEXT, v INTEGER)")
                for (i in 1..300) con.execute("INSERT INTO s VALUES (?, ?)", "g${i % 3}", i)

                // 가변 누적기 (StringBuilder)
                con.createAggregate("j_concat", 1, SqlAggregate(
                    init = { StringBuilder() },
                    step = { acc, a -> acc.apply { if (isNotEmpty()) append('|'); append(a.getText(0)) } },
                    finish = { it.toString() },
                ))
                // 불변 누적기 (Pair 를 매 행 새로 반환)
                con.createAggregate("j_avg", 1, SqlAggregate<Pair<Long, Long>>(
                    init = { 0L to 0L },
                    step = { acc, a -> (acc.first + a.getLong(0)) to (acc.second + 1) },
                    finish = { if (it.second == 0L) null else it.first.toDouble() / it.second },
                ))
                val rows = con.query("SELECT g, j_avg(v), avg(v), j_concat(v) FROM s GROUP BY g ORDER BY g")
                assertEquals(3, rows.size)
                for (r in rows) {
                    assertEquals(r.getDouble(2), r.getDouble(1), 1e-12)
                    assertEquals(100, r.getText(3).split('|').size)
                }
                // 행 0개 집계 → init/finish 만 (NULL)
                assertEquals("null", con.queryText("SELECT typeof(j_avg(v)) FROM s WHERE v < 0"))
                assertEquals("", con.queryText("SELECT j_concat(v) FROM s WHERE v < 0"))

                // step 에서 예외 → SQL 오류, 누적기 슬롯 회수
                con.createAggregate("j_fail", 1, SqlAggregate<MutableList<Long>>(
                    init = { ArrayList() },
                    step = { acc, a -> acc.apply { add(a.getLong(0)); if (size == 50) error("too many") } },
                    finish = { it.size },
                ))
                val e = runCatching { con.query("SELECT g, j_fail(v) FROM s GROUP BY g") }.exceptionOrNull()
                assertTrue(e?.message?.contains("too many") == true, "got $e")
                assertEquals(0, GcBridge.totalLiveObjects(), "externref 슬롯 누수")
            }
        }
    }

    @Test
    fun `윈도우 함수 - inverse 로 슬라이딩 합`() {
        ds("window.db").use { ds ->
            ds.getConnection().use { con ->
                con.execute("CREATE TABLE w(i INTEGER)")
                for (i in 1..20) con.execute("INSERT INTO w VALUES (?)", i)
                con.createAggregate("j_wsum", 1, SqlAggregate(
                    init = { LongArray(1) },
                    step = { acc, a -> acc.apply { this[0] += a.getLong(0) } },
                    finish = { it[0] },
                    inverse = { acc, a -> acc.apply { this[0] -= a.getLong(0) } },
                ))
                val sql = "SELECT i, %s(i) OVER (ORDER BY i ROWS BETWEEN 2 PRECEDING AND 1 FOLLOWING) FROM w ORDER BY i"
                val mine = con.query(sql.format("j_wsum")).map { it.getLong(1) }
                val ref = con.query(sql.format("sum")).map { it.getLong(1) }
                assertEquals(ref, mine)
                assertEquals(0, GcBridge.totalLiveObjects())
            }
        }
    }

    /** 누적기는 externref 테이블이 쥐는 동안만 강하게 도달 가능 — 쿼리 후 JVM GC 가 회수해야 한다. */
    class Acc { var n = 0L }

    @Test
    fun `GC 연동 - 끝난 그룹의 누적기는 JVM GC 가 회수`() {
        ds("gcaware.db").use { ds ->
            ds.getConnection().use { con ->
                con.execute("CREATE TABLE s(g INTEGER, v INTEGER)")
                con.execute("WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM c WHERE x < 2000) INSERT INTO s SELECT x % 50, x FROM c")
                val refs = java.util.Collections.synchronizedList(ArrayList<WeakReference<Acc>>())
                con.createAggregate("j_cnt", 1, SqlAggregate(
                    init = { Acc().also { refs += WeakReference(it) } },
                    step = { acc, _ -> acc.apply { n++ } },
                    finish = { it.n },
                ))
                val rows = con.query("SELECT g, j_cnt(v) FROM s GROUP BY g")
                assertEquals(50, rows.size)
                assertTrue(rows.all { it.getLong(1) == 40L })
                assertEquals(50, refs.size)
                assertEquals(0, GcBridge.totalLiveObjects())
                // 브리지가 놓은 뒤엔 아무도 강참조하지 않는다 → GC 후 전부 수거
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (refs.any { it.get() != null } && System.nanoTime() < deadline) {
                    System.gc(); Thread.sleep(20)
                }
                assertTrue(refs.all { it.get() == null }, "누적기 ${refs.count { it.get() != null }}개가 GC 되지 않음")
            }
        }
    }

    @Test
    fun `WAL 멀티스레드 - 동시 쓰기 + 동시 람다 UDAF + GC 쿼리`() {
        ds("mt.db").use { ds ->
            ds.getConnection().use { con ->
                assertEquals("wal", con.queryText("PRAGMA journal_mode"))
                con.execute("CREATE TABLE e(w INTEGER, k INTEGER, v INTEGER)")
            }
            val writers = 4; val readers = 4; val perWriter = 300
            val pool = Executors.newFixedThreadPool(writers + readers)
            try {
                val ws = (0 until writers).map { w ->
                    pool.submit(Callable {
                        ds.getConnection().use { con ->
                            for (i in 0 until perWriter) {
                                if (i % 50 == 0) con.execute("BEGIN IMMEDIATE")
                                con.execute("INSERT INTO e VALUES (?, ?, ?)", w, i % 7, i)
                                if (i % 50 == 49) con.execute("COMMIT")
                            }
                        }
                    })
                }
                val rs = (0 until readers).map { r ->
                    pool.submit(Callable {
                        ds.getConnection().use { con ->
                            con.createAggregate("j_sum", 1, SqlAggregate(
                                init = { LongArray(1) },
                                step = { acc, a -> acc.apply { this[0] += a.getLong(0) } },
                                finish = { it[0] },
                            ))
                            var checks = 0
                            repeat(40) {
                                // 같은 스냅샷 안에서 람다 UDAF = 내장 sum, GC 경로 = 기존 경로
                                val rows = con.queryGc("SELECT k, j_sum(v), sum(v), count(*) FROM e GROUP BY k ORDER BY k")
                                for (row in rows) assertEquals(row.getLong(2), row.getLong(1))
                                val total = rows.sumOf { it.getLong(3) }
                                assertTrue(total in 0..(writers * perWriter).toLong())
                                assertTrue(total % 50 == 0L, "커밋 단위(50행) 원자성 위반: $total (reader $r)")
                                checks++
                            }
                            checks
                        }
                    })
                }
                ws.forEach { it.get(5, TimeUnit.MINUTES) }
                assertEquals(readers * 40, rs.sumOf { it.get(5, TimeUnit.MINUTES) })
            } finally {
                pool.shutdownNow()
            }
            ds.getConnection().use { con ->
                assertEquals((writers * perWriter).toLong(), con.queryLong("SELECT count(*) FROM e"))
                con.createAggregate("j_sum", 1, SqlAggregate(
                    init = { LongArray(1) }, step = { acc, a -> acc.apply { this[0] += a.getLong(0) } }, finish = { it[0] },
                ))
                assertEquals(con.queryLong("SELECT sum(v) FROM e"), con.queryLong("SELECT j_sum(v) FROM e"))
                assertEquals("ok", con.queryText("PRAGMA integrity_check"))
            }
            assertEquals(0, GcBridge.totalLiveObjects())
        }
    }
}

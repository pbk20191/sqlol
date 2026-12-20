package org.example.sqlite.core

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** BUSY 재시도가 다중 문장을 되풀이하지 않고, 수 분씩 락을 쥐지 않는다 (리뷰 2026-12-19, archive/wasmgc-bridge 6a201bc 에서 이식 §48). */
class BusyRetryTest {
    @Test
    fun `다중 문장은 BUSY 에서 다시 하지 않는다 - 앞 문장이 두 번 들어가지 않음`() {
        SqliteDataSource(Files.createTempDirectory("busy"), "a.db").use { ds ->
            ds.getConnection().use { a ->
                a.execute("CREATE TABLE t(x)")
                a.execute("PRAGMA busy_timeout=50")
                ds.getConnection().use { b ->
                    b.execute("BEGIN IMMEDIATE")   // 쓰기 락을 쥔다
                    b.execute("INSERT INTO t VALUES('b')")
                    // a: 첫 문장(SELECT)은 되고 둘째(INSERT)에서 BUSY — 전엔 통째로 다시 해 SELECT/INSERT 가 되풀이됐다
                    val t0 = System.nanoTime()
                    assertFailsWith<IllegalStateException> { a.execute("CREATE TEMP TABLE IF NOT EXISTS log(y); INSERT INTO temp.log VALUES(1); INSERT INTO t VALUES('a')") }
                    val ms = (System.nanoTime() - t0) / 1_000_000
                    assertTrue(ms < 3000, "BUSY 가 바로 돌아와야 한다: ${ms}ms")
                    b.execute("COMMIT")
                }
                assertEquals(1L, a.queryLong("SELECT count(*) FROM temp.log"), "앞 문장은 한 번만")
                assertEquals(1L, a.queryLong("SELECT count(*) FROM t"))
            }
        }
    }

    @Test
    fun `단일 문장 BUSY 는 시간 창 안에서만 다시`() {
        SqliteDataSource(Files.createTempDirectory("busy2"), "a.db").use { ds ->
            ds.getConnection().use { a ->
                a.execute("CREATE TABLE t(x)")
                a.execute("PRAGMA busy_timeout=200")
                ds.getConnection().use { b ->
                    b.execute("BEGIN IMMEDIATE")
                    val t0 = System.nanoTime()
                    assertFailsWith<SqliteNativeException> { a.execute("INSERT INTO t VALUES(1)") }
                    val ms = (System.nanoTime() - t0) / 1_000_000
                    // 전: 200회 × busy_timeout(200ms) ≈ 40초. 지금: 창 1초 + 마지막 시도의 busy_timeout
                    assertTrue(ms < 3000, "재시도가 시간 창을 넘었다: ${ms}ms")
                    b.execute("ROLLBACK")
                }
            }
        }
    }
}

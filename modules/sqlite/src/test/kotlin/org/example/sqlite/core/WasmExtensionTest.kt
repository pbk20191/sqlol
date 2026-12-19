package org.example.sqlite.core

import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * §28 런타임 로드 확장 시제품 — `ext/half.wasm` (half.c, wasi-sdk 33 `wasm32-wasip1-threads -fPIC -shared -nostdlib`).
 * SQLite VDBE 가 child 테이블의 확장 함수를 `call_indirect`(교차 인스턴스)로 부르고, 확장은 그 child 의 sqlite3_* 를 다시 부른다.
 */
class WasmExtensionTest {
    private val wasm = javaClass.getResourceAsStream("/ext/half.wasm")!!.readAllBytes()

    private fun check(ext: WasmExtension) {
        if (MemoryMode.default().singleThreaded) {   // §27 전문화 모듈은 non-shared 메모리 — threads 타깃 확장은 못 붙는다
            SqliteDataSource(Files.createTempDirectory("wext"), "e.db").use { ds ->
                ds.getConnection().use { a -> assertFailsWith<IllegalStateException> { a.loadExtension(ext) } }
            }
            return
        }
        SqliteDataSource(Files.createTempDirectory("wext"), "e.db").use { ds ->
            ds.getConnection().use { a ->
                a.loadExtension(ext)
                assertEquals(5L, a.queryLong("SELECT half(10)"))
                a.execute("CREATE TABLE t(x)")
                a.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<10000) INSERT INTO t SELECT i FROM r")
                assertEquals((1..10000).sumOf { it / 2L }, a.queryLong("SELECT sum(half(x)) FROM t"))
                assertEquals(10001L, a.queryLong("SELECT ext_calls()"), "정적 데이터(calls) 가 이 커넥션에서 누적")
                ds.getConnection().use { b ->
                    assertFailsWith<IllegalStateException> { b.queryLong("SELECT half(4)") }   // 붙이지 않은 커넥션엔 없다
                    b.loadExtension(ext)
                    assertEquals(2L, b.queryLong("SELECT half(4)"))
                    assertEquals(1L, b.queryLong("SELECT ext_calls()"), "정적 데이터는 커넥션마다 따로")
                    // 두 커넥션이 동시에 (각자 자기 child 의 확장 인스턴스)
                    val ts = listOf(a, b).map { c -> thread { repeat(20) { assertEquals((1..10000).sumOf { it / 2L }, c.queryLong("SELECT sum(half(x)) FROM t")) } } }
                    ts.forEach { it.join() }
                }
            }
        }
    }

    @Test
    fun `인터프리터로 붙인 확장`() = check(WasmExtension.load("half", wasm, compile = false))

    @Test
    fun `런타임 컴파일로 붙인 확장`() {
        val ext = WasmExtension.load("half", wasm)
        assertTrue(ext.compiled, "run.endive:compiler 가 테스트 클래스패스에 있다")
        check(ext)
    }

    @Test
    fun `속도 - 내장 대 Java UDF 대 런타임 로드 확장 (인터프리터·컴파일)`() {
        assumeTrue(System.getProperty("sqlol.bench") == "true")
        assumeFalse(MemoryMode.default().singleThreaded)
        val interp = WasmExtension.load("half", wasm, compile = false)
        var t0 = System.nanoTime()
        val comp = WasmExtension.load("half", wasm)
        val compileMs = (System.nanoTime() - t0) / 1e6
        SqliteDataSource(Files.createTempDirectory("wextb"), "b.db").use { ds ->
            ds.getConnection().use { c ->
                c.execute("CREATE TABLE t(x)")
                c.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<200000) INSERT INTO t SELECT i FROM r")
                c.createFunction("jhalf", 1) { a -> a.getLong(0) / 2 }
                c.loadExtension(comp)
                ds.getConnection().use { d ->
                    d.loadExtension(interp)
                    val attach = (1..20).map { ds.getConnection().use { e -> val t = System.nanoTime(); e.loadExtension(comp); (System.nanoTime() - t) / 1e3 } }
                    println("[wext] 런타임 컴파일 %.1fms, 커넥션당 붙이기 중앙값 %.0fµs (20회)".format(compileMs, attach.sorted()[10]))
                    fun time(conn: SqliteConnection, sql: String): String {
                        repeat(3) { conn.queryLong(sql) }
                        val t = System.nanoTime(); repeat(5) { conn.queryLong(sql) }
                        return "%.1fms".format((System.nanoTime() - t) / 5e6)
                    }
                    println("[wext] 20만 행 sum(f(x)) — 내장 x/2: ${time(c, "SELECT sum(x/2) FROM t")}, Java UDF: ${time(c, "SELECT sum(jhalf(x)) FROM t")}, " +
                        "확장(런타임 컴파일): ${time(c, "SELECT sum(half(x)) FROM t")}, 확장(인터프리터): ${time(d, "SELECT sum(half(x)) FROM t")}")
                }
            }
        }
    }
}

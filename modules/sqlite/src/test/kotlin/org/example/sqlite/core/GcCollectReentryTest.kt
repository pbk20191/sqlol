package org.example.sqlite.core

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/** UDF 안에서 같은 커넥션으로 queryGc — 바깥 queryGc 의 누적 결과가 보존된다 (리뷰 2026-12-19, archive/wasmgc-bridge 6a201bc 에서 이식 §48: 전엔 wasm trap). */
@org.junit.jupiter.api.Disabled("wasm 재빌드 필요 — gc_collect 누적기 스택·gc_abort (archive/wasmgc-bridge 6a201bc 의 sqlite_gc_bridge.wat), docs/handoff/duet-linux.md B")
class GcCollectReentryTest {
    @Test
    fun `중첩 queryGc`() {
        SqliteDataSource(Files.createTempDirectory("gcre"), "a.db").use { ds ->
            ds.getConnection().use { c ->
                c.execute("CREATE TABLE t(x)")
                c.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<50) INSERT INTO t SELECT i FROM r")
                c.createFunction("below", 1) { a -> c.queryGc("SELECT count(*) FROM t WHERE x <= ?", a.getLong(0)).first().getLong(0) }
                val rows = c.queryGc("SELECT x, below(x) FROM t ORDER BY x")
                assertEquals(50, rows.size)
                rows.forEach { r -> assertEquals(r.getLong(0), r.getLong(1)) }
                // 두 단계 중첩
                c.createFunction("below2", 1) { a -> c.queryGc("SELECT sum(below(x)) FROM t WHERE x <= ?", a.getLong(0)).first().getLong(0) }
                val rows2 = c.queryGc("SELECT x, below2(x) FROM t WHERE x <= 10 ORDER BY x")
                assertEquals((1L..10L).map { n -> n * (n + 1) / 2 }, rows2.map { it.getLong(1) })
            }
        }
    }
}

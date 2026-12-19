package org.example.sqlite.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

/**
 * 빌드 산출물(sqlite3-jvm.wasm)의 버전과 컴파일된 확장 기능 — 단일 커넥션 모듈과 함께 지워진
 * SqliteTest 의 "라이브러리 버전"/"컴파일된 확장 기능" 검사를 다중 커넥션 런타임 위로 옮긴 것.
 */
class SqliteBuildFeaturesTest {

    @Test
    fun `라이브러리 버전과 컴파일된 확장 기능 - JSON, math, FTS5, RTree, Geopoly, memsys5`() {
        SqliteDataSource(Files.createTempDirectory("features"), "f.db").use { ds ->
            ds.getConnection().use { con ->
                assertEquals("3.53.1", con.queryText("SELECT sqlite_version()"))
                assertEquals(42L, con.queryLong("SELECT json_extract('{\"a\":42}','$.a')"))
                assertEquals(1024L, con.queryLong("SELECT CAST(pow(2,10) AS INTEGER)"))

                con.execute("CREATE VIRTUAL TABLE ft USING fts5(body)")
                con.execute("INSERT INTO ft(body) VALUES (?)", "the quick brown fox")
                assertEquals("the quick brown fox", con.queryText("SELECT body FROM ft WHERE ft MATCH ?", "quick"))

                con.execute("CREATE VIRTUAL TABLE ri USING rtree(id, minX, maxX)")
                con.execute("INSERT INTO ri VALUES (1, 0, 10), (2, 20, 30)")
                assertEquals(1L, con.queryLong("SELECT id FROM ri WHERE minX <= 5 AND maxX >= 5"))
                con.execute("CREATE VIRTUAL TABLE geo USING geopoly(label)")

                val opts = con.query("PRAGMA compile_options").map { it.getText(0) }
                assertTrue("ENABLE_MEMSYS5" in opts, "memsys5 미포함: $opts")
                val wantTs = if (MemoryMode.default().singleThreaded) "THREADSAFE=0" else "THREADSAFE=1"   // §27 전문화 모듈
                assertTrue(wantTs in opts, "$wantTs 빌드 아님: $opts")
            }
        }
    }
}

package org.example.sqlite.core

import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** BUILD.md §30 — 세 메모리 모드에서 가상 테이블 대표 시나리오, 커넥션 6개 동시. */
class VirtualTableModesTest {

    private fun scenario(mode: MemoryMode) {
        // §32 nativeLocking 은 NO_THREADS 와 같이 못 쓴다 (설계상 거부)
        org.junit.jupiter.api.Assumptions.assumeFalse(mode.singleThreaded && java.lang.Boolean.getBoolean("sqlol.nativeLocking"))
        SqliteDataSource(Files.createTempDirectory("vtmode"), "m.db", SqliteOptions(memoryMode = mode)).use { ds ->
            val errors = ConcurrentHashMap.newKeySet<String>()
            (0 until 6).map { k ->
                Thread.ofVirtual().start {
                    runCatching {
                        ds.getConnection().use { con ->
                            con.createModule("series", SeriesModule())
                            con.execute("CREATE VIRTUAL TABLE temp.s USING series(${100 + k})")
                            con.createTableFunction("range", listOf("value"), listOf(TableParam("a"), TableParam("b"))) { a ->
                                (a.getLong(0)..a.getLong(1)).map { arrayOf<Any?>(it) }
                            }
                            val map = linkedMapOf<Long, Long>()
                            con.createCollectionTable("kv", map, listOf(column<Long>("v") { it })) { it[0] as Long }
                            val base = con.submitTask { it.gc.liveObjects() }
                            repeat(20) { i ->
                                val n = 100L + k
                                assertEquals(n * (n + 1) / 2, con.queryLong("SELECT sum(value) FROM s"))
                                assertEquals(55L + k, con.queryLong("SELECT sum(value) + $k FROM range(1, 10)"))
                                con.execute("INSERT INTO kv(v) VALUES (?)", i.toLong())
                            }
                            assertEquals((0L until 20L).sum(), con.queryLong("SELECT sum(v) FROM kv"))
                            assertEquals(20, map.size)
                            assertEquals(base, con.submitTask { it.gc.liveObjects() })
                        }
                    }.onFailure { errors += "$mode/$k: $it" }
                }
            }.forEach { it.join() }
            assertTrue(errors.isEmpty(), errors.toString())
        }
    }

    @Test fun `SHARED`() = scenario(MemoryMode.SHARED)
    @Test fun `PER_CONNECTION`() = scenario(MemoryMode.PER_CONNECTION)
    @Test fun `PER_CONNECTION_NO_THREADS`() = scenario(MemoryMode.PER_CONNECTION_NO_THREADS)
}

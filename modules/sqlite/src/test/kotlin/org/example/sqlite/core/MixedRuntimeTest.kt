package org.example.sqlite.core

import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** §51 한 파일(SharedVfs 하나) 위에 설정이 다른 런타임 여럿 — 메모리 모드·선형 메모리가 섞여도 같은 DB 를 동시에 바르게 쓴다. */
class MixedRuntimeTest {
    private val specs = listOf(
        SqliteOptions(memoryMode = MemoryMode.SHARED, linearMemory = LinearMemory.HEAP),
        SqliteOptions(memoryMode = MemoryMode.SHARED, linearMemory = LinearMemory.DIRECT_BUFFER),
        SqliteOptions(memoryMode = MemoryMode.PER_CONNECTION, linearMemory = LinearMemory.HEAP),
        SqliteOptions(memoryMode = MemoryMode.PER_CONNECTION, linearMemory = LinearMemory.DIRECT_BUFFER),
    )

    @Test
    fun `설정이 다른 커넥션들이 같은 파일을 동시에 쓰고 읽는다`() {
        val base = SqliteOptions()
        SqliteDataSource(Files.createTempDirectory("mixed"), "m.db", base).use { ds ->
            ds.getConnection().use { c ->
                c.execute("CREATE TABLE acct(id INTEGER PRIMARY KEY, bal INTEGER)")
                c.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i < 500) INSERT INTO acct SELECT i, 100 FROM r")
            }
            val pool = Executors.newFixedThreadPool(8)
            try {
                val jobs = specs.flatMap { o ->
                    listOf(
                        pool.submit(Callable {
                            ds.getConnection(o.copy(locking = base.locking)).use { c ->
                                val rnd = java.util.Random(o.hashCode().toLong())
                                repeat(150) {
                                    val a = rnd.nextInt(500) + 1; val b = rnd.nextInt(500) + 1
                                    while (runCatching { c.execute("BEGIN IMMEDIATE") }
                                            .onFailure { if ((it as? SqliteNativeException)?.rc != 5) throw it }.isFailure) Thread.sleep(5)
                                    c.execute("UPDATE acct SET bal = bal - 1 WHERE id = ?", a)
                                    c.execute("UPDATE acct SET bal = bal + 1 WHERE id = ?", b)
                                    c.execute("COMMIT")
                                }
                            }
                        }),
                        pool.submit(Callable {
                            ds.getConnection(o.copy(locking = base.locking)).use { c ->
                                repeat(100) { assertEquals(50_000L, c.queryLong("SELECT sum(bal) FROM acct")) }
                            }
                        }),
                    )
                }
                jobs.forEach { it.get(5, TimeUnit.MINUTES) }
            } finally {
                pool.shutdown()
            }
            // 공유 모드 설정 둘 = 런타임 둘 (기본 rt 와 다르면 설정별 하나), 커넥션별 런타임은 닫히면 사라진다
            assertTrue(ds.runtimes().size >= 2, "설정별 런타임: ${ds.runtimes().size}")
            ds.getConnection().use { c ->
                assertEquals(50_000L, c.queryLong("SELECT sum(bal) FROM acct"))
                assertEquals("ok", c.queryText("PRAGMA integrity_check"))
            }
        }
    }

    @Test
    fun `파일 단위 옵션이 다르면 거절`() {
        SqliteDataSource(Files.createTempDirectory("mixed-bad"), "m.db", SqliteOptions(locking = Locking.JVM)).use { ds ->
            val e = assertFailsWith<IllegalArgumentException> { ds.getConnection(SqliteOptions(locking = Locking.NATIVE)) }
            assertTrue(e.message!!.contains("locking"), e.message)
            assertFailsWith<IllegalArgumentException> { ds.getConnection(SqliteOptions(locking = Locking.JVM, tempStore = TempStore.JVM_HEAP)) }
            ds.getConnection(SqliteOptions(locking = Locking.JVM, memoryMode = MemoryMode.SHARED)).use { it.queryLong("SELECT 1") }
        }
    }
}

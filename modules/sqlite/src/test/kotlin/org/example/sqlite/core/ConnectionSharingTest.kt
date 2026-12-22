package org.example.sqlite.core

import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** §61: 커넥션 뮤텍스를 끈(NOMUTEX) 뒤에도 커넥션 하나를 여러 스레드가 나눠 쓸 수 있다 — 직렬화는 [SqliteWorker.run] 의 락. */
class ConnectionSharingTest {
    @ParameterizedTest
    @EnumSource(MemoryMode::class)
    @Timeout(120)
    fun `커넥션 하나를 여러 스레드가 읽고 쓰는 동안 cancel`(mode: MemoryMode) {
        SqliteDataSource(Files.createTempDirectory("share"), "s.db", SqliteOptions(memoryMode = mode)).use { ds ->
            ds.getConnection().use { c ->
                c.execute("CREATE TABLE t(id INTEGER PRIMARY KEY, a INTEGER, s TEXT)")
                c.execute("WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM r WHERE i<500) INSERT INTO t SELECT i, i*3, 'row-'||i FROM r")
                val stop = AtomicBoolean(false); val inserted = AtomicLong(); val cancelled = AtomicLong(); val ok = AtomicLong()
                val bad = ConcurrentLinkedQueue<Throwable>()
                val canceller = thread { while (!stop.get()) { c.cancel(); Thread.sleep(1) } }
                val workers = (0 until 8).map { w ->
                    thread {
                        val end = System.nanoTime() + 3_000_000_000L
                        var i = w
                        while (System.nanoTime() < end) try {
                            i += 8
                            if (i % 4 == 0) {
                                c.execute("INSERT INTO t(a,s) VALUES (?,?)", -1, "new"); inserted.incrementAndGet()
                            } else {
                                val from = 1 + i % 400
                                c.prepare("SELECT id, a, s FROM t WHERE id BETWEEN ? AND ?").use { ps ->
                                    val rows = ps.setAll(from, from + 50).query()
                                    check(rows.size == 51) { "행 수 ${rows.size}" }
                                    rows.forEachIndexed { k, r ->
                                        val id = (from + k).toLong()
                                        check(r.getLong(0) == id && r.getLong(1) == id * 3 && r.getText(2) == "row-$id") { "깨진 행 $r (기대 id $id)" }
                                    }
                                }
                                ok.incrementAndGet()
                            }
                        } catch (e: Throwable) {
                            // 9 = SQLITE_INTERRUPT (cancel) 만 정상
                            if (generateSequence(e) { it.cause }.any { (it as? SqliteNativeException)?.rc == 9 || "rc=9 " in it.message.orEmpty() }) cancelled.incrementAndGet()
                            else { bad += e; return@thread }
                        }
                    }
                }
                workers.forEach { it.join() }
                stop.set(true); canceller.join()
                println("[sharing $mode] 읽기 ${ok.get()}, 쓰기 ${inserted.get()}, 중단 ${cancelled.get()}")
                assertTrue(bad.isEmpty(), "예상 밖 오류: ${bad.map { it.stackTraceToString() }}")
                assertTrue(ok.get() > 100, "읽기 ${ok.get()}회, cancel 로 중단 ${cancelled.get()}회")
                fun <T> settled(body: () -> T): T = runCatching(body).getOrElse { body() }   // 마지막 cancel 플래그가 남았을 수 있다
                assertEquals(500 + inserted.get(), settled { c.queryLong("SELECT count(*) FROM t") })
                assertEquals(1L, c.queryLong("SELECT count(*) FROM pragma_integrity_check WHERE integrity_check = 'ok'"))
            }
        }
    }
}

package org.example.sqlite.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * UDF 의 user_data 디스패치 (BUILD.md §19) — user_data = 커넥션 child 의 브리지 핸들, 슬롯 수명 = 등록 ~ xDestroy.
 */
class UdfUserDataTest {

    private fun liveFns(con: SqliteConnection): Int = con.submitTask("liveFns") { it.gc.liveFunctions() }

    @Test
    fun `등록·교체·삭제 - 브리지 슬롯이 xDestroy 로 정확히 회수된다`() {
        SqliteDataSource(Files.createTempDirectory("udfud"), "u.db").use { ds ->
            ds.getConnection().use { con ->
                assertEquals(0, liveFns(con))
                con.createFunction("plus1", 1) { a -> a.getLong(0) + 1 }
                con.createAggregate("cnt", 1, SqlAggregate({ 0L }, { acc, _ -> acc + 1 }, { it }))
                assertEquals(2, liveFns(con))
                assertEquals(42L, con.queryLong("SELECT plus1(41)"))

                // 같은 이름·인자 수로 재등록 = 교체 → 이전 객체 xDestroy
                con.createFunction("plus1", 1) { a -> a.getLong(0) + 100 }
                assertEquals(2, liveFns(con))
                assertEquals(141L, con.queryLong("SELECT plus1(41)"))

                con.dropFunction("plus1", 1)
                con.dropFunction("cnt", 1)
                assertEquals(0, liveFns(con))
            }
        }
    }

    @Test
    fun `커넥션마다 자기 child 테이블 - 동시 호출해도 서로의 함수를 보지 않는다`() {
        SqliteDataSource(Files.createTempDirectory("udfud2"), "u.db").use { ds ->
            val pool = Executors.newFixedThreadPool(6)
            try {
                (0 until 6).map { k ->
                    pool.submit(Callable {
                        ds.getConnection().use { con ->
                            con.createFunction("tag", 1) { a -> a.getLong(0) * 1000 + k }
                            var sum = 0L
                            repeat(300) { i -> sum += con.queryLong("SELECT tag(?)", i.toLong()) }
                            assertEquals((0 until 300).sumOf { it * 1000L + k }, sum)
                        }
                    })
                }.forEach { it.get(2, TimeUnit.MINUTES) }
            } finally {
                pool.shutdownNow()
            }
        }
    }
}

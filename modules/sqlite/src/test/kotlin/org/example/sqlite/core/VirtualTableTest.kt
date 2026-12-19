package org.example.sqlite.core

import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 테스트 모듈: `CREATE VIRTUAL TABLE s USING series(n)` → value = 1..n.
 * `value = ?` 는 EQ 푸시다운(idxNum 1), `ORDER BY value` 는 소비한다. fail* 로 메서드별 예외를 일으킨다.
 */
internal class SeriesModule : VirtualTableModule {
    var failColumnAt: Long? = null
    var failFilter = false
    var failEof = false
    var badSchema = false
    val filterArgs = mutableListOf<List<Any?>>()
    val disconnects = AtomicInteger()

    override fun connect(ctx: VtabContext, args: VtabArgs): VirtualTable {
        val n = args.arguments.firstOrNull()?.trim()?.toLong() ?: 10L
        return SeriesTable(n)
    }

    inner class SeriesTable(private val n: Long) : VirtualTable {
        override val schema: String get() = if (badSchema) "CREATE TABL x(value)" else "CREATE TABLE x(value INTEGER)"

        override fun bestIndex(info: IndexInfo) {
            val eq = info.constraints.firstOrNull { it.usable && it.column == 0 && it.op == ConstraintOp.EQ }
            if (eq != null) {
                eq.use(1, omit = true)
                info.idxNum = 1
                info.estimatedCost = 1.0
                info.estimatedRows = 1
            } else {
                info.estimatedCost = n.toDouble()
                info.estimatedRows = n
            }
            if (info.orderBy.size == 1 && info.orderBy[0].column == 0 && !info.orderBy[0].desc) info.orderByConsumed = true
        }

        override fun open(): VirtualCursor = object : VirtualCursor {
            private var cur = 0L
            private var last = 0L
            override fun filter(idxNum: Int, idxStr: String?, args: FilterArgs) {
                if (failFilter) error("filter boom")
                filterArgs += List(args.size) { args.value(it) }
                if (idxNum == 1) {
                    val v = args.getLong(0)
                    cur = v; last = if (v in 1..n) v else v - 1
                } else {
                    cur = 1; last = n
                }
            }
            override fun next() { cur++ }
            override val eof: Boolean get() { if (failEof) error("eof boom"); return cur > last }
            override fun column(i: Int, ctx: ColumnContext): Any? {
                if (failColumnAt == cur) error("column boom at $cur")
                return cur
            }
            override val rowid: Long get() = cur
        }

        override fun disconnect() { disconnects.incrementAndGet() }
    }
}

/** BUILD.md §30 — Java/Kotlin 가상 테이블 (저수준 API). */
class VirtualTableTest {

    private fun <T> withConn(body: (SqliteConnection) -> T): T =
        SqliteDataSource(Files.createTempDirectory("vt"), "v.db").use { ds -> ds.getConnection().use(body) }

    private fun SqliteConnection.plan(sql: String): String = query("EXPLAIN QUERY PLAN $sql").joinToString(" | ") { it.getText(3).orEmpty() }
    private fun SqliteConnection.liveObjects(): Int = submitTask { it.gc.liveObjects() }
    private fun SqliteConnection.liveFunctions(): Int = submitTask { it.gc.liveFunctions() }

    @Test
    fun `C 모듈 구조체가 export 된다`() = withConn { con ->
        val (normal, eponymousOnly) = con.submitTask { it.x.jvmVtModule(0) to it.x.jvmVtModule(1) }
        assertTrue(normal != 0 && eponymousOnly != 0)
        assertNotEquals(normal, eponymousOnly)
    }

    @Test
    fun `CREATE VIRTUAL TABLE 후 전체 스캔`() = withConn { con ->
        con.createModule("series", SeriesModule())
        con.execute("CREATE VIRTUAL TABLE s USING series(100)")
        val r = con.query("SELECT count(*), sum(value) FROM s").single()
        assertEquals(100L, r.getLong(0))
        assertEquals(5050L, r.getLong(1))
    }

    @Test
    fun `EQ 제약을 xFilter 인자로 내려보낸다`() = withConn { con ->
        val m = SeriesModule()
        con.createModule("series", m)
        con.execute("CREATE VIRTUAL TABLE s USING series(100)")
        assertEquals(listOf(42L), con.query("SELECT value FROM s WHERE value = 42").map { it.getLong(0) })
        assertEquals(listOf<Any?>(42L), m.filterArgs.last())
        assertTrue(con.plan("SELECT value FROM s WHERE value = 42").contains("VIRTUAL TABLE INDEX 1:"))
    }

    @Test
    fun `ORDER BY 를 가상 테이블이 소비하면 정렬 단계가 없다`() = withConn { con ->
        con.createModule("series", SeriesModule())
        con.execute("CREATE VIRTUAL TABLE s USING series(100)")
        assertEquals(listOf(1L, 2L, 3L), con.query("SELECT value FROM s ORDER BY value LIMIT 3").map { it.getLong(0) })
        assertFalse(con.plan("SELECT value FROM s ORDER BY value LIMIT 3").contains("TEMP B-TREE"))
    }

    @Test
    fun `셀프 조인 - 커서 둘이 서로 독립`() = withConn { con ->
        con.createModule("series", SeriesModule())
        con.execute("CREATE VIRTUAL TABLE s USING series(100)")
        assertEquals(100L, con.queryLong("SELECT count(*) FROM s a JOIN s b ON a.value = b.value"))
        assertEquals(10_000L, con.queryLong("SELECT count(*) FROM s a, s b"))
    }

    @Test
    fun `메서드 예외는 그 문장의 SQL 오류, 커넥션은 계속 쓸 수 있다`() = withConn { con ->
        val m = SeriesModule()
        con.createModule("series", m)
        con.execute("CREATE VIRTUAL TABLE s USING series(10)")
        m.failColumnAt = 7
        assertTrue(assertFailsWith<Exception> { con.query("SELECT value FROM s") }.message.orEmpty().contains("column boom at 7"))
        assertEquals(1L, con.queryLong("SELECT 1"))
        m.failColumnAt = null; m.failFilter = true
        assertTrue(assertFailsWith<Exception> { con.query("SELECT value FROM s") }.message.orEmpty().contains("filter boom"))
        m.failFilter = false; m.failEof = true
        assertFailsWith<Exception> { con.query("SELECT value FROM s") }
        m.failEof = false
        assertEquals(55L, con.queryLong("SELECT sum(value) FROM s"))
    }

    @Test
    fun `끝까지 읽지 않은 커서도 닫힌다`() = withConn { con ->
        con.createModule("series", SeriesModule())
        con.execute("CREATE VIRTUAL TABLE s USING series(100)")
        val base = con.liveObjects()
        assertEquals(1L, con.query("SELECT value FROM s LIMIT 1").single().getLong(0))
        con.forEachRow("SELECT value FROM s") { false }
        assertEquals(base, con.liveObjects())
    }

    @Test
    fun `테이블·모듈 슬롯 수명 - DROP TABLE, 커넥션 close`() {
        val m = SeriesModule()
        withConn { con ->
            val base = con.liveFunctions()
            con.createModule("series", m)
            con.execute("CREATE VIRTUAL TABLE a USING series(3)")
            con.execute("CREATE VIRTUAL TABLE b USING series(3)")
            assertEquals(base + 3, con.liveFunctions())   // 모듈 1 + 테이블 2
            con.execute("DROP TABLE a")
            assertEquals(base + 2, con.liveFunctions())
            con.dropModule("series")
        }
        assertEquals(2, m.disconnects.get())   // DROP 된 a(destroy→disconnect 기본) + close 때 b
    }

    @Test
    fun `xConnect 오류 - 스키마가 잘못되면 CREATE VIRTUAL TABLE 이 실패`() = withConn { con ->
        val m = SeriesModule().apply { badSchema = true }
        con.createModule("series", m)
        val e = assertFailsWith<Exception> { con.execute("CREATE VIRTUAL TABLE s USING series(3)") }
        assertTrue(e.message.orEmpty().contains("syntax error"), e.message)
        assertEquals(1L, con.queryLong("SELECT 1"))
    }

    @Test
    fun `모듈을 등록하지 않은 커넥션은 no such module`() {
        SqliteDataSource(Files.createTempDirectory("vtm"), "v.db").use { ds ->
            ds.getConnection().use { con ->
                con.createModule("series", SeriesModule())
                con.execute("CREATE VIRTUAL TABLE s USING series(3)")
            }
            ds.getConnection().use { con ->
                val e = assertFailsWith<Exception> { con.query("SELECT * FROM s") }
                assertTrue(e.message.orEmpty().contains("no such module: series"), e.message)
            }
        }
    }
}

package org.example.sqlite.core

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 쓰기 가능한 테스트 모듈 — 행 = key → [a, b]. rowid 테이블(`CREATE TABLE x(a, b)`) 또는
 * WITHOUT ROWID(`CREATE TABLE x(k TEXT PRIMARY KEY, v) WITHOUT ROWID`, 행 = k → [v]).
 */
internal class KvModule(private val withoutRowid: Boolean = false) : VirtualTableModule {
    val rows = linkedMapOf<Any?, List<Any?>>()
    val hooks = mutableListOf<String>()
    val updates = mutableListOf<VtabUpdate>()
    var renamedTo: String? = null
    var failRename = false
    var noChangeSeen = false
    var conflictSeen: ConflictMode? = null

    override fun connect(ctx: VtabContext, args: VtabArgs): VirtualTable {
        ctx.config(VtabConfig.CONSTRAINT_SUPPORT)
        return Table(ctx)
    }

    inner class Table(private val ctx: VtabContext) : VirtualTable {
        override val schema = if (withoutRowid) "CREATE TABLE x(k TEXT PRIMARY KEY, v) WITHOUT ROWID" else "CREATE TABLE x(a, b)"
        override fun bestIndex(info: IndexInfo) { info.estimatedCost = rows.size.toDouble() + 1 }

        override fun open(): VirtualCursor = object : VirtualCursor {
            private var snap = emptyList<Map.Entry<Any?, List<Any?>>>()
            private var i = 0
            override fun filter(idxNum: Int, idxStr: String?, args: FilterArgs) { snap = rows.entries.map { java.util.AbstractMap.SimpleEntry(it) }; i = 0 }
            override fun next() { i++ }
            override val eof get() = i >= snap.size
            override fun column(i: Int, ctx: ColumnContext): Any? {
                val e = snap[this.i]
                if (withoutRowid) return if (i == 0) e.key else e.value[0]
                if (ctx.noChange) { noChangeSeen = true; return VtabUpdate.Unchanged }
                return e.value[i]
            }
            override val rowid get() = snap[i].key as Long
        }

        override fun update(op: VtabUpdate): Long? {
            updates += op
            conflictSeen = ctx.onConflict()
            return when (op) {
                is VtabUpdate.Delete -> { rows.remove(op.key); null }
                is VtabUpdate.Insert -> {
                    if (withoutRowid) { rows[op.values[0]] = listOf(op.values[1]); null }
                    else {
                        val k = (op.key as Long?) ?: ((rows.keys.maxOfOrNull { it as Long } ?: 0L) + 1)
                        rows[k] = op.values; k
                    }
                }
                is VtabUpdate.Update -> {
                    val old = rows.remove(op.oldKey)!!
                    if (withoutRowid) rows[op.values[0]] = listOf(op.values[1])
                    else rows[op.newKey] = op.values.mapIndexed { j, v -> if (v === VtabUpdate.Unchanged) old[j] else v }
                    null
                }
            }
        }

        override fun begin() { hooks += "begin" }
        override fun sync() { hooks += "sync" }
        override fun commit() { hooks += "commit" }
        override fun rollback() { hooks += "rollback" }
        override fun savepoint(n: Int) { hooks += "savepoint$n" }
        override fun release(n: Int) { hooks += "release$n" }
        override fun rollbackTo(n: Int) { hooks += "rollbackTo$n" }
        override fun rename(newName: String) { if (failRename) error("rename refused"); renamedTo = newName }
    }
}

class VirtualTableWriteTest {
    private fun <T> withConn(body: (SqliteConnection) -> T): T =
        SqliteDataSource(Files.createTempDirectory("vtw"), "v.db").use { ds -> ds.getConnection().use(body) }

    private val txHooks = setOf("begin", "sync", "commit", "rollback")

    @Test
    fun `INSERT·UPDATE·DELETE 가 update 로 들어오고 새 rowid 가 반영된다`() = withConn { con ->
        val m = KvModule()
        con.createModule("kv", m)
        con.execute("CREATE VIRTUAL TABLE t USING kv")
        con.execute("INSERT INTO t(rowid, a, b) VALUES (10, 'x', 1)")
        con.execute("INSERT INTO t(a, b) VALUES ('y', 2)")
        assertEquals(11L, con.queryLong("SELECT last_insert_rowid()"))
        con.execute("UPDATE t SET b = 20 WHERE a = 'y'")
        con.execute("DELETE FROM t WHERE a = 'x'")
        assertEquals(mapOf<Any?, List<Any?>>(11L to listOf("y", 20L)), m.rows)
        assertEquals(listOf("y|20"), con.query("SELECT a, b FROM t").map { "${it.getText(0)}|${it.getLong(1)}" })
    }

    @Test
    fun `트랜잭션 훅 순서 - COMMIT, ROLLBACK, SAVEPOINT`() = withConn { con ->
        val m = KvModule()
        con.createModule("kv", m)
        con.execute("CREATE VIRTUAL TABLE t USING kv")
        m.hooks.clear()
        con.execute("BEGIN; INSERT INTO t VALUES ('a', 1); COMMIT")
        assertEquals(listOf("begin", "sync", "commit"), m.hooks.filter { it in txHooks })
        m.hooks.clear()
        con.execute("BEGIN; INSERT INTO t VALUES ('b', 2); ROLLBACK")
        assertEquals(listOf("begin", "rollback"), m.hooks.filter { it in txHooks })
        m.hooks.clear()
        con.execute("BEGIN; INSERT INTO t VALUES ('c', 3); SAVEPOINT s; INSERT INTO t VALUES ('d', 4); ROLLBACK TO s; RELEASE s; COMMIT")
        assertTrue(m.hooks.any { it.startsWith("savepoint") }, m.hooks.toString())
        assertTrue(m.hooks.any { it.startsWith("rollbackTo") }, m.hooks.toString())
        assertTrue(m.hooks.any { it.startsWith("release") }, m.hooks.toString())
    }

    @Test
    fun `ALTER TABLE RENAME - rename 호출, 던지면 ALTER 실패`() = withConn { con ->
        val m = KvModule()
        con.createModule("kv", m)
        con.execute("CREATE VIRTUAL TABLE t USING kv")
        con.execute("ALTER TABLE t RENAME TO u")
        assertEquals("u", m.renamedTo)
        assertEquals(0L, con.queryLong("SELECT count(*) FROM u"))
        m.failRename = true
        assertTrue(assertFailsWith<Exception> { con.execute("ALTER TABLE u RENAME TO w") }.message.orEmpty().contains("rename refused"))
    }

    @Test
    fun `UPDATE 에서 안 바뀐 컬럼은 noChange·Unchanged`() = withConn { con ->
        val m = KvModule()
        con.createModule("kv", m)
        con.execute("CREATE VIRTUAL TABLE t USING kv")
        con.execute("INSERT INTO t VALUES ('a', 1)")
        con.execute("UPDATE t SET a = 'z'")
        val u = m.updates.last() as VtabUpdate.Update
        assertSame(VtabUpdate.Unchanged, u.values[1])
        assertTrue(m.noChangeSeen)
        assertEquals(listOf<Any?>("z", 1L), m.rows.values.single())
    }

    @Test
    fun `INSERT OR REPLACE 는 onConflict REPLACE`() = withConn { con ->
        val m = KvModule()
        con.createModule("kv", m)
        con.execute("CREATE VIRTUAL TABLE t USING kv")
        con.execute("INSERT OR REPLACE INTO t VALUES ('a', 1)")
        assertEquals(ConflictMode.REPLACE, m.conflictSeen)
        con.execute("INSERT INTO t VALUES ('b', 2)")
        assertEquals(ConflictMode.ABORT, m.conflictSeen)
    }

    @Test
    fun `WITHOUT ROWID - key 는 PRIMARY KEY 값`() = withConn { con ->
        val m = KvModule(withoutRowid = true)
        con.createModule("kv", m)
        con.execute("CREATE VIRTUAL TABLE t USING kv")
        con.execute("INSERT INTO t VALUES ('k1', 1), ('k2', 2)")
        con.execute("UPDATE t SET v = 10 WHERE k = 'k1'")
        con.execute("DELETE FROM t WHERE k = 'k2'")
        assertEquals("k1", (m.updates.first { it is VtabUpdate.Update } as VtabUpdate.Update).oldKey)
        assertEquals("k2", (m.updates.last() as VtabUpdate.Delete).key)
        assertEquals(mapOf<Any?, List<Any?>>("k1" to listOf(10L)), m.rows)
    }

    @Test
    fun `update 를 구현하지 않은 테이블은 읽기 전용`() = withConn { con ->
        con.createModule("series", SeriesModule())
        con.execute("CREATE VIRTUAL TABLE s USING series(3)")
        assertTrue(assertFailsWith<Exception> { con.execute("INSERT INTO s VALUES (9)") }.message.orEmpty().contains("read-only virtual table"))
    }
}

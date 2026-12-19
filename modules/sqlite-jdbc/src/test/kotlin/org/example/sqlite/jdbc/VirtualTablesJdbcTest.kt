package org.example.sqlite.jdbc

import org.example.sqlite.core.ColumnContext
import org.example.sqlite.core.FilterArgs
import org.example.sqlite.core.IndexInfo
import org.example.sqlite.core.VirtualCursor
import org.example.sqlite.core.VirtualTable
import org.example.sqlite.core.VirtualTableModule
import org.example.sqlite.core.VtabArgs
import org.example.sqlite.core.VtabContext
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** BUILD.md §30 — JDBC 커넥션에 가상 테이블 모듈 등록. */
class VirtualTablesJdbcTest {
    /** 1..n (n = USING count(n)). */
    private class CountModule : VirtualTableModule {
        override fun connect(ctx: VtabContext, args: VtabArgs): VirtualTable = object : VirtualTable {
            val n = args.arguments.single().trim().toLong()
            override val schema = "CREATE TABLE x(value INTEGER)"
            override fun bestIndex(info: IndexInfo) { info.estimatedCost = n.toDouble() }
            override fun open(): VirtualCursor = object : VirtualCursor {
                var i = 1L
                override fun filter(idxNum: Int, idxStr: String?, args: FilterArgs) { i = 1 }
                override fun next() { i++ }
                override val eof get() = i > n
                override fun column(i: Int, ctx: ColumnContext): Any? = this.i
                override val rowid get() = i
            }
        }
    }

    @Test
    fun `JDBC 커넥션에 모듈을 등록하고 조회`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            VirtualTables.create(c, "count", CountModule())
            c.createStatement().use { st ->
                st.execute("CREATE VIRTUAL TABLE temp.s USING count(100)")
                st.executeQuery("SELECT sum(value) FROM s").use { rs -> rs.next(); assertEquals(5050L, rs.getLong(1)) }
            }
            VirtualTables.drop(c, "count")
        }
    }

    @Test
    fun `닫힌 커넥션이면 SQLException`() {
        val c = DriverManager.getConnection("jdbc:sqlite::memory:")
        c.close()
        assertFailsWith<SQLException> { VirtualTables.create(c, "count", CountModule()) }
    }
}

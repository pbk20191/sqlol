package org.example.sqlite.jdbc

import org.example.sqlite.core.VirtualTableModule
import org.example.sqlite.jdbc.core.Codes
import org.example.sqlite.jdbc.core.WorkerDB
import java.sql.Connection
import java.sql.SQLException

/**
 * JDBC 커넥션에 Java/Kotlin 가상 테이블 모듈 등록 (core BUILD.md §30). 모듈 타입은 코어(`org.example.sqlite.core`)의 것.
 * [Function.create] 처럼 그 커넥션에서만 유효하다.
 */
object VirtualTables {
    @JvmStatic
    @JvmOverloads
    @Throws(SQLException::class)
    fun create(conn: Connection, name: String, module: VirtualTableModule, eponymousOnly: Boolean = false) {
        val rc = db(conn).createModule(name, module, eponymousOnly)
        if (rc != Codes.SQLITE_OK) throw SQLException("error creating module $name (rc=$rc)")
    }

    @JvmStatic
    @Throws(SQLException::class)
    fun drop(conn: Connection, name: String) {
        val rc = db(conn).dropModule(name)
        if (rc != Codes.SQLITE_OK) throw SQLException("error dropping module $name (rc=$rc)")
    }

    private fun db(conn: Connection): WorkerDB {
        if (conn !is SQLiteConnection) throw SQLException("connection must be to an SQLite db")
        if (conn.isClosed) throw SQLException("connection closed")
        return conn.database as? WorkerDB ?: throw SQLException("virtual table modules need the worker database")
    }
}

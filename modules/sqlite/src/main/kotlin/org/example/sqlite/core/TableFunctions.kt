package org.example.sqlite.core

/*
 * 테이블 값 함수 (BUILD.md §30) — 가상 테이블 저수준 API 위의 편의 계층.
 *   conn.createTableFunction("range", listOf("value"), listOf(TableParam("start"), TableParam("stop"))) { a -> ... }
 *   SELECT value FROM range(1, 10)   /   SELECT * FROM t, range(t.a, t.b)
 * eponymous 전용 모듈: 출력 컬럼 + 파라미터마다 HIDDEN 컬럼. `range(1, 10)` 의 인자는 SQLite 가 HIDDEN 컬럼의 EQ 제약으로
 * 바꿔 넘기고, bestIndex 가 그 제약을 파라미터 순서대로 xFilter 인자로 받는다.
 */

/** 테이블 값 함수 파라미터. [default] 가 [NoDefault] 면 필수. */
data class TableParam(val name: String, val default: Any? = NoDefault) {
    /** 기본값 없음(필수) 표식. */
    object NoDefault {
        override fun toString() = "NoDefault"
    }
}

/** 인자(파라미터 순서, 기본값 채움) → 행들. 행 = 출력 컬럼 순서의 값 배열 (짧으면 나머지는 NULL). */
fun interface SqlTableFunction {
    fun rows(args: SqliteArgs): Iterable<Array<Any?>>
}

internal class TableFunctionModule(
    private val name: String,
    private val columns: List<String>,
    private val params: List<TableParam>,
    private val fn: SqlTableFunction,
) : VirtualTableModule {

    init {
        require(columns.isNotEmpty()) { "table function $name: columns 가 비어 있음" }
    }

    override fun connect(ctx: VtabContext, args: VtabArgs): VirtualTable = Table()

    private inner class Table : VirtualTable {
        override val schema: String =
            "CREATE TABLE x(" + (columns.map(::quote) + params.map { quote(it.name) + " HIDDEN" }).joinToString(", ") + ")"

        /**
         * 파라미터 j 의 usable EQ 제약을 j 순서로 argv 1..k 에 배정 (omit). idxNum = 받은 파라미터 비트마스크.
         * 필수 파라미터가 빠진 계획은 거절하지 않고 비용을 크게 해서 받아 둔다 — 조인 순서상 다른 계획이 있으면 SQLite 가
         * 그쪽을 고르고, 정말 인자가 없으면 이 계획이 남아 filter 가 "missing argument" 오류를 낸다.
         */
        override fun bestIndex(info: IndexInfo) {
            var mask = 0
            var argv = 0
            var missingRequired = false
            params.forEachIndexed { j, p ->
                val c = info.constraints.firstOrNull { it.usable && it.op == ConstraintOp.EQ && it.column == columns.size + j }
                if (c != null) {
                    c.use(++argv, omit = true)
                    mask = mask or (1 shl j)
                } else if (p.default === TableParam.NoDefault) {
                    missingRequired = true
                }
            }
            info.idxNum = mask
            info.estimatedCost = if (missingRequired) 1e300 else 10.0
            info.estimatedRows = if (missingRequired) Long.MAX_VALUE / 2 else 100
        }

        override fun open(): VirtualCursor = Cursor()
    }

    private inner class Cursor : VirtualCursor {
        private var argValues: Array<Any?> = emptyArray()
        private var it: Iterator<Array<Any?>>? = null
        private var row: Array<Any?>? = null
        private var n = 0L

        override fun filter(idxNum: Int, idxStr: String?, args: FilterArgs) {
            var k = 0
            argValues = Array(params.size) { j ->
                if (idxNum and (1 shl j) != 0) args.value(k++)
                else {
                    val d = params[j].default
                    if (d === TableParam.NoDefault) throw VtabException(VtabException.ERROR, "$name: missing argument '${params[j].name}'")
                    d
                }
            }
            it = fn.rows(SqliteArgs(argValues)).iterator()
            n = 0
            advance()
        }

        private fun advance() {
            val i = it!!
            row = if (i.hasNext()) i.next() else null
            n++
        }

        override fun next() = advance()
        override val eof: Boolean get() = row == null
        override fun column(i: Int, ctx: ColumnContext): Any? =
            if (i < columns.size) row!!.getOrNull(i) else argValues[i - columns.size]
        override val rowid: Long get() = n
    }

    private companion object {
        fun quote(id: String) = "\"" + id.replace("\"", "\"\"") + "\""
    }
}

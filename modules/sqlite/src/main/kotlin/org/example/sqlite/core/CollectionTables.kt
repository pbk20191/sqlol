package org.example.sqlite.core

/*
 * 컬렉션 테이블 (BUILD.md §30) — Kotlin 컬렉션을 SQL 테이블로 (eponymous: 스키마에 흔적을 남기지 않음).
 *  - 읽기 전용 ([Iterable]): 스캔 때마다 원본을 다시 순회 (라이브 뷰). rowid = 순회 순서(1부터).
 *  - 쓰기 ([MutableMap]<Long, T>): rowid = 맵 키 (DELETE 중에도 안정적). `rowid = ?` 는 맵 조회로 내려보낸다.
 *    트랜잭션을 지킨다 — xUpdate 마다 되돌리기 로그를 남기고 ROLLBACK / ROLLBACK TO / 문장 단위 세이브포인트에서 되감는다.
 * 원본 컬렉션의 스레드 안전성은 호출측 책임 (여러 커넥션에 같은 컬렉션을 걸 수 있다).
 */

/** 컬렉션 원소 → 컬럼 값. [type] 은 선언 타입 (친화도용, 비워도 됨). */
class TableColumn<T>(val name: String, val type: String = "", val get: (T) -> Any?)

fun <T> column(name: String, type: String = "", get: (T) -> Any?): TableColumn<T> = TableColumn(name, type, get)

private fun schemaOf(columns: List<TableColumn<*>>): String =
    "CREATE TABLE x(" + columns.joinToString(", ") { "\"" + it.name.replace("\"", "\"\"") + "\" " + it.type } + ")"

internal class IterableTableModule<T>(
    private val source: Iterable<T>,
    private val columns: List<TableColumn<T>>,
) : VirtualTableModule {
    override fun connect(ctx: VtabContext, args: VtabArgs): VirtualTable = object : VirtualTable {
        override val schema = schemaOf(columns)

        override fun bestIndex(info: IndexInfo) {
            val n = (source as? Collection<*>)?.size ?: 1_000_000
            info.estimatedCost = n.toDouble() + 1
            info.estimatedRows = n.toLong()
        }

        override fun open(): VirtualCursor = object : VirtualCursor {
            private var it: Iterator<T> = emptyList<T>().iterator()
            private var cur: T? = null
            private var done = true
            private var n = 0L
            override fun filter(idxNum: Int, idxStr: String?, args: FilterArgs) { it = source.iterator(); n = 0; next() }
            override fun next() {
                done = !it.hasNext()
                if (!done) { cur = it.next(); n++ }
            }
            override val eof get() = done
            @Suppress("UNCHECKED_CAST")
            override fun column(i: Int, ctx: ColumnContext): Any? = columns[i].get(cur as T)
            override val rowid get() = n
        }
    }
}

internal class MapTableModule<T>(
    private val map: MutableMap<Long, T>,
    private val columns: List<TableColumn<T>>,
    private val toEntity: (List<Any?>) -> T,
) : VirtualTableModule {

    override fun connect(ctx: VtabContext, args: VtabArgs): VirtualTable = Table()

    /** 되돌리기 로그 1건: 키와 변경 전 상태. */
    private class Undo<T>(val key: Long, val existed: Boolean, val prev: T?)

    private inner class Table : VirtualTable {
        override val schema = schemaOf(columns)
        private val log = ArrayList<Undo<T>>()
        /** 세이브포인트 n → 그 시점의 로그 길이. */
        private val marks = sortedMapOf<Int, Int>()

        override fun bestIndex(info: IndexInfo) {
            val byRowid = info.constraints.firstOrNull { it.usable && it.column == -1 && it.op == ConstraintOp.EQ }
            if (byRowid != null) {
                byRowid.use(1, omit = true)
                info.idxNum = 1
                info.uniqueScan = true
                info.estimatedCost = 1.0
                info.estimatedRows = 1
            } else {
                info.estimatedCost = map.size.toDouble() + 1
                info.estimatedRows = map.size.toLong()
            }
        }

        override fun open(): VirtualCursor = object : VirtualCursor {
            /** 스냅숏 — 같은 문장이 순회 중에 맵을 바꿔도(ONEPASS UPDATE/DELETE) 순회가 깨지지 않는다. */
            private var rows: List<Pair<Long, T>> = emptyList()
            private var k = 0
            override fun filter(idxNum: Int, idxStr: String?, args: FilterArgs) {
                rows = if (idxNum == 1) {
                    val key = args.getLong(0)
                    map[key]?.let { listOf(key to it) } ?: emptyList()
                } else map.entries.map { it.key to it.value }
                k = 0
            }
            override fun next() { k++ }
            override val eof get() = k >= rows.size
            override fun column(i: Int, ctx: ColumnContext): Any? =
                if (ctx.noChange) VtabUpdate.Unchanged else columns[i].get(rows[k].second)
            override val rowid get() = rows[k].first
        }

        override fun update(op: VtabUpdate): Long? = when (op) {
            is VtabUpdate.Delete -> { remove(op.key as Long); null }
            is VtabUpdate.Insert -> {
                val key = (op.key as Long?) ?: ((map.keys.maxOrNull() ?: 0L) + 1)
                if (map.containsKey(key)) throw duplicate()
                put(key, toEntity(op.values))
                key
            }
            is VtabUpdate.Update -> {
                val oldKey = op.oldKey as Long
                val newKey = op.newKey as Long
                if (newKey != oldKey && map.containsKey(newKey)) throw duplicate()
                val old = map[oldKey]
                val values = op.values.mapIndexed { j, v -> if (v === VtabUpdate.Unchanged) old?.let(columns[j].get) else v }
                val entity = toEntity(values)
                remove(oldKey)
                put(newKey, entity)
                null
            }
        }

        /** 가상 테이블은 rowid 유일성을 스스로 지켜야 한다 (SQLite 가 검사하지 않음) — 덮어쓰기 = 조용한 데이터 손실. */
        private fun duplicate() = VtabException(VtabException.CONSTRAINT, "UNIQUE constraint failed: rowid")

        private fun remember(key: Long) { log += Undo(key, map.containsKey(key), map[key]) }
        private fun put(key: Long, v: T) { remember(key); map[key] = v }
        private fun remove(key: Long) { remember(key); map.remove(key) }

        private fun undoTo(size: Int) {
            while (log.size > size) {
                val u = log.removeAt(log.size - 1)
                @Suppress("UNCHECKED_CAST")
                if (u.existed) map[u.key] = u.prev as T else map.remove(u.key)
            }
        }

        override fun begin() { log.clear(); marks.clear() }
        override fun commit() { log.clear(); marks.clear() }
        override fun rollback() { undoTo(0); marks.clear() }
        override fun savepoint(n: Int) { marks.tailMap(n).clear(); marks[n] = log.size }
        override fun release(n: Int) { marks.tailMap(n).clear() }
        override fun rollbackTo(n: Int) { undoTo(marks[n] ?: 0); marks.tailMap(n + 1).clear() }
    }
}

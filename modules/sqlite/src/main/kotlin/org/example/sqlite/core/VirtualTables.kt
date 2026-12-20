package org.example.sqlite.core

import org.example.sqlite.lowlevel.*

/*
 * Java/Kotlin 으로 구현하는 SQLite 가상 테이블 (BUILD.md §30) — `sqlite3_module` 1:1 대응.
 *
 * 등록: [SqliteConnection.createModule]. 등록한 커넥션에서만 유효하다 (UDF 와 같은 규칙) — 스키마에 남은
 * `CREATE VIRTUAL TABLE` 을 모듈 없는 커넥션에서 쓰면 SQLite 의 "no such module" 오류.
 *
 * 스레드: 모든 메서드는 그 문장을 실행 중인 스레드(커넥션 워커의 caller)에서 불린다. 같은 커넥션 안에서는 동시 호출이 없다.
 * 제약: 메서드 안에서 같은 커넥션으로 SQL 을 실행하지 말 것 (지원하지 않음 — 계획 단계 재진입은 안전하지 않다).
 * 예외: 어떤 메서드든 던지면 그 문장이 SQL 오류로 끝난다 ([VtabException] 이면 그 rc, 아니면 SQLITE_ERROR).
 * 예외는 wasm 프레임을 관통하지 않는다.
 */

/** 모듈 = 테이블 팩토리. `CREATE VIRTUAL TABLE t USING name(args)` 또는 eponymous 사용(`SELECT * FROM name`) 때 불린다. */
interface VirtualTableModule {
    /**
     * CREATE VIRTUAL TABLE — 외부 영속 상태를 준비할 곳 (같은 커넥션에 SQL 실행은 불가). 기본 = [connect].
     * 이 메서드를 덮은 모듈은 eponymous(`SELECT * FROM 모듈이름`)로 쓸 수 없다 — SQLite 는 xCreate 와 xConnect 가 같을 때만 허용한다.
     */
    fun create(ctx: VtabContext, args: VtabArgs): VirtualTable = connect(ctx, args)

    /** 기존 테이블에 연결 (스키마를 읽을 때마다, eponymous 첫 사용 때). */
    fun connect(ctx: VtabContext, args: VtabArgs): VirtualTable
}

interface VirtualTable {
    /** `sqlite3_declare_vtab` 에 넘길 `CREATE TABLE x(...)` (HIDDEN 컬럼, `WITHOUT ROWID` 가능). */
    val schema: String

    /** 쿼리 계획. 이 계획을 쓸 수 없으면 [VtabConstraintException] — SQLite 가 다른 계획을 고른다. */
    fun bestIndex(info: IndexInfo)

    fun open(): VirtualCursor

    /** 커넥션이 이 테이블을 놓을 때 (close, 스키마 리셋). */
    fun disconnect() {}

    /** DROP TABLE. 기본 = [disconnect]. */
    fun destroy() = disconnect()

    /**
     * INSERT/UPDATE/DELETE. 기본 = 읽기 전용. rowid 테이블의 Insert 에서 key 가 null 이면 새 rowid 를 반환해야 한다.
     * WITHOUT ROWID 테이블이면 key 는 PRIMARY KEY 값이고 반환값은 무시된다.
     */
    fun update(op: VtabUpdate): Long? = throw VtabException(VtabException.READONLY, "read-only virtual table")

    fun begin() {}
    fun sync() {}
    fun commit() {}
    fun rollback() {}
    fun savepoint(n: Int) {}
    fun release(n: Int) {}
    fun rollbackTo(n: Int) {}

    /** ALTER TABLE RENAME. 던지면 ALTER 가 실패한다. */
    fun rename(newName: String) {}
}

interface VirtualCursor {
    /** 검색 시작. [idxNum]/[idxStr] = 고른 계획의 값, [args] = `Constraint.use` 로 고른 제약의 오른쪽 값 (argvIndex 순). */
    fun filter(idxNum: Int, idxStr: String?, args: FilterArgs)
    fun next()
    val eof: Boolean

    /** 현재 행의 컬럼 값. 반환 매핑은 UDF 와 같다 (null/정수/실수/String/ByteArray/BigDecimal…). */
    fun column(i: Int, ctx: ColumnContext): Any?

    /** rowid 테이블에서만 불린다 (WITHOUT ROWID 면 SQLite 가 부르지 않는다). */
    val rowid: Long get() = throw VtabException(VtabException.ERROR, "no rowid")

    fun close() {}
}

/** `CREATE VIRTUAL TABLE t USING module(a, b)` → arguments = [a, b] (공백 포함 원문 그대로). */
class VtabArgs(
    val moduleName: String,
    val databaseName: String,
    val tableName: String,
    val arguments: List<String>,
)

/** 테이블이 연결된 커넥션 문맥. 테이블이 쥐고 있다가 나중 메서드(update 등)에서도 쓸 수 있다. */
class VtabContext internal constructor(internal val env: CallbackEnv, internal val db: Int) {
    /** `sqlite3_vtab_config` — [VirtualTableModule.create]/[VirtualTableModule.connect] 안에서만. */
    fun config(option: VtabConfig, enabled: Boolean = true) {
        val rc = env.x.jvmVtabConfig(db, option.code, if (enabled) 1 else 0)
        if (rc != 0) throw VtabException(rc, "sqlite3_vtab_config($option) rc=$rc")
    }

    /** `sqlite3_vtab_on_conflict` — [VirtualTable.update] 안에서만 의미가 있다 ([VtabConfig.CONSTRAINT_SUPPORT] 필요). */
    fun onConflict(): ConflictMode = ConflictMode.of(env.x.sqlite3VtabOnConflict(db))
}

/** `sqlite3_vtab_config` 옵션. */
enum class VtabConfig(val code: Int) {
    /** INSERT/UPDATE 의 ON CONFLICT 모드를 테이블이 처리한다 ([VtabContext.onConflict]). */
    CONSTRAINT_SUPPORT(1),
    /** 신뢰할 수 없는 스키마(트리거·뷰)에서도 써도 안전하다. */
    INNOCUOUS(2),
    /** 트리거·뷰에서는 쓸 수 없다. */
    DIRECTONLY(3),
    /** 모든 스키마의 트랜잭션에 참여 (주로 쓰기 가능한 eponymous 테이블). */
    USES_ALL_SCHEMAS(4),
}

/** `sqlite3_vtab_on_conflict` 반환값. */
enum class ConflictMode(val code: Int) {
    ROLLBACK(1), IGNORE(2), FAIL(3), ABORT(4), REPLACE(5);

    internal companion object {
        fun of(code: Int): ConflictMode = entries.firstOrNull { it.code == code } ?: ABORT
    }
}

/** sqlite3_index_constraint.op */
enum class ConstraintOp(val code: Int) {
    EQ(2), GT(4), LE(8), LT(16), GE(32), MATCH(64), LIKE(65), GLOB(66), REGEXP(67),
    NE(68), ISNOT(69), ISNOTNULL(70), ISNULL(71), IS(72), LIMIT(73), OFFSET(74),
    /** 150 이상 = xFindFunction 으로 오버로드한 함수 (1차 범위 밖 — 들어오지 않는다). */
    FUNCTION(150);

    internal companion object {
        private val byCode = entries.associateBy { it.code }
        fun of(code: Int): ConstraintOp = byCode[code] ?: FUNCTION
    }
}

data class OrderTerm(val column: Int, val desc: Boolean)

/**
 * xBestIndex 입력/출력 — `sqlite3_index_info` 위의 뷰. **bestIndex 호출 안에서만 유효.**
 * 오프셋은 helpers.c 의 `_Static_assert` 와 짝.
 */
class IndexInfo internal constructor(internal val env: CallbackEnv, internal val p: Int) {
    private val mem get() = env.mem

    val constraints: List<Constraint> = run {
        val n = mem.readInt(p)
        val a = mem.readInt(p + 4)
        List(n) { i ->
            val c = a + 12 * i
            Constraint(this, i, mem.readInt(c), ConstraintOp.of(mem.read(c + 4).toInt() and 0xFF), mem.read(c + 5).toInt() != 0)
        }
    }

    val orderBy: List<OrderTerm> = run {
        val n = mem.readInt(p + 8)
        val a = mem.readInt(p + 12)
        List(n) { i -> OrderTerm(mem.readInt(a + 8 * i), mem.read(a + 8 * i + 4).toInt() != 0) }
    }

    /** `sqlite3_vtab_distinct` — 출력 순서/중복에 대한 쿼리의 요구. */
    val distinct: Distinct get() = Distinct.of(env.x.sqlite3VtabDistinct(p))

    /** 쿼리가 쓰는 컬럼 비트마스크 (63 이상은 비트 63 하나로). */
    val columnsUsed: Long get() = mem.readLong(p + 64)

    var idxNum: Int
        get() = mem.readInt(p + 20)
        set(v) = mem.writeI32(p + 20, v)

    /** xFilter 로 그대로 넘어가는 문자열 (sqlite3_mprintf 로 복사된다). */
    var idxStr: String?
        get() = mem.cstr(mem.readInt(p + 24))
        set(v) = VtabDispatch.withCStr(env, v) { s -> env.x.jvmIndexSetIdxstr(p, s) }

    var orderByConsumed: Boolean
        get() = mem.readInt(p + 32) != 0
        set(v) = mem.writeI32(p + 32, if (v) 1 else 0)

    var estimatedCost: Double
        get() = mem.readDouble(p + 40)
        set(v) = mem.writeF64(p + 40, v)

    var estimatedRows: Long
        get() = mem.readLong(p + 48)
        set(v) = mem.writeLong(p + 48, v)

    /** SQLITE_INDEX_SCAN_UNIQUE — 이 계획은 최대 한 행. */
    var uniqueScan: Boolean
        get() = mem.readInt(p + 56) and 1 != 0
        set(v) { val f = mem.readInt(p + 56); mem.writeI32(p + 56, if (v) f or 1 else f and 1.inv()) }
}

class Constraint internal constructor(
    private val info: IndexInfo,
    /** aConstraint 안의 위치 (sqlite3_vtab_* 함수의 iCons). */
    val index: Int,
    /** 컬럼 번호, -1 = rowid. */
    val column: Int,
    val op: ConstraintOp,
    val usable: Boolean,
) {
    /** 이 제약의 오른쪽 값을 xFilter 의 [argvIndex] 번째(1부터) 인자로 받는다. [omit] = SQLite 가 다시 검사하지 않음. */
    fun use(argvIndex: Int, omit: Boolean = false) {
        val u = info.env.mem.readInt(info.p + 16) + 8 * index
        info.env.mem.writeI32(u, argvIndex)
        info.env.mem.writeByte(u + 4, (if (omit) 1 else 0).toByte())
    }

    /** 오른쪽 값이 계획 시점에 알려진 상수면 그 값 (`sqlite3_vtab_rhs_value`), 아니면 null. */
    val rhsValue: Any? get() = VtabDispatch.withOut(info.env) { out ->
        if (info.env.x.sqlite3VtabRhsValue(info.p, index, out) == 0) VtabDispatch.decodeValue(info.env, info.env.mem.readInt(out)) else null
    }

    /** 이 제약 비교에 쓰이는 콜레이션 이름 (`sqlite3_vtab_collation`, 기본 "BINARY"). */
    val collation: String? get() = info.env.mem.cstr(info.env.x.sqlite3VtabCollation(info.p, index))

    /**
     * `col IN (...)` 를 xFilter 한 번에 받기 (`sqlite3_vtab_in`). true 면 [use] 로 argvIndex 를 정하고,
     * filter 에서 [FilterArgs.inValues] 로 값 목록을 읽는다. false = IN 이 아니거나 한 번에 처리할 수 없음.
     */
    fun useAsInList(): Boolean = info.env.x.sqlite3VtabIn(info.p, index, 1) != 0

    override fun toString(): String = "Constraint(#$index col=$column $op usable=$usable)"
}

/** `sqlite3_vtab_distinct` 반환값. */
enum class Distinct(val code: Int) {
    /** DISTINCT/GROUP BY 없음 — 행 순서는 ORDER BY 를 따라야 한다. */
    NONE(0),
    /** GROUP BY — 같은 값끼리 붙어만 있으면 된다. */
    GROUPED(1),
    /** DISTINCT — 중복 제거만 필요, 순서 무관. */
    DISTINCT(2),
    /** DISTINCT + ORDER BY. */
    DISTINCT_ORDERED(3);

    internal companion object {
        fun of(code: Int): Distinct = entries.firstOrNull { it.code == code } ?: NONE
    }
}

/** xFilter 인자 — [SqliteArgs] 와 같은 접근자 + IN 리스트. **filter 호출 안에서만 유효.** */
class FilterArgs internal constructor(values: Array<Any?>, private val env: CallbackEnv?, private val argv: Int) : SqliteArgs(values) {
    internal constructor(values: Array<Any?>) : this(values, null, 0)

    /** [Constraint.useAsInList] 로 받은 인자 [i] 의 값 목록 (`sqlite3_vtab_in_first/next`). */
    fun inValues(i: Int): List<Any?> {
        val e = env ?: return listOf(value(i))
        val list = mutableListOf<Any?>()
        val p = e.mem.readInt(argv + 4 * i)
        VtabDispatch.withOut(e) { out ->
            var rc = e.x.sqlite3VtabInFirst(p, out)
            while (rc == SQLITE_OK) {
                list += VtabDispatch.decodeValue(e, e.mem.readInt(out))
                rc = e.x.sqlite3VtabInNext(p, out)
            }
            if (rc != SQLITE_DONE) throw VtabException(rc, "sqlite3_vtab_in_first/next rc=$rc")
        }
        return list
    }
}

/** xColumn 문맥. */
class ColumnContext internal constructor(internal val env: CallbackEnv, internal val ctx: Int) {
    /**
     * UPDATE 가 이 컬럼을 바꾸지 않아 값이 필요 없다 (`sqlite3_vtab_nochange`). 이때 [VtabUpdate.Unchanged] 를 반환하면
     * 값을 계산하지 않고, 그 컬럼은 [VirtualTable.update] 에 [VtabUpdate.Unchanged] 로 들어온다.
     */
    val noChange: Boolean get() = env.x.sqlite3VtabNochange(ctx) != 0
}

/** xUpdate 요청. key = rowid 테이블이면 Long(Insert 에선 null 가능), WITHOUT ROWID 면 PRIMARY KEY 값. */
sealed class VtabUpdate {
    class Insert(val key: Any?, val values: List<Any?>) : VtabUpdate()
    class Update(val oldKey: Any?, val newKey: Any?, val values: List<Any?>) : VtabUpdate()
    class Delete(val key: Any?) : VtabUpdate()

    /** UPDATE 에서 바뀌지 않은 컬럼 값의 자리 (`sqlite3_value_nochange`). */
    object Unchanged {
        override fun toString() = "Unchanged"
    }
}

/** 가상 테이블 메서드에서 던지면 그 SQLite rc 로 문장이 끝난다. */
open class VtabException(val rc: Int, message: String) : RuntimeException(message) {
    companion object {
        const val ERROR = 1
        const val NOMEM = 7
        const val READONLY = 8
        const val CONSTRAINT = 19
        const val MISUSE = 21
    }
}

/** bestIndex: 이 계획은 쓸 수 없다 (SQLITE_CONSTRAINT) — SQLite 가 다른 조인 순서/계획을 고른다. */
class VtabConstraintException : RuntimeException("virtual table plan not usable")

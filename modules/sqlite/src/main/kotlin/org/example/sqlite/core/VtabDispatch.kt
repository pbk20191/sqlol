package org.example.sqlite.core

/**
 * 가상 테이블 호출 진입점 (BUILD.md §30) — helpers.c 트램펄린 → 브리지 `gc_vt` → host import `host.vt` → 여기.
 * [obj] 는 브리지 `$objs` 핸들에서 꺼낸 Java 객체: 모듈([VirtualTableModule]) / 테이블([VirtualTable]) / 커서([CursorBox]).
 * 반환 = SQLite rc (EOF 는 0/1). op 번호와 인자 배치는 helpers.c 와 짝 (계획 문서의 표).
 *
 * 메모리 소유권: 테이블·커서 구조체는 C 가 sqlite3_malloc/free. 여기서는 브리지 슬롯만 잡고 비운다 —
 * 테이블 = "등록" 슬롯(gc_fn_put / gc_udf_destroy, 커넥션 수명), 커서 = 일시 슬롯(gc_obj_put / gc_obj_drop).
 * 오류 메시지는 C 헬퍼가 sqlite3_mprintf 로 복사한다 (불변식 4).
 */
internal object VtabDispatch {
    const val CREATE = 1; const val CONNECT = 2; const val BEST_INDEX = 3; const val DISCONNECT = 4; const val DESTROY = 5
    const val OPEN = 6; const val CLOSE = 7; const val FILTER = 8; const val NEXT = 9; const val EOF = 10
    const val COLUMN = 11; const val ROWID = 12; const val UPDATE = 13; const val BEGIN = 14; const val SYNC = 15
    const val COMMIT = 16; const val ROLLBACK = 17; const val RENAME = 18; const val SAVEPOINT = 19
    const val RELEASE = 20; const val ROLLBACK_TO = 21

    private const val SQLITE_ERROR = 1
    private const val SQLITE_CONSTRAINT = 19

    /** jvm_vtab.h / jvm_vcursor.h 오프셋 (helpers.c `_Static_assert`). */
    private const val VTAB_H = 12
    private const val CURSOR_H = 4

    /**
     * 커서 + 미뤄 둔 오류. xEof 는 오류를 돌려줄 수 없어서, eof 가 던지면 "끝 아님"으로 답하고
     * 그 커서의 다음 호출(column/rowid/next)에서 같은 예외를 던진다 — 그 호출들은 rc 가 문장 오류로 이어진다.
     */
    internal class CursorBox(val cursor: VirtualCursor) {
        var pending: Throwable? = null
        fun rethrowPending() { pending?.let { pending = null; throw it } }
    }

    fun dispatch(env: CallbackEnv, obj: Any?, op: Int, a: Int, b: Int, c: Int, d: Int, e: Int): Int {
        // 슬롯 해제는 사용자 코드가 던져도 해야 하므로 따로 처리
        when (op) {
            DISCONNECT -> {
                try { (obj as VirtualTable).disconnect() } catch (t: Throwable) { if (t is VirtualMachineError) throw t }
                finally { env.x.gcUdfDestroy(env.mem.readInt(a + VTAB_H)) }
                return 0
            }
            CLOSE -> {
                try { (obj as CursorBox).cursor.close() } catch (t: Throwable) { if (t is VirtualMachineError) throw t }
                finally { env.x.gcObjDrop(env.mem.readInt(a + CURSOR_H)) }
                return 0
            }
            EOF -> {
                val box = obj as CursorBox
                if (box.pending != null) return 0
                return try {
                    if (box.cursor.eof) 1 else 0
                } catch (t: Throwable) {
                    if (t is VirtualMachineError) throw t
                    box.pending = t
                    0
                }
            }
        }
        return try {
            call(env, obj, op, a, b, c, d, e)
        } catch (t: Throwable) {
            if (t is VirtualMachineError) throw t
            fail(env, op, a, e, t)
        }
    }

    private fun call(env: CallbackEnv, obj: Any?, op: Int, a: Int, b: Int, c: Int, d: Int, e: Int): Int {
        val mem = env.mem
        when (op) {
            CREATE, CONNECT -> return connect(env, obj as VirtualTableModule, op == CREATE, a, b, c, d, e)
            BEST_INDEX -> (obj as VirtualTable).bestIndex(IndexInfo(env, b))
            DESTROY -> {
                (obj as VirtualTable).destroy()
                env.x.gcUdfDestroy(mem.readInt(a + VTAB_H))   // 성공했을 때만 (실패면 SQLite 가 테이블을 유지)
            }
            OPEN -> mem.writeI32(b, env.x.gcObjPut(CursorBox((obj as VirtualTable).open())))
            FILTER -> {
                val box = obj as CursorBox
                box.pending = null
                box.cursor.filter(b, mem.cstr(c), FilterArgs(env.gc.args(d, e), env, e))
            }
            NEXT -> (obj as CursorBox).also { it.rethrowPending() }.cursor.next()
            COLUMN -> {
                val box = obj as CursorBox
                box.rethrowPending()
                val v = box.cursor.column(c, ColumnContext(env, b))
                if (v !== VtabUpdate.Unchanged) env.result(b, v)   // Unchanged = 결과를 정하지 않음 → sqlite 가 "안 바뀜" 표시
            }
            ROWID -> {
                val box = obj as CursorBox
                box.rethrowPending()
                mem.writeLong(b, box.cursor.rowid)
            }
            UPDATE -> update(env, obj as VirtualTable, b, c, d)
            // 트랜잭션 훅 — SQLite 는 CREATE VIRTUAL TABLE 에서도 새 테이블을 트랜잭션에 넣어 부른다
            BEGIN -> (obj as VirtualTable).begin()
            SYNC -> (obj as VirtualTable).sync()
            COMMIT -> (obj as VirtualTable).commit()
            ROLLBACK -> (obj as VirtualTable).rollback()
            RENAME -> (obj as VirtualTable).rename(mem.cstr(b).orEmpty())
            SAVEPOINT -> (obj as VirtualTable).savepoint(b)
            RELEASE -> (obj as VirtualTable).release(b)
            ROLLBACK_TO -> (obj as VirtualTable).rollbackTo(b)
            else -> throw VtabException(SQLITE_ERROR, "virtual table op $op not supported")
        }
        return 0
    }

    /**
     * xUpdate: argc 1 = DELETE(argv[0]), argv[0] NULL = INSERT(argv[1], argv[2..]), 그 외 = UPDATE(argv[0] → argv[1], argv[2..]).
     * key 는 rowid 테이블이면 rowid, WITHOUT ROWID 면 PRIMARY KEY 값. INSERT 가 돌려준 rowid 는 *pRowid 로.
     */
    private fun update(env: CallbackEnv, table: VirtualTable, argc: Int, argv: Int, pRowid: Int) {
        val vals = env.gc.args(argc, argv)
        val op = when {
            argc == 1 -> VtabUpdate.Delete(vals[0])
            else -> {
                val cols = List(argc - 2) { i ->
                    if (env.x.sqlite3ValueNochange(env.mem.readInt(argv + 4 * (i + 2))) != 0) VtabUpdate.Unchanged else vals[i + 2]
                }
                if (env.x.sqlite3ValueType(env.mem.readInt(argv)) == TYPE_NULL) VtabUpdate.Insert(vals[1], cols)
                else VtabUpdate.Update(vals[0], vals[1], cols)
            }
        }
        val newRowid = table.update(op)
        if (op is VtabUpdate.Insert && newRowid != null) env.mem.writeLong(pRowid, newRowid)
    }

    /** xCreate/xConnect: 사용자 테이블 생성 → sqlite3_declare_vtab → 테이블 슬롯 핸들을 &jvm_vtab.h 에 기록. */
    private fun connect(env: CallbackEnv, module: VirtualTableModule, create: Boolean, db: Int, argc: Int, argv: Int, pH: Int, pzErr: Int): Int {
        val mem = env.mem
        val s = List(argc) { mem.cstr(mem.readInt(argv + 4 * it)).orEmpty() }
        val args = VtabArgs(s[0], s[1], s[2], s.drop(3))
        val ctx = VtabContext(env, db)
        val table = if (create) module.create(ctx, args) else module.connect(ctx, args)
        val rc = withCStr(env, table.schema) { p -> env.x.sqlite3DeclareVtab(db, p) }
        if (rc != 0) {
            val msg = mem.cstr(env.x.sqlite3Errmsg(db)) ?: "sqlite3_declare_vtab rc=$rc"
            try { table.disconnect() } catch (t: Throwable) { if (t is VirtualMachineError) throw t }
            withCStr(env, msg) { p -> env.x.jvmSetErrmsg(pzErr, p) }
            return rc
        }
        mem.writeI32(pH, env.gc.fnPutObject(table))
        return 0
    }

    private fun fail(env: CallbackEnv, op: Int, a: Int, pzErr: Int, t: Throwable): Int {
        if (t is VtabConstraintException) return SQLITE_CONSTRAINT
        val rc = (t as? VtabException)?.rc ?: SQLITE_ERROR
        val msg = t.message ?: t.javaClass.name
        when (op) {
            CREATE, CONNECT -> withCStr(env, msg) { p -> env.x.jvmSetErrmsg(pzErr, p) }
            CLOSE, FILTER, NEXT, EOF, COLUMN, ROWID -> withCStr(env, msg) { p -> env.x.jvmVtSetError(env.mem.readInt(a), p) }
            else -> withCStr(env, msg) { p -> env.x.jvmVtSetError(a, p) }
        }
        return rc
    }

    /** sqlite3_value* 하나 → 값 (브리지가 argv 배열 단위로 디코드하므로 1칸짜리 배열을 만들어 넘긴다). */
    fun decodeValue(env: CallbackEnv, v: Int): Any? = withOut(env) { p ->
        env.mem.writeI32(p, v)
        env.gc.args(1, p)[0]
    }

    /** 4바이트 출력 칸 (sqlite3_value** 등). 호출 뒤 해제. */
    inline fun <T> withOut(env: CallbackEnv, f: (Int) -> T): T {
        val p = env.x.malloc(4)
        try {
            env.mem.writeI32(p, 0)
            return f(p)
        } finally {
            env.x.free(p)
        }
    }

    /** NUL 종단 UTF-8 스크래치 (x.malloc — C 헬퍼가 sqlite3_mprintf 로 복사하므로 호출 뒤 바로 해제). null → 포인터 0. */
    inline fun <T> withCStr(env: CallbackEnv, s: String?, f: (Int) -> T): T {
        if (s == null) return f(0)
        val b = s.toByteArray(Charsets.UTF_8)
        val p = env.x.malloc(b.size + 1)
        try {
            env.mem.putBytes(p, b, nulTerminate = true)
            return f(p)
        } finally {
            env.x.free(p)
        }
    }
}

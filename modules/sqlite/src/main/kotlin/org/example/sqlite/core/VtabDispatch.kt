package org.example.sqlite.core

/**
 * 가상 테이블 호출 진입점 (BUILD.md §30) — helpers.c 트램펄린 → 브리지 `gc_vt` → host import `host.vt` → 여기.
 * [obj] 는 브리지 `$objs` 핸들에서 꺼낸 Java 객체 (op 에 따라 모듈/테이블/커서). 반환 = SQLite rc (EOF 는 0/1).
 * op 번호는 helpers.c 와 짝 — 계획 문서의 표.
 */
internal object VtabDispatch {
    const val CREATE = 1; const val CONNECT = 2; const val BEST_INDEX = 3; const val DISCONNECT = 4; const val DESTROY = 5
    const val OPEN = 6; const val CLOSE = 7; const val FILTER = 8; const val NEXT = 9; const val EOF = 10
    const val COLUMN = 11; const val ROWID = 12; const val UPDATE = 13; const val BEGIN = 14; const val SYNC = 15
    const val COMMIT = 16; const val ROLLBACK = 17; const val RENAME = 18; const val SAVEPOINT = 19
    const val RELEASE = 20; const val ROLLBACK_TO = 21

    @Suppress("UNUSED_PARAMETER")
    fun dispatch(env: CallbackEnv, obj: Any?, op: Int, a: Int, b: Int, c: Int, d: Int, e: Int): Int = SQLITE_ERROR

    private const val SQLITE_ERROR = 1
}

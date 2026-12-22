package org.example.sqlite.core

/** SQLite 결과 코드 */
internal const val SQLITE_OK = 0
internal const val SQLITE_BUSY = 5
internal const val SQLITE_INTERRUPT = 9
internal const val SQLITE_LOCKED = 6
internal const val SQLITE_NOMEM = 7
internal const val SQLITE_PROTOCOL = 15
internal const val SQLITE_ROW = 100
internal const val SQLITE_DONE = 101

/** sqlite3_column_type 저장 클래스 */
internal const val TYPE_INTEGER = 1
internal const val TYPE_FLOAT = 2
internal const val TYPE_TEXT = 3
internal const val TYPE_BLOB = 4
internal const val TYPE_NULL = 5

/** sqlite3_bind_text/blob 의 destructor 인자. ((sqlite3_destructor_type)-1) = 즉시 복사 */
internal const val SQLITE_TRANSIENT = -1

/** sqlite3_create_function eTextRep / 플래그 */
internal const val SQLITE_UTF8 = 1
internal const val SQLITE_DETERMINISTIC = 0x800

/*
 * 타입 있는 옵션 값 (구조 정리 §20). 내부 비트 플래그는 `@JvmInline value class` (박싱 없음 — Java 에서 보이지 않는 내부 전용),
 * 종류가 닫혀 있는 값은 enum (Java 에서도 그대로 쓰인다 — JDBC 어댑터가 [FunctionKind] 를 쓴다).
 */

/** `sqlite3_open_v2` 플래그 (SQLITE_OPEN_*). */
@JvmInline
internal value class OpenFlags(val bits: Int) {
    infix fun or(o: OpenFlags) = OpenFlags(bits or o.bits)

    companion object {
        val READONLY = OpenFlags(0x1)
        val READWRITE = OpenFlags(0x2)
        val CREATE = OpenFlags(0x4)
        /** 커넥션 뮤텍스를 만들지 않는다 (SQLite 의 multi-thread 모드) — 한 커넥션의 직렬화는 [SqliteWorker.run] 의 락이 맡는다 (§61). */
        val NOMUTEX = OpenFlags(0x8000)
        /** sqlite3_open 과 같은 기본 (READWRITE | CREATE). */
        val DEFAULT = READWRITE or CREATE
    }
}

/** `sqlite3_create_function` 의 eTextRep + 함수 플래그 (SQLITE_UTF8, SQLITE_DETERMINISTIC, …). */
@JvmInline
value class FunctionFlags(val bits: Int) {
    infix fun or(o: FunctionFlags) = FunctionFlags(bits or o.bits)

    companion object {
        val UTF8 = FunctionFlags(SQLITE_UTF8)
        val DETERMINISTIC = FunctionFlags(SQLITE_DETERMINISTIC)
    }
}

/** 등록할 SQL 함수의 종류 — 어떤 콜백(xFunc / xStep+xFinal / +xValue+xInverse)을 거는지 정한다. */
enum class FunctionKind { SCALAR, AGGREGATE, WINDOW }

/** `sqlite3_carray_bind` 의 원소 타입 (SQLITE_CARRAY_*). */
internal enum class CarrayType(val code: Int) { INT64(1), DOUBLE(2), TEXT(3) }

/**
 * BUSY(5)/PROTOCOL(15) 같은 일시적 rc 재시도 정책 — 첫 시도부터 [WINDOW_MS] 안에서만, 사이마다 [SLEEP_MS].
 * 각 시도 안에서 SQLite busy handler 가 busy_timeout 만큼 이미 기다린다. [SqliteWorker.Session] 과 [WorkerDbPort] 가 공유.
 */
internal object RetryPolicy {
    const val WINDOW_MS = 1000L
    const val SLEEP_MS = 5L
}

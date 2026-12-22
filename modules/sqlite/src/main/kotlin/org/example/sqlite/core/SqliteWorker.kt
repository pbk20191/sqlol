package org.example.sqlite.core

import org.example.sqlite.lowlevel.*

import run.endive.runtime.Memory
import com.example.wasm.JvmVfsModule_ModuleExports
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** rc + 첫 행 첫 컬럼 (정수/텍스트). 행 없으면 0L/"". rc!=0 이면 text 에 errmsg. */
internal class SqlResult(val rc: Int, val long: Long, val text: String)

/**
 * SQLite 워커 — **park-carrier 직접 실행 모델** (§9.2). [SqliteWal]/[SqliteConnection]/[WorkerDbPort] 공유 코어.
 *
 * 워커 = 잠든 wasm pthread([JvmVfsRuntime.ChildModule] — 정체성 캐리어) + 그 child 의 WAL 커넥션
 * 1개([Session]). **호출은 caller 스레드가 [run] 으로 직접** 한다 — 큐/future 마샬링 없음.
 * child 의 __stack_pointer 가 공유 자원이므로 per-child 락이 호출을 직렬화한다
 * (JDBC 의 "한 커넥션 = 한 실행 스트림" 시맨틱과 일치). 콜백(UDF 등)은 그 caller 스레드에서
 * 재진입으로 돈다 — sqlite4j 와 동일 모니터 시맨틱.
 */
internal class SqliteWorker private constructor(
    private val rt: JvmVfsRuntime,
    /** null = 스레드 없는 전문화 런타임(§27) — 커넥션이 main 인스턴스에서 직접 돈다. */
    private val child: JvmVfsRuntime.ChildModule?,
    private val session: Session,
    /**
     * per-child 직렬화 — child 의 `__stack_pointer` 는 하나라 동시 진입 금지. 재진입 가능해야 한다: UDF/훅 콜백이
     * step 안에서 같은 커넥션으로 SQL 을 다시 실행할 수 있다. SQLite 의 커넥션 뮤텍스는 끄므로(§61) 이 락이 유일한 직렬화다. 커넥션별 런타임(child 없음)에선 main 인스턴스의 [JvmVfsRuntime.mainLock].
     */
    private val lock: ReentrantLock = ReentrantLock(),
) {
    /**
     * 런타임 로드 확장(§28)을 이 커넥션에 붙인다 — 이 child 의 테이블·sqlite3 export 에 묶은 확장 인스턴스를 만들고
     * 진입점을 이 커넥션의 sqlite3* 로 부른다. 확장 인스턴스는 이 child 에서만 불린다 (그 child 의 락 아래).
     */
    internal fun attachExtension(ext: WasmExtension): Int = run { s ->
        // 커넥션별 런타임(§36)은 child 없이 main 에서 돈다 → 확장은 main 인스턴스(같은 스레드 빌드)에 묶는다
        val a = ext.attach(child?.instance ?: rt.main, s.x, rt.mem, s.db)
        if (a.staticData != 0) extStatic += a.staticData
        a.rc
    }

    /** 붙인 확장들의 정적 데이터 블록 (공유 선형 메모리의 malloc) — db 를 닫은 뒤 free. [lock] 아래에서만. */
    private val extStatic = ArrayList<Int>()

    /**
     * 실행 중 문장 중단 (`sqlite3_interrupt`) — 워커 락을 거치지 않는다 (실행 중인 step 을 풀어야 하므로).
     * 닫기와는 [dbGate] 로 배타: 닫힌 뒤(`sqlite3_close` 로 db 가 해제된 뒤)엔 아무것도 안 한다 — 전엔 cancel 과 close 가
     * 겹치면 해제된(공유 모드면 남의 것이 된) 메모리에 썼다 (리뷰 2026-12-19).
     */
    fun interrupt() {
        dbGate.withLock { if (!closed.get()) rt.interruptDb(session.db) }
    }

    /** [interrupt] 와 닫기의 배타 — 닫기가 closed 를 세우는 순간을 interrupt 가 건너뛰지 못하게. */
    private val dbGate = ReentrantLock()

    private val closed = AtomicBoolean(false)

    val isClosed: Boolean get() = closed.get()

    /**
     * [fn] 을 이 워커의 [Session] 에 대해 **이 스레드에서** 실행 (per-child 직렬화).
     * 재진입(UDF·훅·forEachRow 콜백 안에서 같은 커넥션으로 SQL) 허용 — SQLite 자체가 허용하고 JDBC 가 쓰는 패턴.
     * 캐시 stmt 는 [Session.lease] 로 빌려 써서, 바깥 호출이 step 중인 stmt 를 안쪽이 reset/finalize 하지 않는다 (§24).
     */
    fun <T> run(fn: (Session) -> T): T = lock.withLock {
        check(!closed.get()) { "worker closed" }
        fn(session)
    }

    /** SQL 1건 편의 표면 — [Session.run] 직접 호출. [params] = ?-바인딩 값 (1-based 순서). */
    fun run(sql: String, isQuery: Boolean, params: List<Any?> = emptyList()): SqlResult =
        run { s -> s.run(sql, isQuery, params) }

    private fun tryLockUninterruptibly(time: Long, unit: TimeUnit): Boolean {
        val deadline = System.nanoTime() + unit.toNanos(time)
        var interrupted = false
        try {
            while (true) {
                try {
                    return lock.tryLock(maxOf(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /**
     * 종료: 커넥션 close(guest) → child 정리. 멱등.
     * in-flight 호출은 락으로 대기한다 — 1초 안에 안 끝나면 [interrupt] 로 실행 중 문장을 중단시키고 더 기다린다.
     * 그래도 못 잡으면 예외: 워커는 닫히지 않은 그대로라 호출자는 나중에 다시 닫을 수 있다.
     */
    fun stop() {
        // 인터럽트된 스레드도 닫을 수 있어야 한다 (§49) — 기다림은 인터럽트로 끊지 않고 플래그만 되살린다
        if (!tryLockUninterruptibly(1, TimeUnit.SECONDS)) {
            interrupt()
            check(tryLockUninterruptibly(60, TimeUnit.SECONDS)) {
                "워커 종료 대기 초과 — 실행 중 문장을 중단시켰지만 끝나지 않았다; workerErrors=${rt.workerErrors}"
            }
        }
        try {
            if (!dbGate.withLock { closed.compareAndSet(false, true) }) return
            session.close()
            // 확장의 xDestroy 등은 sqlite3_close 안에서 끝났다 → 이제 정적 데이터를 돌려준다
            extStatic.forEach { session.x.free(it) }
            extStatic.clear()
            child?.let { rt.closeChild(it) }
        } finally {
            lock.unlock()
        }
    }

    companion object {
        private const val SQL_BUF = 4096
        private const val STMT_CACHE = 64

        /**
         * 워커 1개 spawn + open/WAL/warmup — **전부 caller 스레드에서 동기로** (실패는 원인 예외 그대로 —
         * rc 보존 [SqliteNativeException] 포함). 직렬화는 유일한 호출자 [JvmVfsRuntime.newWorker] 가 맡는다.
         */
        internal fun spawn(rt: JvmVfsRuntime, guestPath: String, openFlags: OpenFlags): SqliteWorker {
            val child = rt.spawnPthread()
            try {
                return SqliteWorker(rt, child, openSession(rt, child.exports, guestPath, openFlags))
            } catch (t: Throwable) {
                runCatching { rt.closeChild(child) }
                throw t
            }
        }

        /** 커넥션별 런타임(§36): child 없이 main 인스턴스 위에 커넥션, 락은 main 의 것. 호출측이 mainLock 을 쥔다. */
        internal fun direct(rt: JvmVfsRuntime, guestPath: String, openFlags: OpenFlags): SqliteWorker =
            SqliteWorker(rt, null, openSession(rt, rt.exports, guestPath, openFlags), rt.mainLock)

        private fun openSession(rt: JvmVfsRuntime, x: JvmVfsModule_ModuleExports, guestPath: String, openFlags: OpenFlags): Session {
            val s = Session(x, rt.mem, guestPath, openFlags)
            try {
                s.exec("PRAGMA journal_mode=WAL")   // readonly/:memory: 면 거부돼도 무해 (rc 무시)
                // WAL 공식 권장 조합: NORMAL 은 커밋마다 fsync 하지 않고 checkpoint 에서만 sync.
                s.exec("PRAGMA synchronous=NORMAL")
                s.exec("PRAGMA busy_timeout=5000")
                rt.installProgress(s.x, s.db)   // §49 인터럽트 확인 + §23 양보
                rt.installExtensions(s.x, s.db)   // §47 정적 링크 확장
                check(s.run("SELECT 1", isQuery = true).long == 1L) { "warmup 실패" }
                return s
            } catch (t: Throwable) {
                s.close()
                throw t
            }
        }
    }

    /**
     * 워커가 소유한 커넥션 1개에 대한 간이 C API — [run] 클로저가 받는 실행 컨텍스트.
     * **per-child 락 하 단일 스레드** (동시 접근 없음). 생성 = open (실패 시 예외).
     *
     * 클로저용 표면: 고수준 [run]/[exec]/[query] + 저수준 [x]/[mem]/[db]/[sqlPtr]
     * (향후 바인딩/ResultSet 이 prepare→bind→step→column 을 여기서 조립).
     *
     * 공유메모리 접근은 stateless 벌크 Memory(ByteArrayMemory) 전제로 벌크 사용 가능 (§9.1 함정 3 —
     * position 레이스는 Memory 구현에서 근원 해소). SQL/포인터 슬롯은 생성 시 1회 할당하는 고정 버퍼 재사용 —
     * 부하 중 JVM 발 malloc 0.
     */
    internal class Session constructor(
        val x: JvmVfsModule_ModuleExports,
        val mem: Memory,
        guestPath: String,
        openFlags: OpenFlags = OpenFlags.DEFAULT,
    ) {
        private val pp = x.malloc(4)        // stmt/db 포인터 out-슬롯
        private var buf = x.malloc(SQL_BUF) // sql cstr — 부족 시 2배 성장 (DBMetaData 류 5KB+ SQL)
        private var bufCap = SQL_BUF

        /** 워커 소유 sqlite3* — 클로저가 raw export 호출 시 db 핸들로 사용. */
        val db: Int

        init {
            // NOMUTEX (§61): 이 db 를 쓰는 호출은 전부 [run] 의 락 아래다. 그 락을 거치지 않고 db 를 건드리는 코드를 넣으면 안 된다
            // (유일한 예외 = 뮤텍스를 쓰지 않는 sqlite3_interrupt).
            val rc = x.sqlite3OpenV2(sqlPtr(guestPath), pp, (openFlags or OpenFlags.NOMUTEX).bits, 0)
            db = mem.readInt(pp)
            if (rc != 0) throw SqliteNativeException(rc, "sqlite3_open($guestPath) rc=$rc")
        }

        /** [s] 를 SQL 버퍼에 NUL-종단 cstr 로 써넣고 포인터 반환 (다음 호출 시 덮어씀). */
        fun sqlPtr(s: String): Int {
            val b = s.toByteArray(Charsets.UTF_8)
            if (b.size >= bufCap) {
                x.free(buf)
                bufCap = maxOf(b.size + 1, bufCap * 2)
                buf = x.malloc(bufCap)
                if (buf == 0) { bufCap = 0; throw SqliteNativeException(SQLITE_NOMEM, "SQL 버퍼 malloc($bufCap) 실패") }
            }
            mem.putBytes(buf, b, nulTerminate = true)
            return buf
        }

        /**
         * prepared statement LRU 캐시 (sql → stmt). 워커 전용이라 동시성 없음. 반복 SQL 의 파싱/플래닝 제거.
         * 바인딩 API 가 없어 사용자가 값을 보간하면 SQL 이 전부 고유해질 수 있으므로 상한 필수
         * (무제한이면 stmt 가 wasm 메모리에 무한 누적). 초과 시 가장 오래 안 쓴 stmt 를 finalize.
         */
        private val stmts = object : LinkedHashMap<String, Int>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>): Boolean {
                if (size <= STMT_CACHE) return false
                // 바깥 호출이 step 중인 stmt 는 지금 finalize 하면 use-after-free → 반납 때 finalize
                if (eldest.value in leased) orphans += eldest.value else x.sqlite3Finalize(eldest.value)
                return true
            }
        }

        /** 지금 실행 중(빌려 간) stmt — 재진입한 안쪽 호출이 같은 SQL 을 쓰면 캐시 밖 임시 stmt 를 받는다. */
        private val leased = HashSet<Int>()
        /** 빌려 간 동안 캐시에서 밀려났거나 임시로 만든 stmt — [release] 가 finalize. */
        private val orphans = HashSet<Int>()

        /**
         * 캐시 stmt 를 빌린다 (성공 = stmt > 0, 실패 = 음수 rc). 반드시 reset 뒤 [release].
         * 같은 SQL 의 캐시 stmt 를 바깥 호출이 쓰는 중이면(재진입) 새로 prepare 한 임시 stmt.
         */
        private fun lease(sql: String): Int {
            val cached = stmts[sql]
            if (cached != null && cached !in leased) { leased += cached; return cached }
            val prc = x.sqlite3PrepareV2(db, sqlPtr(sql), -1, pp, 0)
            val fresh = mem.readInt(pp)
            if (prc != SQLITE_OK) return -prc
            if (fresh == 0) return -1
            if (cached == null) stmts[sql] = fresh else orphans += fresh
            leased += fresh
            return fresh
        }

        private fun release(st: Int) {
            leased -= st
            if (orphans.remove(st)) x.sqlite3Finalize(st)
        }

        /**
         * 사용자 소유 stmt registry (LRU 캐시 밖 — [SqlitePreparedStatement] 의 백엔드).
         * 수명: [prepareUser] ~ [finalizeUser], 잔존분은 [close] 가 정리 (커넥션이 먼저 닫혀도 누수 없음).
         * 동시에 use-after-finalize 가드: [runUser] 는 등록 여부를 먼저 확인한다 (dangling ptr step 방지).
         */
        private val userStmts = LinkedHashSet<Int>()

        /** 텍스트/블롭 바인딩용 스크래치 (워커 전용, 2배 성장). TRANSIENT 바인드라 호출 직후 재사용 가능. */
        private var bindBuf = 0
        private var bindCap = 0

        private fun scratch(n: Int): Int {
            if (bindBuf == 0 || n > bindCap) {
                if (bindBuf != 0) x.free(bindBuf)
                bindCap = maxOf(n, bindCap * 2, SQL_BUF)
                bindBuf = x.malloc(bindCap)
            }
            return bindBuf
        }

        fun close() {
            userStmts.forEach { x.sqlite3Finalize(it) }
            userStmts.clear()
            stmts.values.forEach { x.sqlite3Finalize(it) }
            stmts.clear()
            orphans.forEach { x.sqlite3Finalize(it) }
            orphans.clear(); leased.clear()
            if (bindBuf != 0) { x.free(bindBuf); bindBuf = 0 }
            x.free(buf)
            x.free(pp)
            x.sqlite3CloseV2(db)
        }

        fun exec(sql: String): Int = x.sqlite3Exec(db, sqlPtr(sql), 0, 0, 0)

        /** ?-파라미터 1개 바인딩 (1-based) — rc 반환. [WorkerDbPort] 의 개별 bind_* 절단면도 이걸 쓴다. */
        fun bindOne(st: Int, i: Int, v: Any?): Int = when (v) {
            null -> x.sqlite3BindNull(st, i)
            is Long -> x.sqlite3BindInt64(st, i, v)
            is Int -> x.sqlite3BindInt64(st, i, v.toLong())
            is Boolean -> x.sqlite3BindInt64(st, i, if (v) 1L else 0L)
            is Double -> x.sqlite3BindDouble(st, i, v)
            is Float -> x.sqlite3BindDouble(st, i, v.toDouble())
            is String -> {
                val b = v.toByteArray(Charsets.UTF_8)
                val p = scratch(b.size)
                mem.putBytes(p, b)
                x.sqlite3BindText(st, i, p, b.size, SQLITE_TRANSIENT)
            }
            is ByteArray -> {
                val p = scratch(v.size)
                mem.putBytes(p, v)
                x.sqlite3BindBlob(st, i, p, v.size, SQLITE_TRANSIENT)
            }
            else -> throw IllegalArgumentException("바인딩 불가 타입: ${v?.let { it::class.simpleName }} (인덱스 $i)")
        }

        /** ?-파라미터 전체 바인딩 (1-based). 빈 리스트면 no-op. */
        fun bindAll(st: Int, params: List<Any?>) {
            params.forEachIndexed { i0, v ->
                val rc = bindOne(st, i0 + 1, v)
                check(rc == 0) { "bind[${i0 + 1}] rc=$rc (${errmsg(rc)})" }
            }
        }

        /**
         * 캐시된 stmt 로 1회 실행 — rc + 첫 행 첫 컬럼 캡처 (행 없으면 0L/"").
         * prepare 는 SQL 당 1회, 이후 reset+step 재사용. 스키마 변경은 prepare_v2 가 내부 재컴파일로 흡수.
         * [params] 바인딩 시 SQL 텍스트가 상수가 되므로 캐시 적중 100% — 실행 후 clear_bindings 로
         * 같은 SQL 의 비바인딩 재사용에 값이 새지 않게 한다.
         */
        fun query(sql: String, params: List<Any?> = emptyList()): SqlResult {
            val st = lease(sql)
            if (st < 0) return SqlResult(-st, 0L, errmsg(-st))
            return try {
                bindAll(st, params)
                stepCapture(st)
            } finally {
                x.sqlite3Reset(st)   // finalize 대신 reset — 다음 사용을 위해 보존
                if (params.isNotEmpty()) x.sqlite3ClearBindings(st)
                release(st)
            }
        }

        /** step 1회 + 첫 행 첫 컬럼 캡처 — [query]/[runUser] 공용 (행 없으면 0L/""). */
        private fun stepCapture(st: Int): SqlResult = when (val src = x.sqlite3Step(st)) {
            SQLITE_ROW -> SqlResult(0, x.sqlite3ColumnInt64(st, 0), mem.cstr(x.sqlite3ColumnText(st, 0)).orEmpty())
            SQLITE_DONE -> SqlResult(0, 0L, "")
            else -> SqlResult(src, 0L, errmsg(src))
        }

        /**
         * 일시적 rc(BUSY/PROTOCOL) 재시도 루프 — [attempt] 가 null 을 반환하면 잠깐 재운 뒤 재시도.
         * - 시간 기준: 첫 시도부터 [RetryPolicy.WINDOW_MS] 안에서만 다시 한다. 시도마다 SQLite busy handler 가 이미
         *   busy_timeout 만큼 기다렸으므로 횟수로 세면 (전: 200회 × 5초) 락을 수 분씩 쥔다.
         * - 트랜잭션 안(autocommit 꺼짐)이면 다시 하지 않는다: 같은 문장을 되풀이해도 스냅샷이 그대로라 풀리지 않고
         *   (BUSY_SNAPSHOT), 트랜잭션을 어떻게 정리할지는 호출자 몫이다.
         * 소진 시 rc 보존 [SqliteNativeException] (JDBC 가 SQLITE_BUSY 로 매핑 가능 —
         * 프로그래밍 오류가 아니라 런타임 경합 고갈이므로 IllegalStateException 이 아니다).
         */
        private inline fun <T : Any> retryBusy(what: String, attempt: () -> T?): T {
            val t0 = System.nanoTime()
            val deadline = t0 + RetryPolicy.WINDOW_MS * 1_000_000
            var tries = 0
            while (true) {
                tries++
                attempt()?.let { return it }
                if (x.sqlite3GetAutocommit(db) == 0 || System.nanoTime() > deadline) break
                // §49: 인터럽트된 스레드는 다시 하지 않는다 (sleep 이 InterruptedException 으로 플래그를 지우지도 않게)
                if (Thread.currentThread().isInterrupted) throw SqliteNativeException(SQLITE_INTERRUPT, "interrupted: $what")
                Thread.sleep(RetryPolicy.SLEEP_MS)
            }
            throw SqliteNativeException(SQLITE_BUSY,
                "BUSY/PROTOCOL 지속: $what (${tries}회, ${(System.nanoTime() - t0) / 1_000_000}ms)")
        }

        /** rc!=0 일 때 진단 메시지 (정상 경로 비용 0). */
        fun errmsg(rc: Int): String =
            if (rc == 0) "" else runCatching { mem.cstr(x.sqlite3Errmsg(db)).orEmpty() }.getOrDefault("?")

        /**
         * 일시적 rc(BUSY(5) = 락 경합, PROTOCOL(15) = WAL 락 프로토콜 내부 재시도 고갈)는 단일 문장일 때만 [retryBusy] 로 다시.
         * 다중 문장(sqlite3_exec)은 다시 하지 않고 rc 를 돌려준다 — 앞 문장이 이미 autocommit 됐을 수 있어
         * 통째로 다시 하면 `INSERT a; INSERT b` 가 a 를 두 번 넣는다 (리뷰 2026-12-19).
         */
        fun run(sql: String, isQuery: Boolean, params: List<Any?> = emptyList()): SqlResult {
            // DML/DDL(비쿼리)도 단일 문장이면 캐시된 stmt 경로 — 반복 INSERT 의 prepare 낭비 제거.
            // 다중 문장(';')은 prepare 가 첫 문장만 보므로 sqlite3_exec 폴백 — 단 바인딩은 stmt 전용이라
            // params 가 있으면 무조건 stmt 경로 (다중 문장+바인딩 조합은 비지원: 첫 문장만 실행됨).
            val cacheable = isQuery || params.isNotEmpty() || !sql.contains(';')
            if (!cacheable) return SqlResult(exec(sql), 0L, "")
            return retryBusy(sql) {
                val r = query(sql, params)
                if (r.rc == SQLITE_BUSY || r.rc == SQLITE_PROTOCOL) null else r
            }
        }

        /**
         * stmt 를 끝까지 step 하며 **전 행 디코드** — [queryRows]/[runUserRows] 공용 코어스닝 경로
         * (태스크 1건 = 결과 전체: 행당 큐 왕복 없음, 단일 태스크라 스냅샷 원자적, 워크스틸링 안전).
         * 값은 storage class 그대로: INTEGER→Long, FLOAT→Double, TEXT→String, BLOB→ByteArray, NULL→null.
         * @return null = BUSY(5)/PROTOCOL(15) — 호출측이 reset 후 재시도 (중간 행까지 갔어도 통째로 다시).
         */
        private fun decodeRows(st: Int): List<SqliteRow>? {
            val n = x.sqlite3ColumnCount(st)
            val cols = List(n) { mem.cstr(x.sqlite3ColumnName(st, it)).orEmpty() }
            val rows = ArrayList<SqliteRow>()
            while (true) {
                when (val src = x.sqlite3Step(st)) {
                    SQLITE_ROW -> rows += SqliteRow(cols, Array(n) { i ->
                        when (x.sqlite3ColumnType(st, i)) {
                            TYPE_INTEGER -> x.sqlite3ColumnInt64(st, i)
                            TYPE_FLOAT -> x.sqlite3ColumnDouble(st, i)
                            // column_bytes 는 column_text/blob **뒤에** 호출 (sqlite 규약 — 변환 후 길이)
                            TYPE_TEXT -> mem.packedText(x.jvmColumnText(st, i)).orEmpty()
                            TYPE_BLOB -> mem.bytesAt(x.sqlite3ColumnBlob(st, i), x.sqlite3ColumnBytes(st, i))
                            else -> null   // TYPE_NULL
                        }
                    })
                    SQLITE_DONE -> return rows
                    SQLITE_BUSY, SQLITE_PROTOCOL -> return null
                    else -> error("query rc=$src (${errmsg(src)})")
                }
            }
        }

        /** 이 child 위의 WasmGC 브리지 (지연 생성) — [queryRowsGc]/[forEachRow] 용. */
        val gc: GcBridge by lazy(LazyThreadSafetyMode.PUBLICATION) { GcBridge(x) }   // 모니터 없이

        /**
         * [lease] 의 예외 버전 — BUSY/PROTOCOL 은 null (호출측 [retryBusy] 가 재시도). 빈 SQL(stmt 0)은 -1(SQLITE_ERROR).
         */
        private fun cachedStmt(sql: String): Int? {
            val st = lease(sql)
            if (st > 0) return st
            val prc = -st
            if (prc == SQLITE_BUSY || prc == SQLITE_PROTOCOL) return null
            error("prepare rc=$prc (${errmsg(prc)}): $sql")
        }

        /**
         * [queryRows] 와 같은 결과를 **WasmGC 경로**로 — step/column 루프 전체가 wasm(AOT) 안에서 돌고
         * 행은 GC 배열(JVM 객체)로 한 번에 나온다. 컬럼당 export 왕복·linear memory 스테이징 없음.
         */
        fun queryRowsGc(sql: String, params: List<Any?> = emptyList()): List<SqliteRow> = retryBusy(sql) {
            val st = cachedStmt(sql) ?: return@retryBusy null
            try {
                bindAll(st, params)
                val cols = columnNames(st)
                val (rc, rows) = gc.collect(st)
                when (rc) {
                    SQLITE_DONE -> rows.map { SqliteRow(cols, it) }
                    SQLITE_BUSY, SQLITE_PROTOCOL -> null
                    else -> error("query rc=$rc (${errmsg(rc)})")
                }
            } finally {
                x.sqlite3Reset(st)
                if (params.isNotEmpty()) x.sqlite3ClearBindings(st)
                release(st)
            }
        }

        /**
         * 스트리밍 SELECT — 행마다 [f] 호출 (false 반환 시 중단). wasm step 루프가 typed function ref
         * (call_ref)로 호스트 싱크를 부른다. BUSY 재시도는 하지 않는다 (이미 소비한 행을 되돌릴 수 없으므로).
         * @return 전달한 행 수
         */
        fun forEachRow(sql: String, params: List<Any?>, f: (SqliteRow) -> Boolean): Int {
            val st = cachedStmt(sql) ?: throw SqliteNativeException(SQLITE_BUSY, "prepare busy: $sql")
            var n = 0
            try {
                bindAll(st, params)
                val cols = columnNames(st)
                val rc = gc.forEach(st) { vals -> n++; f(SqliteRow(cols, vals)) }
                if (rc != SQLITE_DONE && rc != SQLITE_ROW) throw SqliteNativeException(rc, "query rc=$rc (${errmsg(rc)}): $sql")
                return n
            } finally {
                x.sqlite3Reset(st)
                if (params.isNotEmpty()) x.sqlite3ClearBindings(st)
                release(st)
            }
        }

        private fun columnNames(st: Int): List<String> =
            List(x.sqlite3ColumnCount(st)) { mem.cstr(x.sqlite3ColumnName(st, it)).orEmpty() }

        /** 다중 행/열 SELECT — LRU 캐시 stmt + 바인딩 + 전 행 materialize. 오류는 예외 (rc 채널 없음). */
        fun queryRows(sql: String, params: List<Any?> = emptyList()): List<SqliteRow> = retryBusy(sql) {
            val st = cachedStmt(sql) ?: return@retryBusy null
            try {
                bindAll(st, params)
                decodeRows(st)
            } finally {
                x.sqlite3Reset(st)
                if (params.isNotEmpty()) x.sqlite3ClearBindings(st)
                release(st)
            }
        }

        /** 사용자 stmt 다중 행 — [runUser] 의 rows 버전 (재시도/재바인딩 시맨틱 동일). */
        fun runUserRows(st: Int, params: List<Any?>): List<SqliteRow> {
            check(st in userStmts) { "닫혔거나 이 워커 소유가 아닌 stmt" }
            return retryBusy("user stmt") {
                try {
                    bindAll(st, params)
                    decodeRows(st)
                } finally {
                    x.sqlite3Reset(st)
                }
            }
        }

        /**
         * SQL 함수 등록 — [SqliteConnection] 람다 함수와 JDBC `Function` 이 같이 쓰는 단 한 벌 (§19/§20).
         * [udf] 는 이 child 의 WasmGC 브리지 테이블에 들어가고 그 핸들이 user_data 가 된다. 슬롯은 sqlite 가 xDestroy 로
         * 비운다 (교체·[dropFunction]·close·등록 실패 — 실패 때도 xDestroy 가 불리므로 여기서 따로 해제하지 않는다).
         */
        fun createFunction(name: String, nArgs: Int, flags: FunctionFlags, udf: JvmCallbacks.Udf, kind: FunctionKind, p: JvmVfsRuntime.CallbackPtrs): Int {
            val h = gc.fnPut(udf)
            val f = flags.bits
            return when (kind) {
                FunctionKind.SCALAR -> x.sqlite3CreateFunctionV2(db, sqlPtr(name), nArgs, f, h, p.xFunc, 0, 0, p.xDestroy)
                FunctionKind.AGGREGATE -> x.sqlite3CreateFunctionV2(db, sqlPtr(name), nArgs, f, h, 0, p.xStep, p.xFinal, p.xDestroy)
                FunctionKind.WINDOW -> x.sqlite3CreateWindowFunction(
                    db, sqlPtr(name), nArgs, f, h, p.xStep, p.xFinal, p.xValue, p.xInverse, p.xDestroy)
            }
        }

        /**
         * 가상 테이블 모듈 등록 (§30). [module] 은 이 child 의 브리지 테이블에 들어가고 그 핸들이 pClientData 가 된다.
         * 소멸자 = UDF 와 같은 xDestroy 트램펄린 (교체·[dropModule]·close·등록 실패 때 sqlite 가 부른다).
         */
        fun createModule(name: String, module: VirtualTableModule, eponymousOnly: Boolean, p: JvmVfsRuntime.CallbackPtrs): Int =
            x.sqlite3CreateModuleV2(db, sqlPtr(name), x.jvmVtModule(moduleKind(module, eponymousOnly)), gc.fnPutObject(module), p.xDestroy)

        /**
         * helpers.c 의 모듈 구조체 선택: 1 = eponymous 전용, 0 = xCreate == xConnect (eponymous + CREATE VIRTUAL TABLE),
         * 2 = xCreate 따로 ([VirtualTableModule.create] 를 덮은 모듈 — SQLite 는 xCreate != xConnect 면 eponymous 를 허용하지 않는다).
         */
        private fun moduleKind(module: VirtualTableModule, eponymousOnly: Boolean): Int = when {
            eponymousOnly -> 1
            overridesCreate(module) -> 2
            else -> 0
        }

        /** Kotlin 은 인터페이스 기본 메서드를 구현 클래스에 ACC_BRIDGE 스텁으로 다시 내보낸다 — 그건 덮은 게 아니다. */
        private fun overridesCreate(module: VirtualTableModule): Boolean {
            val m = module.javaClass.getMethod("create", VtabContext::class.java, VtabArgs::class.java)
            return m.declaringClass != VirtualTableModule::class.java && !m.isBridge
        }

        /** 모듈 포인터 NULL 로 재등록 = 그 이름의 모듈 제거 (sqlite 가 소멸자를 부른다). */
        fun dropModule(name: String): Int = x.sqlite3CreateModuleV2(db, sqlPtr(name), 0, 0, 0)

        /** 같은 이름·인자 수를 NULL 로 재등록 → sqlite 가 이전 등록의 xDestroy 호출 → 브리지 슬롯 해제. */
        fun dropFunction(name: String, nArgs: Int, flags: FunctionFlags = FunctionFlags.UTF8): Int =
            x.sqlite3CreateFunctionV2(db, sqlPtr(name), nArgs, flags.bits, 0, 0, 0, 0, 0)

        /** 사용자 stmt prepare (캐시 밖, registry 등록). @return (stmt, ?-파라미터 개수) */
        fun prepareUser(sql: String): Pair<Int, Int> {
            val prc = x.sqlite3PrepareV2(db, sqlPtr(sql), -1, pp, 0)
            val st = mem.readInt(pp)
            if (prc != 0) {
                // rc 보존 (extended) — JDBC 가 [SQLITE_NOTADB] 같은 정밀 코드로 매핑할 수 있게
                throw SqliteNativeException(x.sqlite3ExtendedErrcode(db), "prepare (${errmsg(prc)}): $sql")
            }
            check(st != 0) { "prepare: 실행할 문장 없음: $sql" }
            userStmts += st
            return st to x.sqlite3BindParameterCount(st)
        }

        /** 사용자 stmt finalize — registry 에 있을 때만 (멱등: 이중 close 안전). */
        fun finalizeUser(st: Int) {
            if (userStmts.remove(st)) x.sqlite3Finalize(st)
        }

        /**
         * 사용자 stmt 실행 — 매번 [params] 전체 재바인딩이라 이전 값 잔존 없음 (clear_bindings 불필요).
         * BUSY/PROTOCOL 재시도는 [run] 과 동일 (reset 후 재바인딩 — bind 는 멱등).
         */
        fun runUser(st: Int, params: List<Any?>, isQuery: Boolean): SqlResult {
            check(st in userStmts) { "닫혔거나 이 워커 소유가 아닌 stmt" }
            return retryBusy("user stmt") {
                val r = try {
                    bindAll(st, params)
                    stepCapture(st)
                } finally {
                    x.sqlite3Reset(st)
                }
                if (r.rc == SQLITE_BUSY || r.rc == SQLITE_PROTOCOL) null else r
            }
        }
    }
}

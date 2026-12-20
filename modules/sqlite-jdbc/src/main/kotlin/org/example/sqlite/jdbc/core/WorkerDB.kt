package org.example.sqlite.jdbc.core

import kotlin.concurrent.withLock
import org.example.sqlite.jdbc.Function
import org.example.sqlite.lowlevel.CallbackEnv
import org.example.sqlite.core.FunctionFlags
import org.example.sqlite.core.FunctionKind
import org.example.sqlite.lowlevel.JvmCallbacks
import org.example.sqlite.lowlevel.JvmCallbacks.Udf
import org.example.sqlite.core.SqliteNativeException
import org.example.sqlite.lowlevel.WorkerDbPort
import org.example.sqlite.jdbc.BusyHandler
import org.example.sqlite.jdbc.Collation
import org.example.sqlite.jdbc.ProgressHandler
import org.example.sqlite.jdbc.SQLiteArray
import org.example.sqlite.jdbc.SQLiteConfig
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import kotlin.concurrent.Volatile

/**
 * xerial [DB] 절단면을 modules/sqlite 의 워커 아키텍처(wasm pthread + WAL) 위에 구현.
 * 
 * 
 * 모든 연산은 [WorkerDbPort](워커 1개 = sqlite 커넥션 1개)로 간다 — 워커의 per-child 락이 직렬화하므로
 * 한 JDBC 커넥션 위의 동시 호출/다중 커서 인터리빙이 안전하다. 같은 파일을 여는 JDBC 커넥션들은
 * 런타임을 공유해 다중 커넥션 WAL 동시성(reader 동시 + writer 직렬)을 그대로 얻는다.
 * 
 * 
 * 콜백 계열(UDF/콜레이션/busy_handler/progress/커밋·업데이트 훅)은 helpers.c env 테이블 +
 * user_data 레지스트리(JvmCallbacks)로, backup/restore/serialize 는 직접 API + guest "/tmp" 중계로
 * 구현 — xerial DB 표면 완전 동등 (BUILD.md §11.2/§11.3).
 */
class WorkerDB(url: String, fileName: String, config: SQLiteConfig, private val memory: Boolean) :
    DB(url, fileName, config) {
    @Volatile
    private var port: WorkerDbPort? = null

    /** URL·Properties 의 `sqlol.*` 옵션 (§48, [org.example.sqlite.jdbc.SqlolProperties]) — 잘못된 키·값은 여기서 SQLException. */
    private val sqlolOptions: org.example.sqlite.core.SqliteOptions? = config.sqlolOptions()

    private fun interface Op<T> {
        @Throws(Exception::class)
        fun run(): T
    }

    /**
     * 훅·콜레이션 콜백(busy/progress/commit/rollback/update/collation)이 던진 예외 — wasm 프레임을 관통시키면
     * sqlite3_step 이 db 뮤텍스를 쥔 채, child 의 `__stack_pointer` 를 되돌리지 못한 채 풀린다. 그래서 콜백 안에서
     * 잡아 안전한 값을 돌려주고(진행 중단·롤백·비교 0) 여기 두었다가, 그 포트 호출이 끝난 뒤 [call] 이 다시 던진다.
     * 콜레이션은 sorter 보조 스레드에서도 불리므로 원자 참조.
     */
    private val callbackError = java.util.concurrent.atomic.AtomicReference<Throwable?>()

    private inline fun <T> guarded(safe: T, body: () -> T): T =
        try {
            body()
        } catch (t: Throwable) {
            if (t is VirtualMachineError) throw t
            callbackError.compareAndSet(null, t)
            safe
        }

    /** 포트 호출 공통 래핑 — 워커 타임아웃/종료(IllegalState)·ExecutionException 을 SQLException 으로.  */
    @Throws(SQLException::class)
    private fun <T> call(op: Op<T>): T {
        try {
            val r = op.run()
            callbackError.getAndSet(null)?.let { t ->
                throw (t as? SQLException) ?: SQLException(t.message ?: t.javaClass.name, t)
            }
            return r
        } catch (e: SQLException) {
            throw e
        } catch (e: Exception) {
            // rc 보존 예외(open 등)는 정밀 SQLITE_* 코드로 (예: rc=14 → [SQLITE_CANTOPEN])
            var rcEx: Throwable? = e
            while (rcEx != null && rcEx !is SqliteNativeException) {
                rcEx = rcEx.cause
            }
            if (rcEx != null) {
                val ne =
                    rcEx
                throw newSQLException(ne.rc, ne.message!!)
            }
            throw SQLException(e.message, e)
        }
    }

    @Throws(SQLException::class)
    private fun port(): WorkerDbPort {
        val p = port
        if (p == null) throw SQLException("database not open")
        return p
    }

    @Throws(SQLException::class)
    override fun _open(filename: String, openFlags: Int) {
        lock.withLock {
            if (port != null) throw SQLException("already open: " + filename)
            val readOnly = (openFlags and OPEN_READONLY) != 0
            if (!memory) {
                val p = Path.of(filename)
                if (!Files.exists(p)) {
                    if ((openFlags and OPEN_CREATE) == 0) {
                        throw SQLException("Database file doesn't exists: " + filename)
                    }
                    val parent = p.toAbsolutePath().getParent()
                    try {
                        if (parent != null) Files.createDirectories(parent)
                    } catch (e: Exception) {
                        throw SQLException("Failed to create db file: " + filename, e)
                    }
                }
            }
            port =
                call {
                    if (memory)
                        WorkerDbRuntimes.openMemory(readOnly, sqlolOptions)
                    else
                        WorkerDbRuntimes.openFile(Path.of(filename), readOnly, sqlolOptions)
                }
        }
    }

    @Throws(SQLException::class)
    override fun _close() {
        lock.withLock {
            val p = port
            if (p != null) {
                port = null
                val keys = intArrayOf(busyKey, progressKey, commitKey, rollbackKey, updateKey)
                updateKey = 0
                rollbackKey = updateKey
                commitKey = rollbackKey
                progressKey = commitKey
                busyKey = progressKey
                // close 유발 롤백(열린 tx)은 리스너에 전달하지 않는다 — 업스트림 WasmDB._close 시맨틱 미러
                // (훅 자체는 fire 하지만 빈 집합 순회 = no-op)
                updateListeners.clear()
                commitListeners.clear()
                try {
                    // 먼저 guest close — sqlite3_close 가 열린 트랜잭션을 롤백하며 xRollback 등 훅을
                    // **정당하게** 호출할 수 있으므로, 레지스트리 키는 그때까지 살아 있어야 한다.
                    // (구 큐 모델에선 이 순서 버그가 워커 VT 의 uncaughtHandler 로 조용히 삼켜졌었다 — §9.2)
                    call {
                        p.close()
                    }
                } finally {
                    // 키 해제 + 0 (WasmDBHelper 가시성 계약)
                    for (k in keys) {
                        if (k != 0) p.callbacks.free(k)
                    }
                }
            }
        }
    }

    // ---- 커넥션 수준 ----
    @Throws(SQLException::class)
    public override fun interrupt() {
        // 워커의 per-child 락을 거치지 않는 유일한 연산 — 실행 중인 문장도 풀어야 하므로
        port().interrupt()
    }

    @Throws(SQLException::class)
    public override fun busy_timeout(ms: Int) {
        call<Int>(WorkerDB.Op { port().busyTimeout(ms) })
    }

    @Throws(SQLException::class)
    public override fun busy_handler(busyHandler: BusyHandler?) {
        lock.withLock {
            val p = port()
            val old = busyKey
            if (busyHandler == null) {
                busyKey = 0
                call { p.busyHandler(0) }
            } else {
                busyKey =
                    p.callbacks
                        .register { nPrev: Int ->
                            guarded(0) { busyHandler.callback(nPrev) }   // 던지면 포기(BUSY)
                        }
                val key = busyKey
                call { p.busyHandler(key) }
            }
            if (old != 0) p.callbacks.free(old)
        }
    }

    @Throws(SQLException::class)
    override fun errmsg(): String {
        return call { port().errmsg() }
    }

    @Throws(SQLException::class)
    public override fun libversion(): String {
        return call { port().libversion() }
    }

    @Throws(SQLException::class)
    public override fun changes(): Long {
        return call { port().changes() }
    }

    @Throws(SQLException::class)
    public override fun total_changes(): Long {
        return call { port().totalChanges() }
    }

    @Throws(SQLException::class)
    public override fun shared_cache(enable: Boolean): Int {
        return Codes.SQLITE_OK // 인스턴스-per-커넥션 모델엔 의미 없음 — no-op
    }

    @Throws(SQLException::class)
    public override fun enable_load_extension(enable: Boolean): Int {
        return Codes.SQLITE_OK // WASI 엔 동적 .so 없음 (정적 컴파일 확장은 전부 내장) — no-op
    }

    @Throws(SQLException::class)
    public override fun _exec(sql: String): Int {
        return call { port().exec(sql) }
    }

    @Throws(SQLException::class)
    public override fun limit(id: Int, value: Int): Int {
        return call { port().limit(id, value) }
    }

    // ---- stmt 수명/실행 ----
    @Throws(SQLException::class)
    override fun prepare(sql: String): SafeStmtPtr {
        val st = call { port().prepare(sql) }
        return SafeStmtPtr(this, st)
    }

    @Throws(SQLException::class)
    override fun finalize(stmt: Long): Int {
        return call<Int>(WorkerDB.Op { port().finalizeStmt(stmt.toInt()) })
    }

    @Throws(SQLException::class)
    public override fun step(stmt: Long): Int {
        return call<Int> { port().step(stmt.toInt()) }
    }

    @Throws(SQLException::class)
    public override fun reset(stmt: Long): Int {
        return call<Int> { port().reset(stmt.toInt()) }
    }

    @Throws(SQLException::class)
    public override fun clear_bindings(stmt: Long): Int {
        return call<Int> { port().clearBindings(stmt.toInt()) }
    }

    @Throws(SQLException::class)
    override fun bind_parameter_count(stmt: Long): Int {
        return call<Int>(WorkerDB.Op { port().bindParameterCount(stmt.toInt()) })
    }

    // ---- 컬럼 ----
    @Throws(SQLException::class)
    public override fun column_count(stmt: Long): Int {
        return call<Int>(WorkerDB.Op { port().columnCount(stmt.toInt()) })
    }

    @Throws(SQLException::class)
    public override fun column_type(stmt: Long, col: Int): Int {
        return call<Int>(WorkerDB.Op { port().columnType(stmt.toInt(), col) })
    }

    @Throws(SQLException::class)
    public override fun column_decltype(stmt: Long, col: Int): String? {
        return call<String?>(WorkerDB.Op { port().columnDecltype(stmt.toInt(), col) })
    }

    @Throws(SQLException::class)
    public override fun column_table_name(stmt: Long, col: Int): String? {
        return call<String?>(WorkerDB.Op { port().columnTableName(stmt.toInt(), col) })
    }

    @Throws(SQLException::class)
    public override fun column_name(stmt: Long, col: Int): String {
        // sqlite3_column_name 은 게스트 OOM 시 NULL 포인터를 반환할 수 있다(SQLite 문서) — !! 로
        // KotlinNullPointerException 을 던지지 않고 선언된 SQLException 계약을 지킨다.
        return call<String?>(WorkerDB.Op { port().columnName(stmt.toInt(), col) })
            ?: throw SQLException("column_name: sqlite3_column_name returned NULL (col=$col)")
    }

    @Throws(SQLException::class)
    public override fun column_text(stmt: Long, col: Int): String? {
        return call<String?>(WorkerDB.Op { port().columnText(stmt.toInt(), col) })
    }

    @Throws(SQLException::class)
    public override fun column_blob(stmt: Long, col: Int): ByteArray? {
        return call<ByteArray?>(WorkerDB.Op { port().columnBlob(stmt.toInt(), col) })
    }

    @Throws(SQLException::class)
    public override fun column_double(stmt: Long, col: Int): Double {
        return call<Double>(WorkerDB.Op { port().columnDouble(stmt.toInt(), col) })
    }

    @Throws(SQLException::class)
    public override fun column_long(stmt: Long, col: Int): Long {
        return call<Long>(WorkerDB.Op { port().columnLong(stmt.toInt(), col) })
    }

    @Throws(SQLException::class)
    public override fun column_int(stmt: Long, col: Int): Int {
        return call<Int>(WorkerDB.Op { port().columnInt(stmt.toInt(), col) })
    }

    @Throws(SQLException::class)
    override fun column_metadata(stmt: Long): Array<BooleanArray> {
        return call<Array<BooleanArray>>(WorkerDB.Op { port().columnMetadata(stmt.toInt()) })
    }

    // ---- 바인딩 (타입 디스패치/TRANSIENT/스크래치는 포트 너머 Session 공통) ----
    @Throws(SQLException::class)
    override fun bind_null(stmt: Long, pos: Int): Int {
        return call<Int>(WorkerDB.Op { port().bind(stmt.toInt(), pos, null) })
    }

    @Throws(SQLException::class)
    override fun bind_int(stmt: Long, pos: Int, v: Int): Int {
        return call<Int>(WorkerDB.Op { port().bind(stmt.toInt(), pos, v) })
    }

    @Throws(SQLException::class)
    override fun bind_long(stmt: Long, pos: Int, v: Long): Int {
        return call<Int>(WorkerDB.Op { port().bind(stmt.toInt(), pos, v) })
    }

    @Throws(SQLException::class)
    override fun bind_double(stmt: Long, pos: Int, v: Double): Int {
        return call<Int>(WorkerDB.Op { port().bind(stmt.toInt(), pos, v) })
    }

    @Throws(SQLException::class)
    override fun bind_text(stmt: Long, pos: Int, v: String): Int {
        return call<Int>(WorkerDB.Op { port().bind(stmt.toInt(), pos, v) })
    }

    @Throws(SQLException::class)
    override fun bind_blob(stmt: Long, pos: Int, v: ByteArray): Int {
        return call { port().bind(stmt.toInt(), pos, v) }
    }

    @Throws(SQLException::class)
    override fun bind_array(stmt: Long, pos: Int, v: SQLiteArray): Int = call {
        val p = port()
        when (v.kind) {
            SQLiteArray.Kind.INT64 -> p.bindCarrayInt64(stmt.toInt(), pos, v.toLongArray())
            SQLiteArray.Kind.DOUBLE -> p.bindCarrayDouble(stmt.toInt(), pos, v.toDoubleArray())
            SQLiteArray.Kind.TEXT -> p.bindCarrayText(stmt.toInt(), pos, v.toStringArray())
        }
    }

    /** UDF 콜백이 실행 중인 동안의 호출 컨텍스트 — 이 커넥션의 워커 스레드만 만진다 (UDF 는 step 스레드 전용).  */
    @Volatile
    private var activeEnv: CallbackEnv? = null

    /** name → nArgs — destroy 시 같은 nArgs 로 NULL 재등록해야 정확히 교체된다.  */
    private val functionArgs: MutableMap<String, Int> = HashMap()

    private val collationKeys: MutableMap<String, Int> = HashMap()
    private var busyKey = 0
    private var progressKey = 0
    private var commitKey = 0
    private var rollbackKey = 0
    private var updateKey = 0

    @Throws(SQLException::class)
    private fun env(): CallbackEnv {
        val e = activeEnv
        if (e == null) throw SQLException("UDF 콜백 실행 중이 아님")
        return e
    }

    @Throws(SQLException::class)
    private fun valuePtr(f: Function, arg: Int): Int {
        return env().deref(f.getValueArg(arg).toInt())
    }

    /**
     * xerial Function → JvmCallbacks.Udf 어댑터 (WasmDB 디스패치와 동일: context/value/args 주입).
     *
     * 집계/윈도우([Function.Aggregate])는 **그룹(aggregate context)마다 등록 인스턴스의 clone** 을 쓴다
     * (xerial 네이티브 드라이버와 같은 의미). clone 은 WasmGC 브리지의 externref 테이블이 쥐고
     * `sqlite3_aggregate_context` 4바이트엔 핸들만 둔다 — xFinal 에서 슬롯을 비우면 JVM GC 가 회수한다.
     * SQLite 는 할당된 aggregate context 마다 (오류·reset·finalize 경로 포함) xFinal 을 반드시 부르므로
     * 슬롯이 새지 않는다. 이전엔 등록 인스턴스 하나를 모든 그룹·모든 실행이 공유해서, GROUP BY 의 두 번째
     * 그룹이나 같은 쿼리의 두 번째 실행이 앞의 누적값을 이어받았다.
     */
    private inner class UdfAdapter(private val f: Function) : Udf {
        private fun invoke(
            target: Function,
            env: CallbackEnv,
            ctx: Int,
            argc: Int,
            argv: Int,
            call: () -> Unit
        ) {
            val prev = activeEnv
            val prevState = target.callState()
            activeEnv = env
            target.setContext(ctx.toLong())
            target.setValue(argv.toLong())
            target.setArgs(argc)
            try {
                call()
            } catch (t: Throwable) {
                // 예외를 wasm 프레임 밖으로 던지면 sqlite3_step 이 db 뮤텍스를 쥔 채 스택이 풀리고,
                // 할당된 aggregate context 의 xFinal 도 불리지 않아 브리지 슬롯(=그룹 인스턴스)이 샌다.
                // → 람다 UDF 와 같이 sqlite3_result_error 로 바꿔 그 문장만 SQL 오류로 끝낸다 (xerial 과 같은 결과).
                if (t is VirtualMachineError) throw t
                env.resultError(ctx, t.message ?: t.javaClass.name)
            } finally {
                // UDF 가 던져도 stale env 를 남기지 않는다 — 콜백 밖 value_*/result_* 접근은
                // env() 의 "실행 중 아님" SQLException 으로 떨어져야 한다 (쓰레기 deref 방지).
                // 중첩 UDF(워커 락 재진입 — UDF 본문이 다른 UDF 를 평가하는 SQL 실행 가능)에선
                // null 이 아니라 바깥 호출의 env 를 복원해야 바깥 콜백이 마저 동작한다.
                activeEnv = prev
                target.restoreCallState(prevState)   // 같은 함수의 중첩 호출이 바깥 호출의 context/argv 를 덮지 않게
            }
        }

        private fun fresh(): Function.Aggregate = (f as Function.Aggregate).clone() as Function.Aggregate

        /** 이 그룹의 누적 인스턴스 — 없으면 clone 해서 브리지 슬롯에 둔다. */
        private fun groupState(env: CallbackEnv, ctx: Int): Function.Aggregate? {
            (env.aggregateState(ctx) as Function.Aggregate?)?.let { return it }
            val agg = fresh()
            if (!env.setAggregateState(ctx, agg)) {
                env.resultError(ctx, "out of memory (aggregate_context)")
                return null
            }
            return agg
        }

        override fun xFunc(env: CallbackEnv, ctx: Int, argc: Int, argv: Int) {
            invoke(f, env, ctx, argc, argv) { f.xFunc() }
        }

        override fun xStep(env: CallbackEnv, ctx: Int, argc: Int, argv: Int) {
            val agg = groupState(env, ctx) ?: return
            invoke(agg, env, ctx, argc, argv) { agg.xStep() }
        }

        override fun xFinal(env: CallbackEnv, ctx: Int) {
            // 슬롯을 먼저 비운다 — xFinal 이 던져도 externref 루트는 이미 풀려 있다.
            // 행이 0개인 그룹(예: 빈 테이블)은 슬롯이 없으므로 새 clone 으로 xFinal (xerial 과 동일).
            val agg = (env.takeAggregateState(ctx) as Function.Aggregate?) ?: fresh()
            invoke(agg, env, ctx, 0, 0) { agg.xFinal() }
        }

        override fun xValue(env: CallbackEnv, ctx: Int) {
            val agg = (env.aggregateState(ctx) as Function.Window?) ?: (fresh() as Function.Window)
            invoke(agg, env, ctx, 0, 0) { agg.xValue() }
        }

        override fun xInverse(env: CallbackEnv, ctx: Int, argc: Int, argv: Int) {
            val agg = groupState(env, ctx) as Function.Window? ?: return
            invoke(agg, env, ctx, argc, argv) { agg.xInverse() }
        }
    }

    @Throws(SQLException::class)
    public override fun result_null(context: Long) {
        env().resultNull(context.toInt())
    }

    @Throws(SQLException::class)
    public override fun result_text(context: Long, `val`: String) {
        env().resultText(context.toInt(), `val`)
    }

    @Throws(SQLException::class)
    public override fun result_blob(context: Long, `val`: ByteArray) {
        env().resultBlob(context.toInt(), `val`)
    }

    @Throws(SQLException::class)
    public override fun result_double(context: Long, `val`: Double) {
        env().resultDouble(context.toInt(), `val`)
    }

    @Throws(SQLException::class)
    public override fun result_long(context: Long, `val`: Long) {
        env().resultLong(context.toInt(), `val`)
    }

    @Throws(SQLException::class)
    public override fun result_int(context: Long, `val`: Int) {
        env().resultLong(context.toInt(), `val`.toLong())
    }

    @Throws(SQLException::class)
    public override fun result_error(context: Long, err: String) {
        env().resultError(context.toInt(), err)
    }

    @Throws(SQLException::class)
    public override fun value_text(f: Function, arg: Int): String? {
        return env().valueText(valuePtr(f, arg))
    }

    @Throws(SQLException::class)
    public override fun value_blob(f: Function, arg: Int): ByteArray? {
        return env().valueBlob(valuePtr(f, arg))
    }

    @Throws(SQLException::class)
    public override fun value_double(f: Function, arg: Int): Double {
        return env().valueDouble(valuePtr(f, arg))
    }

    @Throws(SQLException::class)
    public override fun value_long(f: Function, arg: Int): Long {
        return env().valueLong(valuePtr(f, arg))
    }

    @Throws(SQLException::class)
    public override fun value_int(f: Function, arg: Int): Int {
        return env().valueInt(valuePtr(f, arg))
    }

    @Throws(SQLException::class)
    public override fun value_type(f: Function, arg: Int): Int {
        return env().valueType(valuePtr(f, arg))
    }

    @Throws(SQLException::class)
    public override fun create_function(name: String, f: Function, nArgs: Int, flags: Int): Int {
        lock.withLock {
            val p = port()
            val kind = when (f) {
                is Function.Window -> FunctionKind.WINDOW
                is Function.Aggregate -> FunctionKind.AGGREGATE
                else -> FunctionKind.SCALAR
            }
            // UdfAdapter 는 이 커넥션 child 의 브리지 테이블에 들어가고 그 핸들이 user_data 가 된다 (core §19).
            // 해제는 sqlite 의 xDestroy (교체·destroy_function·close·등록 실패) — 여기서 키를 관리하지 않는다.
            val rc = call { p.createFunction(name, nArgs, FunctionFlags.UTF8 or FunctionFlags(flags), UdfAdapter(f), kind) }
            if (rc == Codes.SQLITE_OK) {
                functionArgs.put(name, nArgs)
            }
            return rc
        }
    }

    /** 가상 테이블 모듈 등록 (core §30) — create_function 과 같은 경로. */
    fun createModule(name: String, module: org.example.sqlite.core.VirtualTableModule, eponymousOnly: Boolean): Int {
        lock.withLock {
            val p = port()
            return call { p.createModule(name, module, eponymousOnly) }
        }
    }

    fun dropModule(name: String): Int {
        lock.withLock {
            val p = port()
            return call { p.dropModule(name) }
        }
    }

    @Throws(SQLException::class)
    public override fun destroy_function(name: String): Int {
        lock.withLock {
            val p = port()
            val nArgs = functionArgs.remove(name) ?: 0
            // 같은 name+nArgs 의 NULL 재등록 → sqlite 가 xDestroy(user_data) 호출 → 브리지 슬롯 해제
            return call { p.destroyFunction(name, nArgs, FunctionFlags.UTF8) }
        }
    }

    @Throws(SQLException::class)
    public override fun create_collation(name: String, c: Collation): Int {
        lock.withLock {
            val p = port()
            val key =
                p.callbacks
                    .register { a: ByteArray, b: ByteArray ->
                        guarded(0) {
                            c.xCompare(
                                String(a, StandardCharsets.UTF_8),
                                String(b, StandardCharsets.UTF_8)
                            )
                        }
                    }
            val rc = call { p.createCollation(name, UTF8, key) }
            if (rc == Codes.SQLITE_OK) {
                collationKeys.put(name, key)
            } else {
                p.callbacks.free(key)
            }
            return rc
        }
    }

    @Throws(SQLException::class)
    public override fun destroy_collation(name: String): Int {
        lock.withLock {
            val p = port()
            collationKeys.remove(name)
            // NULL 재등록 → xDestroyCollation(oldKey) → 레지스트리 자동 해제
            return call { p.destroyCollation(name, UTF8) }
        }
    }

    @Throws(SQLException::class)
    public override fun backup(
        dbName: String,
        destFileName: String,
        observer: ProgressObserver?
    ): Int {
        return backup(
            dbName,
            destFileName,
            observer,
            DEFAULT_BACKUP_BUSY_SLEEP_TIME_MILLIS,
            DEFAULT_BACKUP_NUM_BUSY_BEFORE_FAIL,
            DEFAULT_PAGES_PER_BACKUP_STEP
        )
    }

    @Throws(SQLException::class)
    public override fun backup(
        dbName: String,
        destFileName: String,
        observer: ProgressObserver?,
        sleepTimeMillis: Int,
        nTimeouts: Int,
        pagesPerStep: Int
    ): Int {
        val p = port()
        // sqlite3_open 시맨틱: 대상의 부모 디렉터리가 없으면 CANTOPEN (만들어 주지 않는다)
        // 경로로 못 읽는 이름(Windows 의 `(C:\…` 등)도 sqlite3_open 과 같이 CANTOPEN
        val destPath = hostPathOrNull(destFileName)
            ?: throw newSQLException(Codes.SQLITE_CANTOPEN, "unable to open database file: " + destFileName)
        val destParent = destPath.toAbsolutePath().getParent()
        if (destParent == null || !Files.isDirectory(destParent)) {
            throw newSQLException(Codes.SQLITE_CANTOPEN, "unable to open database file: " + destFileName)
        }
        return call {
            p.backup(
                dbName,
                destPath,
                if (observer == null) null else WorkerDbPort.BackupObserver { remaining: Int, pageCount: Int ->
                    observer.progress(
                        remaining,
                        pageCount
                    )
                },
                sleepTimeMillis,
                nTimeouts,
                pagesPerStep
            )
        }!!
    }

    @Throws(SQLException::class)
    public override fun restore(
        dbName: String,
        sourceFileName: String,
        observer: ProgressObserver?
    ): Int {
        return restore(
            dbName,
            sourceFileName,
            observer,
            DEFAULT_BACKUP_BUSY_SLEEP_TIME_MILLIS,
            DEFAULT_BACKUP_NUM_BUSY_BEFORE_FAIL,
            DEFAULT_PAGES_PER_BACKUP_STEP
        )
    }

    @Throws(SQLException::class)
    public override fun restore(
        dbName: String,
        sourceFileName: String,
        observer: ProgressObserver?,
        sleepTimeMillis: Int,
        nTimeouts: Int,
        pagesPerStep: Int
    ): Int {
        val p = port()
        // 복원 소스가 없으면 CANTOPEN — 파일을 만들어선 안 된다 (sqlite3_open READONLY 시맨틱)
        val srcPath = hostPathOrNull(sourceFileName)
        if (srcPath == null || !Files.isReadable(srcPath)) {
            throw newSQLException(Codes.SQLITE_CANTOPEN, "unable to open database file: " + sourceFileName)
        }
        return call {
            p.restore(
                dbName,
                srcPath,
                if (observer == null) null else WorkerDbPort.BackupObserver { remaining: Int, pageCount: Int ->
                    observer.progress(
                        remaining,
                        pageCount
                    )
                },
                sleepTimeMillis,
                nTimeouts,
                pagesPerStep
            )
        }
    }

    @Throws(SQLException::class)
    public override fun register_progress_handler(vmCalls: Int, progressHandler: ProgressHandler?) {
        lock.withLock {
            if (progressHandler == null) {   // ProgressHandler.setHandler(conn, n, null) = 해제
                clear_progress_handler()
                return
            }
            val p = port()
            val old = progressKey
            progressKey =
                p.callbacks
                    .register(
                        JvmCallbacks.Progress {
                            guarded(1) { progressHandler.progress() }   // 던지면 중단(INTERRUPT)
                        })
            val key = progressKey
            call {
                p.progressHandler(vmCalls, key)

            }
            if (old != 0) p.callbacks.free(old)
        }
    }

    @Throws(SQLException::class)
    public override fun clear_progress_handler() {
        lock.withLock {
            val p = port()
            val old = progressKey
            progressKey = 0
            call {
                p.progressHandler(0, 0)
            }
            if (old != 0) p.callbacks.free(old)
        }
    }

    @Throws(SQLException::class)
    override fun set_commit_listener(enabled: Boolean) {
        lock.withLock {
            val p = port()
            if (enabled) {
                commitKey =
                    p.callbacks
                        .register(
                            JvmCallbacks.Commit {
                                guarded(1) { onCommit(true); 0 }   // 던지면 커밋을 롤백으로
                            })
                rollbackKey =
                    p.callbacks
                        .register(JvmCallbacks.Rollback { guarded(Unit) { onCommit(false) } })
                val ck = commitKey
                val rk = rollbackKey
                call {
                    p.commitHooks(ck, rk)
                }
            } else {
                val ck = commitKey
                val rk = rollbackKey
                commitKey = 0
                rollbackKey = 0
                call {
                    p.commitHooks(0, 0)
                }
                if (ck != 0) p.callbacks.free(ck)
                if (rk != 0) p.callbacks.free(rk)
            }
        }
    }

    @Throws(SQLException::class)
    override fun set_update_listener(enabled: Boolean) {
        lock.withLock {
            val p = port()
            if (enabled) {
                updateKey =
                    p.callbacks
                        .register { op: Int, dbName: String?, table: String?, rowId: Long ->
                            guarded(Unit) { onUpdate(op, dbName!!, table!!, rowId) }
                        }
                val key = updateKey
                call {
                    p.updateHook(key)
                }
            } else {
                val key = updateKey
                updateKey = 0
                call {
                    p.updateHook(0)
                }
                if (key != 0) p.callbacks.free(key)
            }
        }
    }

    val progressHandler: Long
        // ---- 테스트 가시성 (코퍼스 WasmDBHelper 대응): 현재 등록된 훅의 레지스트리 키 (0 = 없음) ----
        get() = progressKey.toLong()

    val busyHandler: Long
        get() = busyKey.toLong()

    val commitListener: Long
        get() = commitKey.toLong()

    val updateListener: Long
        get() = updateKey.toLong()

    @Throws(SQLException::class)
    public override fun serialize(schema: String): ByteArray {
        val result: ByteArray? = call { port().serialize(schema) }
        if (result == null) {
            throw SQLException("serialize 실패: schema=" + schema)
        }
        return result
    }

    @Throws(SQLException::class)
    public override fun deserialize(schema: String, buff: ByteArray) {
        val rc = call { port().deserialize(schema, buff) }
        if (rc != Codes.SQLITE_OK) {
            throw newSQLException(rc, errmsg())
        }
    }

    companion object {
        /** 벤더링된 SQLiteJDBCLoader 가 드라이버 버전으로 사용 (sqlite 아말감 버전 고정).  */
        @JvmStatic
        fun version(): String {
            return "3.55.0"
        }

        // ---- 수명 ----
        /** SQLiteOpenMode 비트 (sqlite3_open_v2 와 동일).  */
        private const val OPEN_READONLY = 0x1
        private const val OPEN_CREATE = 0x4

        // ---- 콜백 계열 (helpers.c 트램펄린 + user_data = 브리지 핸들 — BUILD.md §19) ----
        //
        // 실행 경로: 워커 스레드의 wasm step 안에서 gc_udf_call → host.udf → 아래 어댑터.
        // value_*/result_* 는 그 스레드 위의 재진입 export 호출이라 워커 락을 다시 잡지 않는다
        // (port 제출 = 다른 스레드 대기 → 데드락).
        /** SQLITE_UTF8 — 등록 인코딩 (xerial flags 와 OR).  */
        private const val UTF8 = 1

        // WasmDB 기본값 미러
        private const val DEFAULT_BACKUP_BUSY_SLEEP_TIME_MILLIS = 100
        private const val DEFAULT_BACKUP_NUM_BUSY_BEFORE_FAIL = 3
        private const val DEFAULT_PAGES_PER_BACKUP_STEP = 100

        /** 호스트 경로로 못 읽는 이름이면 null — [java.nio.file.InvalidPathException] 이 JDBC 밖으로 새지 않게. */
        private fun hostPathOrNull(name: String): Path? =
            try { Path.of(name) } catch (_: java.nio.file.InvalidPathException) { null }
    }
}

package org.example.sqlite.core

import org.example.sqlite.lowlevel.*

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JDBC 형 온디맨드 커넥션 — `javax.sql.DataSource`/`java.sql.Connection` 의 형태에 맞춘 표면.
 *
 * ```kotlin
 * SqliteDataSource(dir, "app.db").use { ds ->
 *     ds.getConnection().use { con ->        // ← 이 순간 워커(wasm pthread + WAL 커넥션) 생성
 *         con.execute("INSERT ...")
 *         con.queryLong("SELECT count(*) FROM t")
 *     }                                      // ← close = 워커 STOP + join
 * }
 * ```
 *
 * JDBC 대응(향후 어댑터 매핑): `SqliteDataSource`→DataSource, [getConnection]→DataSource.getConnection,
 * [SqliteConnection.execute]→Statement.execute, query*→스칼라 ResultSet.
 * (다음 단계: 다중 행/열 ResultSet, 바인딩 = PreparedStatement)
 *
 * 동시성 모델: 커넥션마다 독립 WAL 커넥션이므로 **여러 커넥션이 동시에 읽고 쓸 수 있다** —
 * writer 간 직렬화는 WAL 자체의 write 락([JvmVfsLocks] = 진짜 JVM 락) + busy 재시도가 담당한다.
 * 워커 spawn 은 런타임 하나의 spawn 락([JvmVfsRuntime.newWorker])으로 직렬화된다 (§9 규율 — 사용자에게 노출 안 됨).
 * 런타임·단독 소유 락·임시 FS 의 수명은 [RuntimeHandle] 하나가 맡는다.
 */
class SqliteDataSource private constructor(
    private val handle: RuntimeHandle,
    private val options: SqliteOptions,
) : AutoCloseable {

    /** 파일 DB `hostDir/fileName` (WAL). 같은 파일은 프로세스(JVM)마다 DataSource 하나 ([DbOwnerLock], §24). */
    @JvmOverloads
    constructor(hostDir: Path, fileName: String, options: SqliteOptions = SqliteOptions()) : this(
        openRuntimeHandle(hostDir, fileName, options),
        options,
    )

    internal val rt: JvmVfsRuntime get() = handle.rt
    private val connections = ConcurrentHashMap.newKeySet<SqliteConnection>()
    private val ports = ConcurrentHashMap.newKeySet<WorkerDbPort>()
    private val closed = AtomicBoolean(false)

    init {
        rt.pageCache.enabled = options.jvmPageCache   // §37: NATIVE 락도 wal-index 로 일관성 판정
    }

    /** 커넥션 생성 — 워커를 그때그때 spawn (open+WAL+warmup 완료 후 반환). 이 DataSource 의 옵션을 쓴다. */
    fun getConnection(): SqliteConnection = connect(null)

    /**
     * 이 커넥션만의 런타임 옵션으로 연다 (§51) — [SqliteOptions.memoryMode]·[SqliteOptions.linearMemory]·
     * [SqliteOptions.fixedHeapMiB]·[SqliteOptions.yieldEveryOps]·[SqliteOptions.extensions]·[SqliteOptions.executor]·
     * [SqliteOptions.cacheSizeKiB] 는 커넥션마다 달라도 된다 (같은 파일의 락·wal-index·페이지 캐시는 하나를 같이 쓴다).
     * 파일 단위 옵션(`locking`·`jvmPageCache`·`tempStore`·`attachDirs`)은 이 DataSource 의 것과 같아야 한다 —
     * 다르면 [IllegalArgumentException].
     */
    fun getConnection(options: SqliteOptions): SqliteConnection = connect(options)

    private fun connect(requested: SqliteOptions?): SqliteConnection {
        check(!closed.get()) { "DataSource closed" }
        val o = requested?.also(::checkFileLevel) ?: options
        // 커넥션별 메모리 모드면 커넥션마다 런타임 하나 (커넥션이 소유, close 때 함께 닫힘)
        val (crt, owned) = handle.connectionRuntime(RuntimeSpec.of(o), o.executor)
        val con = try {
            SqliteConnection(this, crt, crt.newWorker(handle.guestPath), ownsRuntime = owned)
        } catch (t: Throwable) {
            if (owned) runCatching { crt.close() }
            throw t
        }
        connections += con
        // close() 와 경합했으면 방금 만든 커넥션은 close() 의 스냅샷에 빠졌을 수 있다 → 직접 닫는다.
        if (closed.get()) { con.close(); error("DataSource closed") }
        o.cacheSizeKiB?.let { kib ->
            runCatching { con.execute("PRAGMA cache_size=-$kib") }.onFailure { con.close(); throw it }
        }
        return con
    }

    /** 파일 단위 옵션은 파일마다 하나 — `:memory:` 는 커넥션마다 사유 DB 라 보지 않는다. */
    private fun checkFileLevel(requested: SqliteOptions) {
        if (handle.ownerLock == null) return
        val diff = options.fileLevelDiff(requested)
        require(diff.isEmpty()) {
            "파일 단위 옵션은 이 DataSource 와 같아야 한다 (같은 파일의 락·wal-index·페이지 캐시를 같이 쓴다): " +
                diff.joinToString { it.replace('/', '→') } + " (열린 값→요청 값)"
        }
    }

    /**
     * 저수준 커넥션 (§42) — `sqlite3*` 하나를 stmt 핸들 수준(prepare/step/bind/column, 콜백 레지스트리, backup)으로 직접 다룬다.
     * JDBC 드라이버 같은 바인딩용: 일반 사용은 [getConnection]. 닫으면 워커가 내려가고, DataSource 를 닫으면 남은 포트도 닫힌다.
     * @param onClose 포트가 닫힌 뒤 한 번 (워커 정지 후) — 예: 공유 캐시의 refcount 반납.
     * @param options 이 포트만의 런타임 옵션 (§51, [getConnection] 과 같은 규칙). null = 이 DataSource 의 옵션.
     *   [SqliteOptions.cacheSizeKiB] 는 포트에선 쓰지 않는다 (드라이버가 PRAGMA 로).
     */
    @JvmOverloads
    fun openPort(readOnly: Boolean = false, onClose: Runnable? = null, options: SqliteOptions? = null): WorkerDbPort {
        check(!closed.get()) { "DataSource closed" }
        val o = options?.also(::checkFileLevel) ?: this.options
        lateinit var port: WorkerDbPort
        port = handle.spawnPort(readOnly, RuntimeSpec.of(o), o.executor) { try { ports -= port } finally { onClose?.run() } }
        ports += port
        if (closed.get()) { port.close(); error("DataSource closed") }
        return port
    }

    /**
     * 공유 선형 메모리(모든 커넥션의 SQLite C 힙) 현재 크기 — wasm 메모리는 커지기만 하므로 이 값이
     * 곧 지금까지의 최고 수위다.
     */
    fun linearMemoryBytes(): Long = handle.runtimes().sumOf { it.mem.pages().toLong() } * 65536

    /** 이 DataSource 의 살아 있는 런타임 전부 (커넥션별 모드면 커넥션마다 하나) — 진단·측정. */
    internal fun runtimes(): List<JvmVfsRuntime> = handle.runtimes()

    /** SQLite C 힙 사용량 (바이트). [SqliteOptions.fixedHeapMiB] 를 준 런타임에서만 집계된다 (아니면 0). */
    fun cHeapUsedBytes(): Long = rt.cHeapUsed()

    /** SQLite C 힙 최고 사용량 (바이트) — 고정 풀 크기를 정할 때 참고. [cHeapUsedBytes] 와 같은 조건. */
    fun cHeapHighwaterBytes(): Long = rt.cHeapHighwater()

    /** 런타임 공유 JVM 힙 페이지 캐시 (통계/진단). */
    val pageCache: JvmPageCache get() = rt.pageCache

    internal fun onConnectionClosed(c: SqliteConnection) {
        connections -= c
    }

    /** 열려 있는 커넥션을 전부 닫고 런타임을 내린다 (단독 소유 락·임시 FS 반납은 [RuntimeHandle.close]). 멱등. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // 커넥션·포트 하나가 실패해도 나머지는 닫는다. 못 닫은 것이 있으면 그 밑의 런타임은 닫지 않고 예외 —
        // 다시 close 하면 남은 것부터 이어서 닫는다 (§48).
        var err: Throwable? = null
        (connections.toList() + ports.toList()).forEach { c ->
            runCatching { c.close() }.onFailure { e -> if (err == null) err = e else err!!.addSuppressed(e) }
        }
        err?.let { closed.set(false); throw it }
        handle.close()
    }

    /**
     * 런타임 묶음 (§51) — 한 파일(또는 `:memory:` 묶음)의 [SharedVfs] 하나 위에 런타임 여럿:
     * [rt] (이 DataSource 의 옵션, 파일 준비·통계용), 공유 메모리 모드 런타임은 [RuntimeSpec] 마다 하나([groups], 커넥션 여럿이 child 로),
     * 커넥션별 모드는 커넥션마다 하나(커넥션이 소유). 수명의 **유일한 주인** — [SqliteDataSource]·[SqliteWal] 이 이것으로 연다/닫는다.
     * close 순서: 런타임들(WASI·spawn 실행기) → 단독 소유 락 → 임시 저장소. 앞 단계가 실패해도 뒤는 반드시 돈다.
     */
    internal class RuntimeHandle(
        internal val rt: JvmVfsRuntime,
        internal val guestPath: String,
        private val hostTmp: Path,
        internal val ownerLock: DbOwnerLock?,   // null = :memory:
        private val deleteTmpOnClose: Boolean,
        private val tmpFs: java.nio.file.FileSystem? = null,   // TempStore.JVM_HEAP 의 인메모리 FS
        private val mainFile: Path? = null,                    // §24 소유권 pin (null = :memory:)
        private val shared: SharedVfs,
        private val preopens: Map<String, Path>,
        private val base: RuntimeSpec,
        private val baseExecutor: java.util.concurrent.ExecutorService?,
    ) {
        private val closed = AtomicBoolean(false)
        private val connRuntimes = ConcurrentHashMap.newKeySet<JvmVfsRuntime>()
        /** [rt] 와 다른 설정의 공유 메모리 모드 런타임 — 설정마다 하나, 핸들과 같이 닫힌다. */
        private val groups = HashMap<RuntimeSpec, JvmVfsRuntime>()

        internal fun newRuntime(spec: RuntimeSpec, executor: java.util.concurrent.ExecutorService?) =
            JvmVfsRuntime(preopens, spec.fixedHeapMiB * 1024 * 1024, executor, spec.yieldEveryOps, shared,
                spec.memoryMode.perConnection, spec.linearMemory, spec.extensions)

        /**
         * 새 커넥션이 쓸 런타임과, 호출측이 그것을 소유(close)하는지.
         * 커넥션별 모드 = 새 런타임(소유), 공유 모드 = [base] 와 같으면 [rt], 아니면 설정별 공용 런타임 (실행기는 처음 만든 쪽 것).
         */
        internal fun connectionRuntime(spec: RuntimeSpec = base, executor: java.util.concurrent.ExecutorService? = baseExecutor): Pair<JvmVfsRuntime, Boolean> {
            check(!closed.get()) { "runtime closed" }
            if (spec.memoryMode.perConnection)
                return newRuntime(spec, executor).also { r -> connRuntimes += r; r.onClose = { connRuntimes -= r } } to true
            if (spec == base) return rt to false
            return synchronized(groups) {
                check(!closed.get()) { "runtime closed" }
                groups.getOrPut(spec) { newRuntime(spec, executor) }
            } to false
        }

        /** 지금 살아 있는 이 핸들의 런타임 전부 — 진단·측정용. */
        internal fun runtimes(): List<JvmVfsRuntime> =
            listOf(rt) + synchronized(groups) { groups.values.toList() } + connRuntimes.filterNot { it.isClosed }

        fun spawnPort(readOnly: Boolean, spec: RuntimeSpec, executor: java.util.concurrent.ExecutorService?, release: Runnable): WorkerDbPort {
            val (crt, owned) = connectionRuntime(spec, executor)
            if (!owned) return WorkerDbPort.spawn(crt, guestPath, readOnly, hostTmp, release)
            return try {
                WorkerDbPort.spawn(crt, guestPath, readOnly, hostTmp) {
                    try { release.run() } finally { crt.close() }
                }
            } catch (t: Throwable) {
                runCatching { crt.close() }
                throw t
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                synchronized(groups) { groups.values.toList().also { groups.clear() } }.forEach { runCatching { it.close() } }
                rt.close()
            } finally {
                mainFile?.let { HostFileOwners.unpin(it, rt.fileOwner) }
                ownerLock?.close()
                tmpFs?.let { runCatching { it.close() } }
                if (deleteTmpOnClose && tmpFs == null) runCatching {
                    Files.list(hostTmp).use { l -> l.forEach { Files.deleteIfExists(it) } }
                    Files.deleteIfExists(hostTmp)
                }
            }
        }
    }

    /** 런타임(= wasm 메모리 하나)을 만드는 설정 — 커넥션마다 달라도 되는 옵션 (§51). 실행기는 넣지 않는다 (객체 동일성). */
    internal data class RuntimeSpec(
        val memoryMode: MemoryMode,
        val linearMemory: LinearMemory,
        val fixedHeapMiB: Int,
        val yieldEveryOps: Int,
        val extensions: Int,
    ) {
        companion object {
            fun of(o: SqliteOptions) = RuntimeSpec(o.memoryMode, o.linearMemory ?: o.memoryMode.defaultLinearMemory(),
                o.fixedHeapMiB ?: 0, o.yieldEveryOps, SqliteExtension.mask(o.extensions))
        }
    }

    companion object {
        /**
         * 커넥션(포트)마다 자기만의 `:memory:` DB 를 갖는 DataSource (§42) — 서로 공유하지 않는다 (SQLite 기본 `:memory:` 시맨틱).
         * 파일이 없으므로 파일 단위 옵션(락·임시 저장소·ATTACH)은 쓰지 않는다.
         */
        @JvmStatic
        @JvmOverloads
        fun inMemory(options: SqliteOptions = SqliteOptions()): SqliteDataSource =
            SqliteDataSource(openMemoryHandle(options), options)

        /**
         * 파일 런타임 + 준비 공통 경로 ([SqliteWal] 과 공유):
         * **단독 소유 락([DbOwnerLock]) 선획득** → "/db"(데이터) + "/tmp"(sorter PMA 스필·VACUUM·
         * 임시 테이블) preopen → 파일 선-생성 + WAL 영속화 (동시 생성/wal-index 초기화 경합 방지).
         * 파일 단위 상태([SharedVfs])는 여기서 하나 만들고, 런타임은 [RuntimeHandle.connectionRuntime] 이 설정대로 붙인다 (§51).
         */
        internal fun openRuntimeHandle(hostDir: Path, fileName: String, options: SqliteOptions = SqliteOptions()): RuntimeHandle {
            val nativeLocking = options.locking == Locking.NATIVE
            val ownerLock = DbOwnerLock.acquire(hostDir, fileName, shared = nativeLocking)
            var tmpFs: java.nio.file.FileSystem? = null
            try {
                val tmp = when (options.tempStore) {
                    TempStore.DISK -> hostDir.resolve(".tmp").also { Files.createDirectories(it) }
                    TempStore.JVM_HEAP -> heapTmpDir().also { tmpFs = it.fileSystem }
                }
                // ATTACH 허용 디렉터리 (§24): guest 경로 = 호스트 절대 경로 그대로 → `ATTACH '/abs/dir/x.db'` 가 그대로 통한다
                val attach = options.attachDirs.associate { d -> SqliteOptions.attachPath(d) to d.toAbsolutePath().normalize() }
                val preopens = mapOf("/db" to hostDir, "/tmp" to tmp) + attach
                val shared = SharedVfs(nativeLocking).also { it.pageCache.enabled = options.jvmPageCache }
                val spec = RuntimeSpec.of(options)
                val rt = JvmVfsRuntime(preopens, spec.fixedHeapMiB * 1024 * 1024, options.executor, spec.yieldEveryOps, shared,
                    spec.memoryMode.perConnection, spec.linearMemory, spec.extensions)
                val mainFile = hostDir.resolve(fileName)
                try {
                    HostFileOwners.pin(mainFile, rt.fileOwner)   // 이 파일 묶음의 자기 파일 — 다른 DataSource 의 ATTACH 를 막는다
                    val guestPath = "/db/$fileName"
                    val init = rt.openDb(guestPath)
                    val mode = rt.scalarText(init, "PRAGMA journal_mode=WAL")
                    // §32 WAL 전용 — 다른 프로세스가 롤백 저널 모드로 쓰는 중이면 전환이 실패한다 (기본 모드는 단독 소유라 늘 성공)
                    check(!nativeLocking || mode.equals("wal", ignoreCase = true)) { "Locking.NATIVE 는 WAL 전용: journal_mode=$mode" }
                    rt.closeDb(init)
                    return RuntimeHandle(rt, guestPath, tmp, ownerLock, deleteTmpOnClose = false, tmpFs = tmpFs, mainFile = mainFile,
                        shared = shared, preopens = preopens, base = spec, baseExecutor = options.executor)
                } catch (t: Throwable) {
                    HostFileOwners.unpin(mainFile, rt.fileOwner)
                    runCatching { rt.close() }
                    throw t
                }
            } catch (t: Throwable) {
                ownerLock.close()
                tmpFs?.let { runCatching { it.close() } }
                throw t
            }
        }

        /** JVM 힙 인메모리 "/tmp" (§40 [HeapFileSystem], 의존성 없음) — 64 KiB 블록으로 커지고, 파일이 지워지고 닫히면 GC 된다. */
        private fun heapTmpDir(): Path =
            HeapFileSystem.create().getPath("/tmp").also { Files.createDirectories(it) }

        /** `:memory:` 런타임 — 워커별 사유 인메모리 DB. backup/restore 중계용 "/tmp" preopen. */
        internal fun openMemoryHandle(options: SqliteOptions = SqliteOptions()): RuntimeHandle {
            val tmp = Files.createTempDirectory("sqlite-jvm-mem")
            try {
                val shared = SharedVfs().also { it.pageCache.enabled = options.jvmPageCache }
                val spec = RuntimeSpec.of(options)
                val preopens = mapOf("/tmp" to tmp)
                val rt = JvmVfsRuntime(preopens, spec.fixedHeapMiB * 1024 * 1024, options.executor, spec.yieldEveryOps, shared,
                    spec.memoryMode.perConnection, spec.linearMemory, spec.extensions)
                return RuntimeHandle(rt, ":memory:", tmp, ownerLock = null, deleteTmpOnClose = true,
                    shared = shared, preopens = preopens, base = spec, baseExecutor = options.executor)
            } catch (t: Throwable) {
                runCatching { Files.deleteIfExists(tmp) }
                throw t
            }
        }
    }
}

/**
 * 워커 1개(= 독립 WAL 커넥션)를 소유하는 JDBC 형 커넥션. 스레드 안전 — 여러 caller 가 동시에 부르면
 * 워커의 per-child 락에서 하나씩 실행된다 (JDBC Connection 과 같은 "한 커넥션 = 한 실행 스트림" 시맨틱).
 */
class SqliteConnection internal constructor(
    private val ds: SqliteDataSource,
    /** 이 커넥션의 런타임 — 공유 모드면 DataSource 의 것, 커넥션별 모드(§27)면 이 커넥션 전용. */
    private val rt: JvmVfsRuntime,
    private val worker: SqliteWorker,
    private val ownsRuntime: Boolean = false,
) : AutoCloseable {

    private val closed = AtomicBoolean(false)
    private val statements = ConcurrentHashMap.newKeySet<SqlitePreparedStatement>()

    /**
     * 실행 중인 문장을 중단한다 (JDBC `Statement.cancel()` 대응) — 워커의 sqlite3* 에
     * `sqlite3_interrupt` 플래그를 세워, 진행 중 문장이 rc=9(SQLITE_INTERRUPT)로 즉시 풀린다.
     * 실행 중 문장이 없으면 no-op. 커넥션은 취소 후에도 계속 사용 가능.
     */
    /**
     * 런타임 로드 wasm 확장(§28 시제품)을 이 커넥션에 붙인다. SQL `load_extension()` 은 계속 막혀 있고 이 Java API 로만 붙는다.
     * 확장은 이 커넥션의 메모리·sqlite3 API 를 그대로 쓸 수 있으니 네이티브 확장과 같은 신뢰가 필요하다.
     */
    fun loadExtension(ext: WasmExtension) {
        check(!closed.get()) { "connection closed" }
        val rc = worker.attachExtension(ext)
        check(rc == 0) { "확장 ${ext.name} 초기화 rc=$rc" }
    }

    fun cancel() {
        worker.interrupt()
    }

    /** ?-바인딩 prepared statement 생성 — stmt 는
     *  이 커넥션의 워커 소유 (LRU 캐시 밖, [SqlitePreparedStatement.close] 까지). */
    fun prepare(sql: String): SqlitePreparedStatement {
        val (st, n) = submitTask { s -> s.prepareUser(sql) }
        val ps = SqlitePreparedStatement(this, st, n, sql)
        statements += ps
        return ps
    }

    /** DDL/DML 실행. [params] = ?-바인딩 값 (1-based 순서). rc!=0 이면 예외 (errmsg 포함). */
    fun execute(sql: String, vararg params: Any?) {
        val r = submit(sql, isQuery = false, params.toList())
        check(r.rc == 0) { "execute rc=${r.rc} (${r.text}): $sql" }
    }

    /** SELECT 첫 행 첫 컬럼을 정수로. [params] = ?-바인딩 값. */
    fun queryLong(sql: String, vararg params: Any?): Long {
        val r = submit(sql, isQuery = true, params.toList())
        check(r.rc == 0) { "query rc=${r.rc} (${r.text}): $sql" }
        return r.long
    }

    /** SELECT 첫 행 첫 컬럼을 텍스트로. 빈 결과 "". [params] = ?-바인딩 값. */
    fun queryText(sql: String, vararg params: Any?): String {
        val r = submit(sql, isQuery = true, params.toList())
        check(r.rc == 0) { "query rc=${r.rc} (${r.text}): $sql" }
        return r.text
    }

    /**
     * 다중 행/열 SELECT — 전 행을 **한 워커 태스크로** materialize (행당 왕복 없음, 스냅샷 원자적).
     * 결과 전체가 JVM 힙에 올라오므로 대형 결과는 LIMIT 로 제한할 것.
     */
    fun query(sql: String, vararg params: Any?): List<SqliteRow> {
        val p = params.toList()
        return submitTask { s -> s.queryRows(sql, p) }
    }

    /**
     * [query] 와 같은 결과를 WasmGC 브리지로 — step/column 루프가 wasm 안에서 돌고 행이 GC 배열로
     * 한 번에 JVM 으로 넘어온다 (컬럼당 export 왕복 없음).
     */
    fun queryGc(sql: String, vararg params: Any?): List<SqliteRow> {
        val p = params.toList()
        return submitTask { s -> s.queryRowsGc(sql, p) }
    }

    /**
     * 스트리밍 SELECT — 워커 위에서 행마다 [onRow] 호출, false 반환 시 중단. 전 행을 모으지 않으므로
     * 대형 결과에 적합. 콜백 안에서 이 커넥션을 다시 쓰면 안 된다 (같은 워커 위 재진입).
     * @return 전달한 행 수
     */
    fun forEachRow(sql: String, vararg params: Any?, onRow: (SqliteRow) -> Boolean): Int {
        val p = params.toList()
        return submitTask { s -> s.forEachRow(sql, p, onRow) }
    }

    /**
     * Java/Kotlin 람다 스칼라 함수 등록. 람다는 이 커넥션의 워커 스레드에서 호출된다.
     * 예외는 SQL 오류(`sqlite3_result_error`)로 바뀐다.
     */
    fun createFunction(name: String, nArgs: Int, deterministic: Boolean = true, fn: SqlScalarFunction) {
        register(name, nArgs, deterministic, LambdaUdf(fn, null), window = false)
    }

    /**
     * Java/Kotlin 람다 집계 함수(UDAF) 등록. 누적기 `A` 는 임의의 JVM 객체 — WasmGC externref 테이블에
     * 보관되고 핸들만 `sqlite3_aggregate_context` 에 들어간다. [SqlAggregate.inverse] 가 있으면
     * 윈도우 함수로 등록된다 (`OVER (ROWS ...)` 에서 xInverse/xValue 사용).
     */
    @Suppress("UNCHECKED_CAST")
    fun <A> createAggregate(name: String, nArgs: Int, agg: SqlAggregate<A>, deterministic: Boolean = true) {
        register(name, nArgs, deterministic, LambdaUdf(null, agg as SqlAggregate<Any?>), window = agg.inverse != null)
    }

    /**
     * 가상 테이블 모듈 등록 (BUILD.md §30). 이 커넥션에서만 유효하다. [eponymousOnly] = `CREATE VIRTUAL TABLE` 없이
     * 모듈 이름으로만 쓰는 테이블 (테이블 값 함수 등).
     */
    fun createModule(name: String, module: VirtualTableModule, eponymousOnly: Boolean = false) {
        val rc = submitTask { s -> s.createModule(name, module, eponymousOnly, rt.cbPtrs) }
        check(rc == 0) { "create module rc=$rc: $name" }
    }

    /**
     * 람다 테이블 값 함수 (§30): `SELECT * FROM name(arg1, arg2)`. [columns] = 출력 컬럼, [params] = 인자 (순서대로,
     * 기본값이 있으면 생략 가능). [fn] 은 filter 마다 불려 행을 만든다 — 이 커넥션의 워커 스레드에서.
     */
    fun createTableFunction(name: String, columns: List<String>, params: List<TableParam>, fn: SqlTableFunction) =
        createModule(name, TableFunctionModule(name, columns, params, fn), eponymousOnly = true)

    /** 읽기 전용 컬렉션 테이블 (§30): `SELECT * FROM name` 이 스캔마다 [source] 를 다시 순회한다. */
    fun <T> createCollectionTable(name: String, source: Iterable<T>, columns: List<TableColumn<T>>) =
        createModule(name, IterableTableModule(source, columns), eponymousOnly = true)

    /**
     * 쓰기 가능한 컬렉션 테이블 (§30): rowid = [map] 의 키. INSERT/UPDATE 는 [toEntity] 로 원소를 만든다 (값 = 컬럼 순서).
     * 트랜잭션을 지킨다 — ROLLBACK, ROLLBACK TO, 실패한 문장은 맵 변경도 되돌린다.
     */
    fun <T> createCollectionTable(name: String, map: MutableMap<Long, T>, columns: List<TableColumn<T>>, toEntity: (List<Any?>) -> T) =
        createModule(name, MapTableModule(map, columns, toEntity), eponymousOnly = true)

    /** 모듈 제거. 이미 연결된 테이블은 커넥션이 놓을 때까지 남는다 (SQLite 시맨틱). */
    fun dropModule(name: String) {
        val rc = submitTask { s -> s.dropModule(name) }
        check(rc == 0) { "drop module rc=$rc: $name" }
    }

    /** 이 커넥션에 등록한 함수 제거 (sqlite 가 xDestroy 로 레지스트리를 해제한다). */
    fun dropFunction(name: String, nArgs: Int) {
        val rc = submitTask { s -> s.dropFunction(name, nArgs) }
        check(rc == 0) { "drop function rc=$rc: $name" }
    }

    private fun register(name: String, nArgs: Int, deterministic: Boolean, udf: LambdaUdf, window: Boolean) {
        val flags = if (deterministic) FunctionFlags.UTF8 or FunctionFlags.DETERMINISTIC else FunctionFlags.UTF8
        val kind = when {
            udf.isScalar -> FunctionKind.SCALAR
            window -> FunctionKind.WINDOW
            else -> FunctionKind.AGGREGATE
        }
        val rc = submitTask { s -> s.createFunction(name, nArgs, flags, udf, kind, rt.cbPtrs) }
        check(rc == 0) { "create function rc=$rc: $name" }
    }

    private fun submit(sql: String, isQuery: Boolean, params: List<Any?>): SqlResult {
        check(!closed.get()) { "Connection closed" }
        return worker.run(sql, isQuery, params)
    }

    /** [SqlitePreparedStatement] 용 클로저 실행 — caller 스레드에서 직접 (per-child 락 직렬화). */
    internal fun <T> submitTask(fn: (SqliteWorker.Session) -> T): T {
        check(!closed.get()) { "Connection closed" }
        return worker.run(fn)
    }

    internal fun onStatementClosed(ps: SqlitePreparedStatement) {
        statements -= ps
    }

    /** 워커 종료 — in-flight 호출은 per-child 락으로 자연 대기. 멱등. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // 열린 stmt 는 닫힘 표시만 — 실제 finalize 는 워커 종료(Session.close)가 일괄 수행
        statements.forEach { it.markClosed() }
        statements.clear()
        try {
            worker.stop()
        } catch (t: Throwable) {
            // 워커를 못 닫았다(실행 중 문장이 끝나지 않음) — 런타임을 그 밑에서 닫지 않고, DataSource 목록에도 남겨
            // 나중에 다시 닫을 수 있게 한다 (§48: 전엔 영영 새었다).
            closed.set(false)
            throw t
        }
        if (ownsRuntime) runCatching { rt.close() }
        ds.onConnectionClosed(this)
    }
}

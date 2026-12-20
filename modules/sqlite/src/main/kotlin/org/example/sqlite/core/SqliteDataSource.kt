package org.example.sqlite.core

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
@OptIn(InternalRuntimeApi::class)
class SqliteDataSource @JvmOverloads constructor(
    hostDir: Path,
    fileName: String,
    private val options: SqliteOptions = SqliteOptions(),
) : AutoCloseable {

    private val handle: RuntimeHandle =
        openRuntimeHandle(hostDir, fileName, options.tempStore, options.fixedHeapMiB ?: 0, options.guestThreads, options.yieldEveryOps, options.attachDirs, options.linearMemory, options.memoryMode, options.nativeLocking)
    internal val rt: JvmVfsRuntime get() = handle.rt
    private val connections = ConcurrentHashMap.newKeySet<SqliteConnection>()
    private val closed = AtomicBoolean(false)

    init {
        rt.pageCache.enabled = options.jvmPageCache && !options.nativeLocking
    }

    /** 커넥션 생성 — 워커를 그때그때 spawn (open+WAL+warmup 완료 후 반환). */
    fun getConnection(): SqliteConnection {
        check(!closed.get()) { "DataSource closed" }
        // §27 커넥션별 메모리 모드면 커넥션마다 런타임 하나 (커넥션이 소유, close 때 함께 닫힘)
        val crt = handle.connectionRuntime()
        val con = try {
            SqliteConnection(this, crt, crt.newWorker(handle.guestPath), ownsRuntime = crt !== rt)
        } catch (t: Throwable) {
            if (crt !== rt) runCatching { crt.close() }
            throw t
        }
        connections += con
        // close() 와 경합했으면 방금 만든 커넥션은 close() 의 스냅샷에 빠졌을 수 있다 → 직접 닫는다.
        if (closed.get()) { con.close(); error("DataSource closed") }
        options.cacheSizeKiB?.let { kib ->
            runCatching { con.execute("PRAGMA cache_size=-$kib") }.onFailure { con.close(); throw it }
        }
        return con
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
        try {
            connections.toList().forEach { it.close() }
        } finally {
            handle.close()
        }
    }

    /**
     * 불투명 런타임 핸들 — 내부 런타임/락 구조는 감추고, 포트 spawn 과 close 만 노출한다.
     * core 밖에서 구현 불가(sealed)이고, 획득은 [openRuntime]/[openMemoryRuntime](opt-in)로만.
     */
    sealed interface IRuntimeHandle {
        /** 이 핸들의 커넥션-메모리 관계 (§27). */
        val memoryMode: MemoryMode

        /** 이 런타임 위에 워커 포트 1개 spawn — 같은 핸들의 포트들은 런타임을 공유한다. */
        fun spawnPort(readOnly: Boolean, release: Runnable): WorkerDbPort

        /** 런타임 종료 + 단독 소유 락 반납 + 임시 저장소(디스크 `:memory:` 디렉터리 / JVM 힙 FS) 정리. 멱등. */
        fun close()
    }

    /**
     * 런타임 수명의 **유일한 주인** — [SqliteDataSource]·[SqliteWal]·JDBC 가 모두 이것 하나로 연다/닫는다.
     * close 순서: 런타임(WASI·spawn 실행기) → 단독 소유 락 → 임시 저장소. 앞 단계가 실패해도 뒤는 반드시 돈다.
     */
    internal class RuntimeHandle(
        internal val rt: JvmVfsRuntime,
        internal val guestPath: String,
        private val hostTmp: Path,
        internal val ownerLock: DbOwnerLock?,   // null = :memory:
        private val deleteTmpOnClose: Boolean,
        private val tmpFs: java.nio.file.FileSystem? = null,   // TempStore.JVM_HEAP 의 인메모리 FS
        private val mainFile: Path? = null,                    // §24 소유권 pin (null = :memory:)
        override val memoryMode: MemoryMode,
        /** §27 커넥션별 메모리 모드면 커넥션 런타임을 만드는 법 (null = 공유 모드, 모든 커넥션이 [rt]). */
        private val perConnection: (() -> JvmVfsRuntime)? = null,
    ) : IRuntimeHandle {
        private val closed = AtomicBoolean(false)

        /** 새 커넥션이 쓸 런타임 — 공유 모드는 [rt], 커넥션별 모드는 새 런타임(호출측이 소유·close). */
        internal fun connectionRuntime(): JvmVfsRuntime {
            check(!closed.get()) { "runtime closed" }
            val f = perConnection ?: return rt
            return f().also { r -> connRuntimes += r; r.onClose = { connRuntimes -= r } }
        }

        private val connRuntimes = ConcurrentHashMap.newKeySet<JvmVfsRuntime>()

        /** 지금 살아 있는 이 핸들의 런타임 전부 (기본 런타임 + 커넥션별 모드의 커넥션 런타임) — 진단·측정용. */
        internal fun runtimes(): List<JvmVfsRuntime> = listOf(rt) + connRuntimes.filterNot { it.isClosed }

        override fun spawnPort(readOnly: Boolean, release: Runnable): WorkerDbPort {
            val crt = connectionRuntime()
            if (crt === rt) return WorkerDbPort.spawn(rt, guestPath, readOnly, hostTmp, release)
            return try {
                WorkerDbPort.spawn(crt, guestPath, readOnly, hostTmp) {
                    try { release.run() } finally { crt.close() }
                }
            } catch (t: Throwable) {
                runCatching { crt.close() }
                throw t
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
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

    companion object {
        /**
         * 파일 런타임 + 준비 공통 경로 ([SqliteWal] 과 공유):
         * **단독 소유 락([DbOwnerLock]) 선획득** → "/db"(데이터) + "/tmp"(sorter PMA 스필·VACUUM·
         * 임시 테이블) preopen → 파일 선-생성 + WAL 영속화 (동시 생성/wal-index 초기화 경합 방지).
         */
        @InternalRuntimeApi
        @JvmOverloads
        fun openRuntime(
            hostDir: Path,
            fileName: String,
            tempStore: TempStore = TempStore.DISK,
            fixedHeapMiB: Int = 0,
            guestThreads: java.util.concurrent.Executor? = null,
            yieldEveryOps: Int = 0,
        ): IRuntimeHandle = openRuntimeHandle(hostDir, fileName, tempStore, fixedHeapMiB, guestThreads, yieldEveryOps)

        internal fun openRuntimeHandle(
            hostDir: Path,
            fileName: String,
            tempStore: TempStore = TempStore.DISK,
            fixedHeapMiB: Int = 0,
            guestThreads: java.util.concurrent.Executor? = null,
            yieldEveryOps: Int = 0,
            attachDirs: List<Path> = emptyList(),
            linearMemory: LinearMemory? = null,
            memoryMode: MemoryMode = MemoryMode.default(),
            nativeLocking: Boolean = java.lang.Boolean.getBoolean("sqlol.nativeLocking"),
        ): RuntimeHandle {
            if (nativeLocking) {
                if (System.getProperty("os.name").orEmpty().startsWith("Windows"))
                    throw UnsupportedOperationException("nativeLocking 은 Windows 를 지원하지 않는다 (POSIX fcntl 락 전제)")
                require(!memoryMode.singleThreaded) { "nativeLocking 은 PER_CONNECTION_NO_THREADS 와 같이 쓸 수 없다" }
            }
            val ownerLock = DbOwnerLock.acquire(hostDir, fileName, shared = nativeLocking)
            var tmpFs: java.nio.file.FileSystem? = null
            try {
                val tmp = when (tempStore) {
                    TempStore.DISK -> hostDir.resolve(".tmp").also { Files.createDirectories(it) }
                    TempStore.JVM_HEAP -> heapTmpDir().also { tmpFs = it.fileSystem }
                }
                // ATTACH 허용 디렉터리 (§24): guest 경로 = 호스트 절대 경로 그대로 → `ATTACH '/abs/dir/x.db'` 가 그대로 통한다
                val attach = attachDirs.associate { d -> SqliteOptions.attachPath(d) to d.toAbsolutePath().normalize() }
                val preopens = mapOf("/db" to hostDir, "/tmp" to tmp) + attach
                val mem = linearMemory ?: memoryMode.defaultLinearMemory()
                // §27 커넥션별: 모든 런타임이 같은 SharedVfs(락·wal-index 원본·페이지 캐시·파일 소유자)를 쓴다
                val shared = if (memoryMode.perConnection) SharedVfs() else null
                fun newRt() = JvmVfsRuntime(preopens, fixedHeapMiB * 1024 * 1024, guestThreads, yieldEveryOps, shared, mem, memoryMode.singleThreaded, nativeLocking)
                val rt = newRt()
                val mainFile = hostDir.resolve(fileName)
                try {
                    HostFileOwners.pin(mainFile, rt.fileOwner)   // 이 런타임(묶음)의 자기 파일 — 다른 런타임의 ATTACH 를 막는다
                    val guestPath = "/db/$fileName"
                    val init = rt.openDb(guestPath)
                    val mode = rt.scalarText(init, "PRAGMA journal_mode=WAL")
                    // §32 WAL 전용 — 다른 프로세스가 롤백 저널 모드로 쓰는 중이면 전환이 실패한다 (기본 모드는 단독 소유라 늘 성공)
                    check(!nativeLocking || mode.equals("wal", ignoreCase = true)) { "nativeLocking 은 WAL 전용: journal_mode=$mode" }
                    rt.closeDb(init)
                    return RuntimeHandle(rt, guestPath, tmp, ownerLock, deleteTmpOnClose = false, tmpFs = tmpFs, mainFile = mainFile,
                        memoryMode = memoryMode, perConnection = if (shared != null) ::newRt else null)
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

        /**
         * jimfs(+guava ~3MB)는 [TempStore.JVM_HEAP] 에서만 쓰는 **선택 의존성** (compileOnly) — 없으면 쓸 의존성을 알려 준다.
         * 클래스를 직접 건드리기 전에 확인해야 NoClassDefFoundError 대신 이 메시지가 나간다.
         */
        internal fun requireJimfs(loader: ClassLoader?) {
            try { Class.forName("com.google.common.jimfs.Jimfs", false, loader) }
            catch (e: ClassNotFoundException) {
                throw IllegalStateException(
                    "TempStore.JVM_HEAP 은 선택 의존성 com.google.jimfs:jimfs 가 필요합니다 (예: implementation(\"com.google.jimfs:jimfs:1.3.2\"))", e)
            }
        }

        /** JVM 힙 인메모리 "/tmp" — 블록 단위로 커지고, 파일이 지워지고 닫히면 블록이 GC 된다. */
        private fun heapTmpDir(): Path {
            requireJimfs(SqliteDataSource::class.java.classLoader)
            val fs = com.google.common.jimfs.Jimfs.newFileSystem(
                com.google.common.jimfs.Configuration.unix().toBuilder()
                    // endive WASI 의 path_filestat_get 이 "unix:*" 속성을 읽는다 (없으면 NPE → wasm 관통
                    // → SQLite 뮤텍스 고아 → 다른 커넥션 교착). unix 뷰까지 켠다.
                    .setAttributeViews("basic", "owner", "posix", "unix")
                    .setBlockSize(64 * 1024)
                    .setMaxCacheSize(0)        // 해제 블록을 캐시하지 않음 → 즉시 GC 대상
                    .build()
            )
            return fs.getPath("/tmp").also { Files.createDirectories(it) }
        }

        /** `:memory:` 런타임 — 워커별 사유 인메모리 DB. backup/restore 중계용 "/tmp" preopen. */
        @InternalRuntimeApi
        fun openMemoryRuntime(): IRuntimeHandle = openMemoryRuntime(MemoryMode.default())

        internal fun openMemoryRuntime(memoryMode: MemoryMode): IRuntimeHandle {
            val tmp = Files.createTempDirectory("sqlite-jvm-mem")
            try {
                val shared = if (memoryMode.perConnection) SharedVfs() else null
                val mem = memoryMode.defaultLinearMemory()
                fun newRt() = JvmVfsRuntime(mapOf("/tmp" to tmp), 0, null, 0, shared, mem, memoryMode.singleThreaded)
                val rt = newRt()
                return RuntimeHandle(rt, ":memory:", tmp, ownerLock = null, deleteTmpOnClose = true,
                    memoryMode = memoryMode, perConnection = if (shared != null) ::newRt else null)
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
        rt.interruptDb(worker.dbPtr)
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
        } finally {
            if (ownsRuntime) runCatching { rt.close() }
            ds.onConnectionClosed(this)
        }
    }
}

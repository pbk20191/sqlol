package org.example.sqlite.core

import run.endive.runtime.ByteArrayMemory
import run.endive.runtime.HostFunction
import run.endive.runtime.ImportMemory
import run.endive.runtime.ImportValues
import run.endive.runtime.Instance
import run.endive.runtime.Memory
import run.endive.runtime.Store
import run.endive.runtime.WasmFunctionHandle
import run.endive.wasm.types.ExternalType
import run.endive.wasm.types.MemoryLimits
import run.endive.wasm.types.ValType
import run.endive.wasi.WasiOptions
import run.endive.wasi.WasiPreview1
import com.example.wasm.JvmVfsModule
import org.example.sqlite.core.dylink.SideModuleRegistry
import com.example.wasm.JvmVfsModule_ModuleExports
import run.endive.wasm.types.FunctionType
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.function.Consumer
import java.util.function.LongConsumer
import kotlin.concurrent.read
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.concurrent.write

/**
 * `wasm32-wasi-threads` SQLite + 커스텀 JVM VFS 런타임 (다중 커넥션 WAL).
 *
 * Chicory **AOT** 모듈([JvmVfsModule]) + 컴파일타임 타입드 export 인터페이스
 * ([JvmVfsModule_ModuleExports]) 기반. 공유 linear memory 1개([ByteArrayMemory])를 모든
 * 인스턴스가 공유하며:
 *  - 파일 I/O 는 WASI 위임(RW-락 정책), 락/shm 은 [JvmVfsLocks] + [ShmArena] (JVM 인메모리)로
 *    처리하는 커스텀 VFS(`os_jvm`)
 *  - 워커는 wasm 내부 `pthread_create` → `wasi.thread-spawn` import → `wasi_thread_start` 정석 부트스트랩
 *
 * 생성 = 배선: 프로퍼티 초기화 순서가 곧 부팅 순서다 (공유메모리 → WASI → 디스패처 → main 인스턴스
 * → `_initialize` → `install_jvm_vfs` → shm arena). 순수 JVM (네이티브/JNI 없음).
 *
 * @param preopens guest 경로 → host 디렉터리 (예: "/db" to dbDir)
 */
class JvmVfsRuntime(preopens: Map<String, Path> = emptyMap()) : AutoCloseable {

    /**
     * 공유 linear memory — [ByteArrayMemory] 는 벌크가 원래 절대 인덱스(`System.arraycopy`)라
     * position 상태가 없어 동시 접근 안전 (§9.1 함정 3 — ByteBufferMemory 한정 레이스라 래퍼 불필요).
     */
    val mem: Memory = ByteArrayMemory(MemoryLimits(INITIAL_PAGES, MAX_PAGES, true))

    internal val locks = JvmVfsLocks()
    internal val arena = ShmArena(mem)
    val workerErrors = ConcurrentLinkedQueue<Throwable>()

    /** 하이브리드 디스패처가 진짜 spawn 으로 위임한 횟수 (child 내부 pthread_create — 예: sorter 보조 스레드). */
    val delegatedSpawns = AtomicInteger()
    val wasiLock = ReentrantReadWriteLock()

    /** wasm→JVM 콜백 레지스트리 (UDF/콜레이션/훅 — user_data 키 디스패치, §10 ① helpers.c 짝). */
    val callbacks = JvmCallbacks()

    /** 호출 인스턴스 → [CallbackEnv] 캐시 — exports 파사드 생성(이름 조회 수백 건)이 비싸 인스턴스당 1회.
     *  weak: 워커/sorter 인스턴스는 커넥션 churn 으로 계속 생기고 죽는다. */
    private val envCache = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<Instance, CallbackEnv>()
    )

    private fun envOf(i: Instance): CallbackEnv =
        envCache.computeIfAbsent(i) { CallbackEnv(JvmVfsModule_ModuleExports(it), it.memory()) }

    /** [CallbackShim] 이 host 인스턴스별 [CallbackEnv] 를 얻는 통로 (같은 캐시 재사용). */
    internal fun callbackEnvOf(i: Instance): CallbackEnv = envOf(i)

    private val wasi: WasiPreview1 = WasiPreview1.builder()
        .withOptions(
            WasiOptions.builder()
                .inheritSystemStreams()
                .withRandom(ThreadLocalRandom.current())
                .apply { preopens.forEach { (guest, host) -> withDirectory(guest, host) } }
                .build()
        )
        .build()

    private val module = JvmVfsModule.load()

    /** 함수 인덱스 공간에서 `wasi.thread-spawn` 의 인덱스 (import 가 0..N-1 선점) — 테이블 ref 대상. */
    private val spawnFuncIdx: Int = run {
        var fi = 0
        val impSec = module.importSection()
        for (k in 0 until impSec.importCount()) {
            val im = impSec.getImport(k)
            if (im.importType() == ExternalType.FUNCTION) {
                if (im.module() == "wasi" && im.name() == "thread-spawn") return@run fi
                fi++
            }
        }
        error("thread-spawn import 못 찾음")
    }

    private val spawnHandle = SpawnWorkerHandle(delegatedSpawns, spawnFuncIdx) { t, e ->
        workerErrors.add(e)
    }

    /** 호스트 import 스토어 — main/child 공용 (아래 [buildHostStore]). */
    private val hostStore: Store = buildHostStore()

    val main: Instance = Instance.builder(module)
        .withMachineFactory(JvmVfsModule::create)
        .withImportValues(hostStore.toImportValues())
        .withStart(false).withInitialize(true).build()

    val exports = JvmVfsModule_ModuleExports(main)

    /**
     * 콜백 13종의 함수 포인터 공급자 — **`helpers.c` 의 `*Ptr()` 대체**.
     * 코드 0줄 shim([CallbackShim] 이 합성)의 import 인덱스를 테이블 슬롯에 심어 만든다.
     * 자세한 근거는 [CallbackShim] 참조.
     */
    internal val callbackShim = CallbackShim(this)

    /**
     * 커스텀 VFS `jvmvfs` — **`os_jvm.c` 대체**. 구조체를 Kotlin 이 조립해 등록한다.
     * 자세한 근거는 [VfsShim] 참조.
     */
    internal val vfsShim = VfsShim(this)


    init {
        exports._initialize()
        // 종전에는 `os_jvm.c` 의 `install_jvm_vfs()` 를 불렀다. 이제 [VfsShim] 이 구조체를 조립해
        // 등록한다 — wasm 쪽 C 없이 같은 VFS 다.
        vfsShim.install()
        arena.base = exports.malloc(ARENA_BYTES)
        // 콜백 슬롯은 **부팅 때** 확보한다 — child 는 이 이후에만 생기므로, 훅만으로 전 인스턴스가
        // 같은 인덱스를 갖게 된다 (지연 예약이면 그 전에 생긴 child 를 따로 추적해야 한다).
        callbackShim.reserve()
    }

    /**
     * 런타임에 로드한 sqlite 확장(dylink side module) 레지스트리 — [loadExtension] 참조.
     * child 팬아웃을 위해 [SpawnWorkerHandle.onChildCreated] 에 연결된다.
     */
    internal val extensions = SideModuleRegistry(this)

    init {
        // child 가 만들어질 때마다 로드된 확장을 그 child 에도 붙인다 (불변식 8).
        // route A(= pthread_create 안)에서 불릴 수 있어 attachTo 는 예외를 던지지 않는다(불변식 3).
        // child 도 같은 스토어에서 import 를 받는다 — 이름 기준이라 순서 함정이 없다.
        spawnHandle.childImports = { hostStore.toImportValues() }
        spawnHandle.onChildCreated = { child ->
            vfsShim.attachTo(child)           // VFS 슬롯 — 위임이 **이 child 의** 인스턴스로 돌아야 한다
            callbackShim.attachTo(child)      // 콜백 슬롯 — sorter(손자 인스턴스)까지 포함
            extensions.attachTo(child)        // 로드된 dylink 확장
        }
    }

    /**
     * sqlite 확장을 **런타임에** 로드한다 (`sqlite-vec` 등).
     *
     * 확장은 `wasi-sdk 34` 로 이렇게 빌드한 것이어야 한다 (BUILD.md §14):
     * ```
     * clang --target=wasm32-wasip1-threads -pthread -O2 -fPIC -shared      *       -Wl,--unresolved-symbols=import-dynamic -o ext.wasm ext.c
     * ```
     * 로드 후에는 `sqlite3_auto_extension` 에 등록되어 **이후 열리는 모든 커넥션**이 자동 초기화된다.
     *
     * **호출 시점**: main 인스턴스 export 를 직접 부르므로(불변식 6) 커넥션을 열기 전, 런타임 셋업
     * 단계에서 호출한다. 같은 파일을 공유하는 런타임은 [DbOwnerLock] 이 하나로 강제하므로 확장 집합은
     * 그 런타임을 쓰는 모든 커넥션에 **누적**된다.
     *
     * @param name  진단 메시지용 이름 (파일명 등)
     * @param wasm  `-fPIC -shared` 산출물 바이트
     */
    /** 테스트 감시용 — child import 가 폴백 경로를 탄 횟수 (정상 부팅에서 0). */
    internal fun spawnHandleFallbacks(): Int = spawnHandle.childImportsFallbacks.get()

    fun loadExtension(name: String, wasm: ByteArray) {
        extensions.load(name, wasm)
    }

    /** helpers.c 콜백의 테이블 슬롯 (wasm 함수 포인터 = 테이블 인덱스) — create_function 등에 전달. */
    class CallbackPtrs(
        val xFunc: Int, val xStep: Int, val xFinal: Int, val xValue: Int, val xInverse: Int,
        val xDestroy: Int, val xCompare: Int, val xDestroyCollation: Int,
        val xBusy: Int, val xProgress: Int, val xCommit: Int, val xRollback: Int, val xUpdate: Int,
    )

    /**
     * 콜백의 wasm 함수 포인터(= 테이블 인덱스) — `create_function_v2`/`collation_v2`/훅 등록에 전달.
     *
     * 종전에는 `helpers.c` 가 만든 슬롯(`exports.xFuncPtr()` …)을 썼다. 이제 [callbackShim] 이
     * C 없이 같은 것을 제공한다 — sqlite 는 이 인덱스를 공유 메모리에 보관하므로 **모든 인스턴스에서
     * 동일**해야 하고, shim 이 그 불변식을 담당한다.
     */
    val cbPtrs: CallbackPtrs get() = callbackShim.ptrs()

    /** WASI(RW-락) + thread-spawn 디스패처 + VFS(락/shm) + 공유메모리 import 배선. */
    /**
     * 호스트 측 import 전부를 담은 [Store] — main 과 **모든 child** 가 같은 것을 쓴다.
     * `(module, name)` 키라 나중에 넣은 것이 이기므로, "전부 등록 → 특수한 것만 덮어쓰기" 로
     * 정책을 표현할 수 있다.
     */
    private fun buildHostStore(): Store {
        // i.memory() = ByteArrayMemory → readCString 이 이미 단건 absolute (§9.1 함정 3 해소)
        fun cstr(i: Instance, p: Long) = i.memory().readCString(p.toInt())
        fun hf(name: String, np: Int, body: (Instance, LongArray) -> Long) =
            HostFunction("vfs", name, FunctionType.of(List(np) { ValType.I32 }, listOf(ValType.I32))) { i, a ->
                longArrayOf(body(i, a))
            }

        // VFS import — **문자열은 `open` 에서 한 번만** 다룬다. 나머지는 i32 fileId 라
        // 호출마다 하던 `readCString`(UTF-8 디코드 + String 할당)과 해시 조회가 사라진다
        // (`xShmLock` 은 WAL 트랜잭션마다 도는 경로다). 자세한 근거는 [JvmVfsLocks] 참조.
        val vfsImports = arrayOf(
            hf("open", 1) { i, a -> locks.idFor(cstr(i, a[0])).toLong() },
            hf("lock", 3) { _, a -> locks.lock(a[0].toInt(), a[1].toInt(), a[2].toInt()).toLong() },
            hf("unlock", 3) { _, a -> locks.unlock(a[0].toInt(), a[1].toInt(), a[2].toInt()).toLong() },
            hf("check_reserved", 2) { _, a -> locks.checkReserved(a[0].toInt(), a[1].toInt()).toLong() },
            hf("shm_map", 4) { _, a -> arena.map(a[0].toInt(), a[1].toInt(), a[2].toInt(), a[3].toInt()).toLong() },
            hf("shm_lock", 5) { _, a ->
                locks.shmLock(a[0].toInt(), a[1].toInt(), a[2].toInt(), a[3].toInt(), a[4].toInt()).toLong()
            },
            hf("shm_unmap", 3) { _, a ->
                val fid = a[1].toInt()
                locks.shmUnmap(a[0].toInt(), fid)
                if (a[2].toInt() != 0) arena.dropFile(fid)
                0L
            },
        )

        val threadSpawn = HostFunction("wasi", "thread-spawn", listOf(ValType.I32), listOf(ValType.I32), spawnHandle)

        // 콜백 13종은 더 이상 wasm import 가 아니다 — `helpers.c` 를 없애면서 [CallbackShim] 이
        // 코드 0줄 shim([CallbackShim] 이 합성)의 import 를 테이블 슬롯에 심어 함수 포인터를 공급한다.
        // (호출 스레드는 그 커넥션의 워커 VT 또는 sorter VT — 레지스트리/CallbackEnv 모두 스레드 무관.
        //  콜백의 JVM 예외는 wasm 프레임을 관통해 step 호출자에게 전파된다 — sqlite4j 와 같은 시맨틱.)
        val i32 = ValType.I32
        // 공유 WASI 1개 + RW-락 정책 (§9.1 — stateless 벌크 Memory(ByteArrayMemory)가 선행 조건):
        //  - writeLock: fd table 구조 변형 3종 — path_open(allocate)/fd_close(free)/fd_renumber(free+set)
        //  - readLock: 데이터플레인 fd_*/path_*/sock_*(table 은 get 만) + poll_oneoff(sleep 이 I/O 비차단)
        //  - 무락: clock/random/environ/args/sched_yield — 결과 쓰기도 stateless 벌크라 안전
        val lockedWasi = wasi.toHostFunctions().map { old ->
            val name = old.name()
            when {
                name == "path_open" || name == "fd_close" || name == "fd_renumber" ->
                    HostFunction(old.module(), old.name(), old.functionType()) { a, b ->
                        wasiLock.write { old.handle().apply(a, *b) }
                    }
                name == "poll_oneoff" || name.startsWith("fd_") ||
                    name.startsWith("path_") || name.startsWith("sock_") ->
                    HostFunction(old.module(), old.name(), old.functionType()) { a, b ->
                        wasiLock.read { old.handle().apply(a, *b) }
                    }
                else -> old
            }
        }.toTypedArray()

        // endive [Store] 로 모은다 — 키가 `(module, name)` 이라 **이름 기준** 배선이 된다.
        // 이게 [SpawnWorkerHandle.buildChild] 의 함정을 없앤다: 종전에는
        // `instance.imports().functions()`(= **추가 순서** 배열)를 그대로 복사했고, 그 배열의 인덱스는
        // 모듈 import 인덱스 공간과 달라서 "인덱스로 교체 금지" 주의가 필요했다.
        return Store()
            .addFunction(*lockedWasi)
            .addFunction(threadSpawn)
            .addFunction(*vfsImports)
            .addMemory(ImportMemory("env", "memory", mem))
    }

    /**
     * **순수 JVM pthread 부트스트랩** (BUILD.md §9, `JvmPthreadBootstrapSpikeTest`) —
     * exported `pthread_create` 를 직접 호출해 libc 가 startArg(스택/TLS/`struct pthread`)를 정석으로
     * 만들게 하고, child 테이블 slot 0 에 심어둔 디스패처가 [body] 를 **정식 wasm pthread 본체로** 실행한다.
     * C 워커/재링크 불필요. body 는 자기 child 인스턴스의 exports 를 받아 SQL 을 실행하며,
     * 대기/채널/직렬화는 평범한 j.u.c 코드로 쓰면 된다.
     *
     * 주의: **동시 spawn 금지** — 호출측은 순차 spawn + warmup 으로 open/WAL/grow 초기화 경합을 피할 것 (§9).
     *
     * @return pthread 핸들 — [joinPthread] 로 종료 대기 (body 리턴 시 libc thread-exit).
     */
    /**
     * main 인스턴스 export 동시 호출 방지 — 인스턴스는 `__stack_pointer` 가 하나라 동시 진입 시 스택이
     * 충돌한다. 셋업(openRuntime)은 단일 스레드라 무관하고, 부하 중 main 을 만지는 경로(spawn/interrupt)만
     * 이 락으로 직렬화한다 (§9.2 — pthread_join 은 모델에서 소멸).
     */
    private val mainLock = java.util.concurrent.locks.ReentrantLock()

    /**
     * **park-carrier 워커** — 잠든 wasm pthread 가 정체성(스택/TLS/tid)을 보유하고, 실제 export
     * 호출은 caller 스레드가 [exports] 로 **직접** 한다 (큐 마샬링 제거 — 제안: 사용자, §9.2).
     *
     * 핸드셰이크는 future 3개 (제안: 사용자 — latch/Thread/unpark 배관 대체):
     *  - started: route B 도달(TLS/SP 세팅 완료) — **이 완료 전 [exports] 호출 금지** (eager 호출 금지 불변식).
     *  - [shutdown]: 종료 신호 — Phase2 가 이걸 join 하며 잠든다 (CF 는 가짜 완료가 없어 spurious 면역).
     *  - [lifetime]: VT 전체 수명 (완료 = wasi_thread_start 완전 리턴 = libc detached exit 완료).
     *    **워커 VT 에서 죽은 예외의 전파 채널이기도 하다** ([closeChild] 의 get 으로 표면화).
     *
     * 호출은 child 당 직렬화 필수 (__stack_pointer 전역 공유) — [SqliteWorker] 의 per-child 락이 담당.
     */
    class ChildModule internal constructor(
        val exports: JvmVfsModule_ModuleExports,
        internal val shutdown: java.util.concurrent.CompletableFuture<Unit>,
        internal val lifetime: java.util.concurrent.CompletableFuture<Void>,
    )

    /**
     * 워커 1개 spawn — route A(이 스레드, pthread_create 안)에서 child 를 **즉시** 생성하고,
     * VT 는 wasi_thread_start → Phase2(detach + shutdown.join)로 잠든다. 실패는 동기 전파
     * (route A 는 무예외 — 음수 반환으로 pthread_create 가 EAGAIN; route B 실패는 started 로).
     */
    fun spawnPthread(): ChildModule {
        val req = SpawnWorkerHandle.Phase1()
        mainLock.withLock {
            val pt = malloc(4)
            var rc = 0
            // route A 는 이 pthread_create 호출 **안에서 이 스레드에 동기로** 일어난다 — ScopedValue
            // 바인딩이 정확히 route A 에게만 보인다.
            ScopedValue.where(SpawnWorkerHandle.childCallbackScope, req).run {
                rc = exports.pthreadCreate(pt, 0, /*start_func=테이블 slot*/ 0, SpawnWorkerHandle.ARG_SENTINEL)
            }
            free(pt)
            check(rc == 0) { "pthread_create rc=$rc (route A 실패 포함); workerErrors=$workerErrors" }
        }
        // route A 동기 완료 → exports 즉시 가용 (단 사용은 started 완료 후에만 — eager 호출 금지)
        val childExports = checkNotNull(req.exports) { "route A 미수행 (fn=0 spawn 인데 Phase1 미호출)" }
        req.started.get(30, java.util.concurrent.TimeUnit.SECONDS)   // route B 실패도 여기로 전파
        return ChildModule(childExports, req.shutdown, checkNotNull(req.lifetime))
    }

    /**
     * 워커 종료: [ChildModule.shutdown] 완성 → [ChildModule.lifetime] 대기 (= wasi_thread_start 완전
     * 리턴 = libc detached exit 의 스택/TLS 자가 해제까지 완료 — pthread_join 동등 보장, main 점유 없음).
     * 워커 VT 에서 죽은 예외가 있으면 여기서 표면화된다. 호출측은 in-flight export 호출이 없음을
     * 보장할 것 ([SqliteWorker] 가 락으로 담당).
     */
    fun closeChild(c: ChildModule) {
        c.shutdown.complete(Unit)
        c.lifetime.get(10, java.util.concurrent.TimeUnit.SECONDS)
    }

    /**
     * 실행 중 문장 중단 — `sqlite3_interrupt` 는 "다른 스레드에서 호출해도 안전"이 문서화된 API
     * (db 구조체에 플래그만 씀). 실행 중인 문장은 SQLITE_INTERRUPT(9)로 중단되고, 문장이 없으면 no-op.
     */
    fun interruptDb(dbPtr: Int): Unit = mainLock.withLock {
        exports.sqlite3Interrupt(dbPtr)
    }

    fun malloc(n: Int): Int = exports.malloc(n)
    fun free(ptr: Int) { if (ptr != 0) exports.free(ptr) }

    fun cString(s: String): Int {
        val b = s.toByteArray(Charsets.UTF_8)
        val p = malloc(b.size + 1)
        mem.write(p, b); mem.writeByte(p + b.size, 0)
        return p
    }

    // ---- 메인 인스턴스에서 직접 쓰는 간이 C API (셋업/검증용) ----
    fun openDb(path: String): Int {
        val pp = malloc(4)
        val rc = exports.sqlite3Open(cString(path), pp)
        val db = mem.readInt(pp)
        free(pp)
        if (rc != 0) throw SqliteNativeException(rc, "sqlite3_open($path) rc=$rc")
        return db
    }

    fun exec(db: Int, sql: String): Int = exports.sqlite3Exec(db, cString(sql), 0, 0, 0)
    fun closeDb(db: Int) { exports.sqlite3CloseV2(db) }

    private fun <T> scalar(db: Int, sql: String, read: (Int) -> T, empty: T): T {
        val pp = malloc(4)
        exports.sqlite3PrepareV2(db, cString(sql), -1, pp, 0)
        val st = mem.readInt(pp)
        val v = if (exports.sqlite3Step(st) == 100) read(st) else empty
        exports.sqlite3Finalize(st); free(pp)
        return v
    }

    fun scalarLong(db: Int, sql: String): Long = scalar(db, sql, { exports.sqlite3ColumnInt64(it, 0) }, 0L)
    fun scalarText(db: Int, sql: String): String =
        scalar(db, sql, { mem.readCString(exports.sqlite3ColumnText(it, 0)) }, "")

    override fun close() {
        wasiLock.write { wasi.close() }   // in-flight I/O 전부와 배타
    }

    companion object {
        private const val INITIAL_PAGES = 512
        private const val MAX_PAGES = 32768
        private const val ARENA_BYTES = 8 * 1024 * 1024

        /** 생성자 별칭 (기존 호출부 호환). */
        fun open(preopens: Map<String, Path> = emptyMap()) = JvmVfsRuntime(preopens)
    }
}

/**
 * 하이브리드 thread-spawn 디스패처 — main 의 `wasi.thread-spawn` import 와 child 테이블 slot 0 ref 가
 * 모두 여기를 가리킨다 (테이블은 LLD min=max 고정이라 grow 불가 → null-trap 예약석 slot 0 재활용).
 *
 * **본체 전달 = ScopedValue 2단** (과거 workerBodies 맵 + 증가 키 + 값 공간 분리 논증의 대체):
 *  1) [JvmVfsRuntime.spawnPthread] 가 [PENDING_BODY] 를 바인딩한 채 `pthread_create` 호출 —
 *     route A(libc 발 thread-spawn)는 그 export 호출 **안에서 같은 스레드에 동기로** 일어나므로
 *     바인딩이 정확히 route A 에게만 보인다. start_arg 는 [ARG_SENTINEL] 상수 (키 불필요).
 *  2) route A 가 body 를 runnable 에 평범한 클로저로 캡처 → 새 VT 에서 [WORKER_BODY] 로 **one-shot**
 *     (AtomicReference) 바인딩 → route B(`wasi_thread_start` 의 call_indirect(slot 0))가
 *     getAndSet(null) 로 소비. one-shot 인 이유: sorter 의 pthread_create 는 본체 실행 중
 *     = WORKER_BODY 스코프 **안**에서 이 디스패처로 들어오므로, "바인딩됨" 만으론 route B 와
 *     구분이 안 된다 — "이 VT 의 첫 진입만 본체"가 정확한 시맨틱이다.
 *
 * "JVM 발 위조 spawn vs guest 발 진짜 spawn(sorter 등)"은 **start_args 의 start_func 필드**로 구분 —
 * fn==0 을 위조하는 건 spawnPthread 뿐이고, 정상 guest 코드는 null 함수 포인터(slot 0 = LLD null-trap
 * 예약석)로 pthread_create 할 수 없다 (값 공간 분리, 휴리스틱 아님).
 */
class SpawnWorkerHandle(
    val delegatedSpawns: AtomicInteger,
    val spawnFuncIdx: Int,
    workerErrors: Thread.UncaughtExceptionHandler?,
) : WasmFunctionHandle {

    /** wasi_thread_start 에 넘길 tid — 고유 양수면 충분 (tls+40 에 저장됨). */
    private val threadCounter = AtomicInteger(1)

    /**
     * spawn 상태기계 — [JvmVfsRuntime.spawnPthread] 발 위조 spawn 만 이 스코프를 가진다.
     *  - [Phase1]: route A (caller 스레드, pthread_create 안) — child **eager 생성** 후 exports 회신.
     *  - [Phase2]: route B (워커 VT, call_indirect slot 0) — detach + park 루프 (정체성 캐리어).
     * sorter 등 guest 발 진짜 spawn 은 스코프 미바인딩 (Phase2 VT 는 park 중이라 spawn 못 하고,
     * caller 스레드의 실행 중 sqlite 가 부르는 경우는 바인딩이 없다) — 상태기계가 구분을 끝낸다.
     */
    /**
     * spawn 핸드셰이크 캐리어 (제안: 사용자 — future 기반):
     *  - [Phase1]: route A 가 [exports]/[lifetime] 을 채우는 요청-응답 객체 (route A 는 caller 와
     *    같은 스레드라 동기 가시성), route B 가 [started] 를 완성.
     *  - [Phase2]: route B 의 잠들기 신호쌍 — started 완성 후 [shutdown] 을 join (spurious 면역).
     * sorter 등 guest 발 진짜 spawn 은 스코프 미바인딩 (Phase2 VT 는 join 으로 잠들어 spawn 못 하고,
     * caller 스레드의 실행 중 sqlite 가 부르는 경우는 바인딩이 없다) — 상태기계가 구분을 끝낸다.
     */
    sealed interface SpawnPhase

    class Phase1 : SpawnPhase {
        @Volatile var exports: JvmVfsModule_ModuleExports? = null
        @Volatile var lifetime: java.util.concurrent.CompletableFuture<Void>? = null
        val started = java.util.concurrent.CompletableFuture<Unit>()
        val shutdown = java.util.concurrent.CompletableFuture<Unit>()
    }

    class Phase2(
        val started: java.util.concurrent.CompletableFuture<Unit>,
        val shutdown: java.util.concurrent.CompletableFuture<Unit>,
    ) : SpawnPhase

    companion object {
        internal val childCallbackScope: ScopedValue<SpawnPhase> = ScopedValue.newInstance()
        private val threadCallback = ScopedValue.newInstance<LongConsumer>()

        /** 위조 spawn 의 start_arg 상수 — start_args@12 레이아웃 자가 검증용 (키 역할 아님). */
        internal const val ARG_SENTINEL = 0x5EA1
    }

    private val factory = Thread.ofVirtual().name("sqlite-worker-", 1)
        .uncaughtExceptionHandler(workerErrors).inheritInheritableThreadLocals(false)
        .factory()

//    private val proxiedFactory = ThreadFactory {
//        factory.newThread(it)
//    }


    private val executor = Executors.newThreadPerTaskExecutor(factory)

    /**
     * child 생성 직후 호출되는 훅 — [JvmVfsRuntime] 이 확장 팬아웃을 걸어 둔다.
     * **예외를 던지지 않는 구현만** 넣을 수 있다: route A 는 `pthread_create` 안(무예외 구간, 불변식 3).
     */
    @Volatile
    internal var onChildCreated: ((Instance) -> Unit)? = null

    /**
     * child 인스턴스에 줄 호스트 import 공급자 — [JvmVfsRuntime] 이 자기 [Store] 를 연결한다.
     * 이름 기준 배선이라 배열 순서에 의존하지 않는다.
     */
    @Volatile
    internal var childImports: (() -> ImportValues)? = null

    /**
     * 폴백 경로를 탄 횟수 — 정상 부팅에서는 **0** 이어야 한다.
     * 0 이 아니면 Store 배선이 실제로는 안 쓰이고 있다는 뜻이므로 테스트가 이를 감시한다.
     */
    internal val childImportsFallbacks = AtomicInteger()

    /** child 인스턴스 생성 + 트램펄린 패치 — route A(eager)와 진짜 spawn(lazy) 공용. */
    private fun buildChild(instance: Instance): Instance {
        // 호스트 import 는 런타임의 [Store] 에서 받는다 — `(module, name)` 키라 **이름 기준** 배선이고,
        // 통합 핸들이라 ("wasi","thread-spawn") 도 그대로 이 디스패처를 가리킨다.
        // (종전에는 `instance.imports().functions()` = **추가 순서** 배열을 복사했고, 그 인덱스가
        //  모듈 import 인덱스 공간과 달라 "인덱스로 교체 금지" 주의가 필요했다 — Store 가 그걸 없앤다.)
        val wimports = childImports?.invoke() ?: run {
            // 런타임 부팅 완료 전 spawn 대비 (현재 경로에선 발생하지 않는다 — 테스트가 감시).
            childImportsFallbacks.incrementAndGet()
            ImportValues.builder()
                .addFunction(*instance.imports().functions())
                .addMemory(ImportMemory("env", "memory", instance.memory()))
                .build()
        }
        val w = Instance.builder(instance.module())
            .withMachineFactory(JvmVfsModule::create)
            .withImportValues(wimports)
            .withStart(false).withInitialize(true)
            .build()
        // 부트스트랩 트램펄린: child 테이블 slot 0(LLD null-trap 예약석) → 이 디스패처.
        // spawnPthread 가 위조한 fn=0 의 call_indirect 만 여기를 지난다 (진짜 pthread_create
        // 는 fn≠0 이라 무관). setRef 의 ref 는 "모듈 함수 인덱스 공간"(import 섹션 순서 —
        // spawnFuncIdx 가 그 안에서 thread-spawn import 의 번호)이고, imports().functions()
        // 의 추가 순서 배열과는 다른 공간이다. 테이블은 인스턴스별 사본이라 main 은 불변.
        w.table(0).setRef(0, spawnFuncIdx, w)
        onChildCreated?.invoke(w)
        return w
    }

    override fun apply(instance: Instance, vararg args: Long): LongArray {
        val v = args[0].toInt()
        ThreadLocalRandom.current()   // 이 스레드의 TLR 시드 초기화 (wasi random_get 이 TLR 공유 사용)

        if (!childCallbackScope.isBound) {
            // guest 발 진짜 pthread_create (예: sorter) — lazy 생성 (sqlite 의 create 는 빨리 리턴)
            this.delegatedSpawns.incrementAndGet()
            val tid = threadCounter.getAndIncrement()
            executor.execute {
                ThreadLocalRandom.current()
                JvmVfsModule_ModuleExports(buildChild(instance)).wasiThreadStart(tid, v)
            }
            return longArrayOf(tid.toLong())
        }

        when (val phase = childCallbackScope.get()) {
            is Phase1 -> {
                // route A — main 의 pthread_create **안** (libc 가 __tl_lock 보유 구간):
                // **여기서 Java 예외가 wasm 을 관통하면 락이 고아가 된다** → 무예외, 실패 = 음수 반환
                // (wasi thread-spawn 규약: 음수 → pthread_create 가 EAGAIN 으로 깨끗하게 실패).
                return try {
                    val sMem = instance.memory()
                    // 위조 spawn 의 start_args 자가 검증 (fn==0 + SENTINEL — 레이아웃 회귀 감시, §9.1)
                    check(sMem.readInt(v + 8) == 0 && sMem.readInt(v + 12) == ARG_SENTINEL) {
                        "start_args 레이아웃 불일치 — wasi-libc 변경?"
                    }
                    val tid = threadCounter.getAndIncrement()
                    // child **eager 생성** (이 스레드 — 인스턴스 생성은 스레드 무관: 자기 전용
                    // globals/table 초기화뿐, 공유메모리의 passive segment 적용은 1회 가드됨)
                    val w = buildChild(instance)
                    val childExports = JvmVfsModule_ModuleExports(w)
                    val carrier = ScopedValue.where(childCallbackScope, Phase2(phase.started, phase.shutdown))
                    // VT 수명 전체를 future 로 — 완료 = guest exit 까지 끝, 예외 = 워커 VT 사망의 전파 채널
                    val lifetime = java.util.concurrent.CompletableFuture.runAsync({
                        carrier.run {
                            ThreadLocalRandom.current()
                            // 스택/TLS/tid 는 wasi_thread_start 가 startArg 로부터 세팅 (_initialize 안 함)
                            childExports.wasiThreadStart(tid, v)
                        }
                    }, executor)
                    // route B 도달 전에 죽으면 started 대기자(spawnPthread)에게도 실패를 전달
                    lifetime.whenComplete { _, e ->
                        if (e != null) phase.started.completeExceptionally(e)
                    }
                    phase.lifetime = lifetime
                    // eager 생성 OK / eager 호출 금지 — 받는 쪽은 started 완료 후에만 exports 사용
                    phase.exports = childExports
                    longArrayOf(tid.toLong())
                } catch (t: Throwable) {
                    Thread.currentThread().uncaughtExceptionHandler?.uncaughtException(Thread.currentThread(), t)
                    longArrayOf(-1)
                }
            }
            is Phase2 -> {
                // route B — 워커 VT, wasi_thread_start 의 call_indirect(slot 0). TLS/SP 세팅 완료 상태.
                // 여기서 리턴하면 libc thread-exit (detached 자원 자가 해제) — 그 전까지 잠든 캐리어.
                val x = JvmVfsModule_ModuleExports(instance)
                check(x.pthreadDetach(x.pthreadSelf()) == 0) { "pthread_detach 실패" }
                phase.started.complete(Unit)
                // CF join = spurious 면역 잠들기 (가짜 완료 없음 — park 루프/Thread/unpark 배관 불필요)
                phase.shutdown.join()
                return longArrayOf(0)
            }
        }
    }
}

package org.example.sqlite.core

import org.example.sqlite.lowlevel.*

import run.endive.runtime.WasmExternRef
import run.endive.runtime.ByteArrayMemory
import run.endive.runtime.HostFunction
import run.endive.runtime.ImportMemory
import run.endive.runtime.ImportValues
import run.endive.runtime.Store
import run.endive.runtime.Instance
import run.endive.runtime.Memory
import run.endive.runtime.WasmFunctionHandle
import run.endive.wasm.types.ExternalType
import run.endive.wasm.types.MemoryLimits
import run.endive.wasm.types.ValType
import run.endive.wasm.types.FunctionType
import run.endive.runtime.CallResult
import run.endive.wasi.WasiOptions
import run.endive.wasi.WasiPreview1
import com.example.wasm.JvmVfsModule
import com.example.wasm.JvmVfsModule_ModuleExports
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.withLock
import kotlin.concurrent.write

/**
 * `wasm32-wasi-threads` SQLite + 커스텀 JVM VFS 런타임 (다중 커넥션 WAL).
 *
 * Chicory **AOT** 모듈([JvmVfsModule]) + 컴파일타임 타입드 export 인터페이스
 * ([JvmVfsModule_ModuleExports]) 기반. 공유 linear memory 1개([ByteArrayMemory])를 모든
 * 인스턴스가 공유하며:
 *  - 파일 I/O 는 WASI 위임(RW-락 정책), 락/shm 은 [JvmVfsLocks] + [WalIndexShm] (공유 페이지, §41)로
 *    처리하는 커스텀 VFS(`os_jvm`)
 *  - 워커는 wasm 내부 `pthread_create` → `wasi.thread-spawn` import → `wasi_thread_start` 정석 부트스트랩
 *
 * 생성 = 배선: 프로퍼티 초기화 순서가 곧 부팅 순서다 (공유메모리 → WASI → 디스패처 → main 인스턴스
 * → `_initialize` → `install_jvm_vfs` → shm arena). 순수 JVM (네이티브/JNI 없음).
 *
 * @param preopens guest 경로 → host 디렉터리 (예: "/db" to dbDir)
 * @param fixedHeapBytes 0 보다 크면 SQLite C 힙을 이 크기의 memsys5 고정 풀로 (§17). 0 = dlmalloc (기존).
 * @param executor 정렬 보조 스레드(guest `pthread_create`, §22)와 NATIVE `-shm` 매핑(§45)을 돌릴 실행기 — [SqliteOptions.executor].
 *   null = 런타임이 가상 스레드 실행기를 만들고 close 때 닫는다. 넘긴 실행기는 닫지 않는다 (호출측 소유).
 *   작업은 SQLite 가 pthread_join 으로 기다리는 동안 끝까지 돌아야 하므로, 호출 스레드에서 바로 돌리거나(caller-runs)
 *   슬롯이 모자라 대기열에서 막히는 실행기는 교착된다. 거절(RejectedExecutionException)하면 그 spawn 만 실패하고
 *   SQLite 는 보조 스레드 없이 계속한다.
 * @param yieldEveryOps 0 보다 크면 워커 커넥션마다 SQLite progress handler 를 VM 명령 이 개수마다 걸어, 호출 스레드가
 *   **가상 스레드일 때만** 캐리어를 내어 준다 (§23, JDK 25+ 는 `parkNanos(1)` — §55). 오래 도는 쿼리가 캐리어를 독점해 다른 가상 스레드(예: 락을 기다리던
 *   writer)가 굶는 것을 막는다. 플랫폼 스레드에선 콜백만 불리고 양보하지 않는다. 0 = 끔.
 */
internal class JvmVfsRuntime(
    private val preopens: Map<String, Path>,
    val fixedHeapBytes: Int,
    executor: ExecutorService?,
    val yieldEveryOps: Int,
    /**
     * 파일 단위 조정 상태 (락·wal-index 원본·페이지 캐시·락 규약, §51) — 같은 파일을 여는 런타임은 모두 같은 것을 받는다.
     */
    private val shared: SharedVfs,
    /**
     * false = 공유 메모리 모드 (커넥션들이 이 런타임의 memory 0 하나를 child 인스턴스로 같이 쓴다).
     * true = 커넥션별 메모리 모드(§21): 이 런타임이 커넥션 하나 ([directMain]).
     */
    private val perConnection: Boolean,
    val linearMemory: LinearMemory = LinearMemory.DIRECT_BUFFER,
    /** 커넥션마다 등록할 정적 링크 확장 비트 ([SqliteExtension.bit] 의 OR, §47). */
    val extensions: Int = SqliteExtension.DEFAULT_MASK,
) : AutoCloseable {

    @JvmOverloads
    constructor(
        preopens: Map<String, Path> = emptyMap(),
        fixedHeapBytes: Int = 0,
        executor: ExecutorService? = null,
        yieldEveryOps: Int = 0,
        linearMemory: LinearMemory = LinearMemory.DIRECT_BUFFER,
    ) : this(preopens, fixedHeapBytes, executor, yieldEveryOps, SharedVfs(), false, linearMemory)

    /** §32 네이티브 호환 락 — 파일 단위 ([SharedVfs.nativeLocking]). */
    val nativeLocking: Boolean get() = shared.nativeLocking

    /**
     * §24 파일 소유자 — 기본 모드는 이 런타임, 커넥션별 메모리 모드는 같은 파일을 나눠 여는 런타임 묶음([SharedVfs]).
     */
    internal val fileOwner: Any get() = shared

    /**
     * 커넥션별 메모리 모드(§21, §36)의 런타임 = 커넥션 하나 → 커넥션을 child 없이 **main 인스턴스에서 직접** 돌린다
     * (child 인스턴스 하나만큼 열기 비용·메모리 절약). main 을 만지는 호출은 [mainLock] 하나로 직렬화되고, 실행 중 문장 취소는
     * export 를 부르지 않고 interrupt 플래그를 직접 쓴다 ([interruptDb]). SQLite 보조 스레드(정렬)는 그대로 child 로 뜬다.
     */
    internal val directMain: Boolean get() = perConnection
    /**
     * guest 경로 → 호스트 실제 경로 (가장 긴 preopen 접두사 기준). preopen 밖이면 null (WASI 가 어차피 못 연다).
     * §24 소유권 키 — guest 경로는 런타임마다 매핑이 달라 같은 파일을 가리키는지 알 수 없다.
     */
    internal fun hostPathOf(guest: String): Path? {
        var best: Map.Entry<String, Path>? = null
        for (e in preopens) {
            val g = e.key.trimEnd('/')
            if ((guest == g || guest.startsWith("$g/")) && (best == null || g.length > best.key.trimEnd('/').length)) best = e
        }
        val b = best ?: return null
        val rest = guest.removePrefix(b.key.trimEnd('/')).trimStart('/')
        return (if (rest.isEmpty()) b.value else b.value.resolve(rest)).toAbsolutePath().normalize()
    }

    /** progress handler 로 실제 양보한 횟수 (진단·측정). */
    val vtYields = java.util.concurrent.atomic.LongAdder()

    /** 커넥션별 메모리 모드면 이 런타임의 conn 키 상위 32비트 (파일 핸들 포인터가 메모리마다 겹치므로). */
    private val connTag: Long = shared.nextRuntimeId().toLong() shl 32
    private fun conn(raw: Long): Long = connTag or (raw and 0xffffffffL)

    /**
     * linear memory (§25, §29, §31) — [LinearMemory] 참고. [PagedMemory] + 페이지 백엔드. 둘 다 절대 인덱스 벌크 + 락 없는 VarHandle 원자 연산.
     */
    val mem: Memory = MemoryLimits(if (perConnection) ISOLATED_INITIAL_PAGES else INITIAL_PAGES, MAX_PAGES, true).let {
        when (linearMemory) {
            LinearMemory.DIRECT_BUFFER -> PagedMemory(it, BufferPage.direct())
            LinearMemory.HEAP -> PagedMemory(it, HeapPages.heap())   // §39: 21 = byte[], 22+ = long[] 세그먼트
        }
    }

    /** 호스트 파일 (os_jvm.c `vfs.f_*`) — 핸들 번호 → 채널 + 페이지 캐시 id (0 = 캐시 안 함). §32, §37. */
    private class HostFile(val h: HostFiles.Handle, val pc: Int)
    private val hostHandles = ConcurrentHashMap<Int, HostFile>()
    private val nextHostHandle = AtomicInteger(1)

    /**
     * `vfs.f_*` — 메인 DB/WAL I/O 를 [HostFiles] 채널로 (§32; §37 부터 모든 모드). 예외는 wasm 으로 던지지 않고 SQLite rc 로 바꾼다.
     * JVM 페이지 캐시(§16)도 여기서: 읽기는 캐시 먼저, 쓰기·절단 **후** 겹치는 구간 무효화 (키 = guest 경로, C 의 `pc_drop` 과 같음).
     * 다른 프로세스의 쓰기는 wal-index 로 판정한다 ([observeWalIndex]).
     */
    private fun hostFileImports(): Array<HostFunction> {
        val I32 = ValType.I32; val I64 = ValType.I64
        fun hf(a: Long): HostFile? = hostHandles[a.toInt()]
        fun h(a: Long): HostFiles.Handle? = hf(a)?.h
        return arrayOf(
            HostFunction("vfs", "f_open", FunctionType.of(listOf(I32, I32), listOf(I32))) { _, a ->
                val r = try {
                    val guest = mem.cstr(a[0].toInt()).orEmpty()
                    val path = hostPathOf(guest)
                    if (path == null) -SQLITE_CANTOPEN
                    // CREATE 없이 연 없는 파일은 만들지 않는다 (os_unix 와 같음 — 예: sqlite3_open_v2(READWRITE))
                    else if (a[1].toInt() and SQLITE_OPEN_CREATE == 0 && !java.nio.file.Files.exists(path)) -SQLITE_CANTOPEN
                    else {
                        val id = nextHostHandle.getAndIncrement()
                        hostHandles[id] = HostFile(HostFiles.open(path), pageCache.open(guest))
                        id
                    }
                } catch (e: Exception) { -SQLITE_CANTOPEN }
                longArrayOf(r.toLong())
            },
            HostFunction("vfs", "f_read", FunctionType.of(listOf(I32, I32, I32, I64), listOf(I32))) { _, a ->
                val f = hf(a[0]); val buf = a[1].toInt(); val n = a[2].toInt(); val off = a[3]
                val rc = if (f == null) SQLITE_IOERR_READ else try {
                    val tok = if (f.pc != 0) pageCache.read(f.pc, mem, buf, n, off) else 0L
                    if (tok < 0) 0   // JVM 힙 캐시 적중
                    else {
                        val arr = ByteArray(n)
                        val got = HostFiles.read(f.h, java.nio.ByteBuffer.wrap(arr), off)
                        mem.write(buf, arr, 0, n)   // 짧은 읽기면 나머지는 0 (os_unix 와 같음)
                        if (got < n) SQLITE_IOERR_SHORT_READ
                        else { if (f.pc != 0) pageCache.fillOwned(f.pc, arr, off, tok); 0 }   // SHORT_READ 는 캐시 안 함
                    }
                } catch (e: Exception) { SQLITE_IOERR_READ }
                longArrayOf(rc.toLong())
            },
            HostFunction("vfs", "f_write", FunctionType.of(listOf(I32, I32, I32, I64), listOf(I32))) { _, a ->
                val f = hf(a[0])
                val rc = if (f == null) SQLITE_IOERR_WRITE else try {
                    HostFiles.write(f.h, java.nio.ByteBuffer.wrap(mem.readBytes(a[1].toInt(), a[2].toInt())), a[3]); 0
                } catch (e: Exception) { SQLITE_IOERR_WRITE }
                finally { if (f != null && f.pc != 0) pageCache.write(f.pc, a[3], a[2].toInt()) }   // 실패해도 무효화 (부분 쓰기)
                longArrayOf(rc.toLong())
            },
            HostFunction("vfs", "f_sync", FunctionType.of(listOf(I32, I32), listOf(I32))) { _, a ->
                val hd = h(a[0])
                val rc = if (hd == null) SQLITE_IOERR_FSYNC else try {
                    HostFiles.sync(hd, a[1].toInt() and SQLITE_SYNC_DATAONLY == 0); 0
                } catch (e: Exception) { SQLITE_IOERR_FSYNC }
                longArrayOf(rc.toLong())
            },
            HostFunction("vfs", "f_size", FunctionType.of(listOf(I32), listOf(I64))) { _, a ->
                val hd = h(a[0])
                longArrayOf(if (hd == null) -SQLITE_IOERR_FSTAT.toLong() else try { HostFiles.size(hd) } catch (e: Exception) { -SQLITE_IOERR_FSTAT.toLong() })
            },
            HostFunction("vfs", "f_truncate", FunctionType.of(listOf(I32, I64), listOf(I32))) { _, a ->
                val f = hf(a[0])
                val rc = if (f == null) SQLITE_IOERR_TRUNCATE else try { HostFiles.truncate(f.h, a[1]); 0 } catch (e: Exception) { SQLITE_IOERR_TRUNCATE }
                finally { if (f != null && f.pc != 0) pageCache.truncate(f.pc, a[1]) }
                longArrayOf(rc.toLong())
            },
            HostFunction("vfs", "f_close", FunctionType.of(listOf(I32), emptyList<ValType>())) { _, a ->
                hostHandles.remove(a[0].toInt())?.let { runCatching { HostFiles.close(it.h) } }
                null
            },
        )
    }

    /** `vfs.check_reserved` — 이 JVM 의 다른 커넥션 또는 (nativeLocking) 다른 프로세스가 RESERVED 이상이면 1. */
    internal fun checkReserved(rawConn: Long, name: String): Int = locks.checkReserved(conn(rawConn), name)

    /**
     * §37 nativeLocking 의 페이지 캐시 일관성 — shm 락을 잡은 직후 ([JvmPageCache.observeWalIndex]).
     * read 슬롯(3..7) shared = 읽기 트랜잭션 시작 → 매핑된 헤더 관찰. 여러 슬롯 exclusive = 복구(walIndexRecover) → 전부 비움.
     */
    private fun observeWalIndex(m: WalIndexShm, db: String, ofst: Int, n: Int, flags: Int) {
        if (!pageCache.enabled) return
        if (flags and JvmVfsLocks.SHM_EXCLUSIVE != 0) { if (n > 1) pageCache.observeUnknown(db); return }
        if (ofst < WAL_READ_LOCK0) return
        val h = m.walIndexHeader(db)
        if (h == null) pageCache.observeUnknown(db)
        else pageCache.observeWalIndex(db, h.salt, h.nBackfill, h.mxFrame, h.szPage)
    }

    /** VFS 파일명 intern 표 (os_jvm.c `vfs.name_id`) — 락/shm 호출은 이름 대신 id 로 들어온다. */
    private val fileNames = FileNameTable()

    /**
     * main 인스턴스 export 의 유일한 입구 — 인스턴스는 `__stack_pointer` 가 하나라 동시 진입 시 스택이 충돌한다.
     * main 을 만지는 모든 공개 경로(malloc/free/셋업 C API/spawn/interrupt/진단)가 이 락을 지난다.
     */
    internal val mainLock = ReentrantLock()

    /**
     * 워커 spawn 직렬화 (§9: 동시 open/WAL 초기화/memory.grow 경합 금지) — 런타임의 **유일한** spawn 경로
     * [newWorker] 안에만 있다 (호출측 DataSource/WAL 풀/JDBC 는 락을 따로 두지 않는다).
     */
    private val spawnLock = ReentrantLock()

    internal val locks = shared.locks.also { l ->
        // §32 바깥 단: 커넥션별 모드면 런타임들이 같은 locks 를 나누므로 처음 한 번만 (preopens 가 같다)
        if (nativeLocking) synchronized(l) { if (l.outer == null) l.outer = ProcessLocks(::hostPathOf) }
    }
    /**
     * wal-index — 모든 모드의 단일 백엔드 (§41): region 쌍 슬롯을 공유 페이지로 교체. JVM 락 = [HeapShmPages] (커넥션별 모드면
     * 묶음 공용, 아니면 이 런타임 것), 네이티브 락 = `<db>-shm` 매핑 ([FileShmSource]).
     */
    /** 자체 실행기 (호출측이 넘기지 않았을 때만) — 런타임이 소유하고 close 에서 닫는다. */
    private val ownedExecutor: ExecutorService? = if (executor != null) null else Executors.newThreadPerTaskExecutor(
        Thread.ofVirtual().name("sqlite-guest-", 1)
            .uncaughtExceptionHandler { _, e -> workerErrors.add(e) }.inheritInheritableThreadLocals(false)
            .factory()
    )

    /** 정렬 보조 스레드·NATIVE `-shm` 매핑이 쓰는 실행기 ([SqliteOptions.executor]). */
    internal val executor: ExecutorService = executor ?: ownedExecutor!!

    private val walIndex = WalIndexShm(
        mem as PagedMemory,
        (shmBytesForTest ?: SHM_BYTES) / Page.SIZE,
        if (nativeLocking) FileShmSource(::hostPathOf, this.executor) else shared.shmPages,
    )
    internal fun walIndexPagesForTest(): List<Page> = walIndex.sharedPages()
    internal val shmPagesForTest: HeapShmPages get() = shared.shmPages
    val workerErrors = ConcurrentLinkedQueue<Throwable>()

    /** 하이브리드 디스패처가 진짜 spawn 으로 위임한 횟수 (child 내부 pthread_create — 예: sorter 보조 스레드). */
    val delegatedSpawns = AtomicInteger()
    private val wasiLock = ReentrantReadWriteLock()

    /**
     * WASI 파일 함수가 던진 Java 예외 수 / 마지막 예외 (진단용). 예외를 wasm 으로 흘리면 그 호출이
     * SQLite 뮤텍스(VFS 전역 뮤텍스 등)를 쥔 채로 스택이 풀려 **다른 커넥션 전부가 교착**한다
     * (인메모리 FS 의 속성 미지원 NPE 로 실제 재현). → errno EIO 로 바꿔 SQLite 가 SQLITE_IOERR 로 처리하게 한다.
     */
    val wasiHostErrors = AtomicInteger()
    @Volatile var lastWasiHostError: Throwable? = null
        private set

    private inline fun wasiGuard(name: String, f: () -> LongArray?): LongArray? = try {
        f()
    } catch (e: RuntimeException) {
        wasiHostErrors.incrementAndGet()
        lastWasiHostError = RuntimeException("WASI $name 실패", e)
        longArrayOf(WASI_EIO)
    }

    /** wasm→JVM 콜백 레지스트리 (UDF/콜레이션/훅 — user_data 키 디스패치, §10 ① helpers.c 짝). */
    val callbacks = JvmCallbacks()

    /** JVM 힙 페이지 캐시 (os_jvm.c `vfs.pc_*` 짝, §16) — 이 런타임의 모든 커넥션이 공유. */
    val pageCache = shared.pageCache

    /**
     * child 인스턴스의 [CallbackEnv] — 브리지가 child 마다 첫 UDF 호출 때 `host.env` 로 1회 받아 자기 전역에 둔다 (§19).
     * 그래서 런타임 맵이 없다. (전에는 `synchronizedMap(WeakHashMap<Instance, CallbackEnv>)` 였는데, 값(env → exports
     * → instance)이 키를 강하게 쥐어 weak 키가 풀리지 않았다 — child 가 닫혀도 엔트리가 남는 누수.)
     */
    private fun newEnv(i: Instance): CallbackEnv = CallbackEnv(JvmVfsModule_ModuleExports(i), i.memory())

    private val wasi: WasiPreview1 = WasiPreview1.builder()
        .withOptions(
            WasiOptions.builder()
                .inheritSystemStreams()
                .withRandom(ThreadLocalRandom.current())
                .apply { preopens.forEach { (guest, host) -> withDirectory(guest, host) } }
                .build()
        )
        .build()

    /** wasm 모듈과 그 AOT 머신은 짝으로 고른다 (스레드 없는 전문화 빌드 = St). child(spawn)는 스레드 빌드에만 있다. */
    private val module = JvmVfsModule.load()
    private val machineFactory: (Instance) -> run.endive.runtime.Machine = JvmVfsModule::create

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

    private val spawnHandle = SpawnWorkerHandle(delegatedSpawns, spawnFuncIdx, { importValues }, this.executor) { t, e ->
        workerErrors.add(e)
    }

    /**
     * 이 런타임의 import 레지스트리 — WASI(RW-락)·thread-spawn·VFS·페이지 캐시·GC 브리지 호스트 함수와
     * 공유 메모리. main 과 모든 child 가 **같은 한 벌**로 인스턴스화된다 (child 마다 parent 의
     * `imports()` 를 다시 모으지 않는다). 커넥션별 메모리 같은 변형은 이 Store 를 복사해 바꾼다.
     */
    internal val store: Store = Store().addImportValues(buildImports())
    private val importValues: ImportValues = store.toImportValues()

    /** 생성 도중 실패하면 이미 만든 WASI(열린 디렉터리)와 자체 실행기를 닫고 다시 던진다 (§48). */
    private inline fun <T> failClosing(body: () -> T): T =
        try { body() } catch (t: Throwable) {
            runCatching { wasi.close() }
            runCatching { ownedExecutor?.shutdown() }
            throw t
        }

    val main: Instance = failClosing {
        Instance.builder(module)
            .withMachineFactory(machineFactory)
            .withImportValues(importValues)
            .withStart(false).withInitialize(true).build()
    }

    val exports = JvmVfsModule_ModuleExports(main)

    init {
        failClosing {
            exports._initialize()
            if (fixedHeapBytes > 0) {
                // sqlite3_initialize(= install_jvm_vfs 안의 vfs_register) 전에만 설정 가능
                val rc = exports.jvmConfigFixedHeap(fixedHeapBytes, FIXED_HEAP_MIN_ALLOC)
                check(rc == 0) { "memsys5 고정 힙 설정 실패 rc=$rc (${fixedHeapBytes}B)" }
            }
            // §54: 커넥션별 페이지 캐시. 고정 힙이면 캐시 간 tryLock 회수 + 할당기 래퍼까지.
            check(exports.jvmConfigPcache(1) == 0) { "페이지 캐시 설정 실패" }
            // §37: 메인 DB/WAL I/O 는 모든 모드에서 호스트 채널 (C 이름은 §32 그대로 — 이 export 는 I/O 경로만 바꾼다, 락과 무관).
            // Windows 에서 WASI 파일 경로는 점 조회 16배 (§35).
            exports.jvmSetNativeLocking(1)
            check(exports.installJvmVfs() == 0) { "install_jvm_vfs 실패" }
            if (fixedHeapBytes > 0) {
                // 풀의 3/4 에서 soft limit: 넘으면 pcache1 이 새 페이지 대신 자기 캐시의 LRU 재활용 (§52: release_memory 없음).
                // (풀 자체가 hard 상한 — memsys5 가 NULL 을 주면 SQLITE_NOMEM.)
                exports.sqlite3SoftHeapLimit64(fixedHeapBytes.toLong() * 3 / 4)
            }
        }
    }

    /** §54 진단: 0 = 다른 캐시에서 회수한 페이지 수, 1 = 회수 호출 수, 2 = 회수 뒤 재할당 성공 수, 3 = 캐시 간 회수 켜짐. */
    fun pcacheStat(which: Int): Int = mainLock.withLock { exports.jvmPcacheStat(which) }

    /** `sqlite3.u1.isInterrupted` 오프셋 — 전문화 모듈에서 export 호출 없이 취소 플래그를 세운다 ([interruptDb]). */
    private val interruptOffset: Int = exports.jvmDbInterruptOffset()

    /** SQLite C 힙 사용량 / 최고 수위 (바이트). [fixedHeapBytes] 가 0 이면 MEMSTATUS=0 빌드라 둘 다 0. */
    fun cHeapUsed(): Long = mainLock.withLock { exports.sqlite3MemoryUsed() }
    fun cHeapHighwater(): Long = mainLock.withLock { exports.sqlite3MemoryHighwater(0) }

    /** helpers.c 콜백의 테이블 슬롯 (wasm 함수 포인터 = 테이블 인덱스) — create_function 등에 전달. */
    class CallbackPtrs(
        val xFunc: Int, val xStep: Int, val xFinal: Int, val xValue: Int, val xInverse: Int,
        val xDestroy: Int, val xCompare: Int, val xDestroyCollation: Int,
        val xBusy: Int, val xProgress: Int, val xCommit: Int, val xRollback: Int, val xUpdate: Int,
    )

    val cbPtrs: CallbackPtrs = run {
        CallbackPtrs(
            exports.xFuncPtr(), exports.xStepPtr(), exports.xFinalPtr(), exports.xValuePtr(),
            exports.xInversePtr(), exports.xDestroyPtr(), exports.xComparePtr(),
            exports.xDestroyCollationPtr(), exports.xBusyPtr(), exports.xProgressPtr(),
            exports.xCommitPtr(), exports.xRollbackPtr(), exports.xUpdatePtr(),
        )
    }

    /** WASI(RW-락) + thread-spawn 디스패처 + VFS(락/shm) + 공유메모리 import 배선. */
    private fun buildImports(): ImportValues {
        // 모든 인스턴스의 i.memory() 는 같은 공유 [mem] — [strs] 로 직접 읽는다 (§18)
        @Suppress("UNUSED_PARAMETER")
        fun cstr(i: Instance?, p: Long) = mem.cstr(p.toInt()).orEmpty()
        fun hf(name: String, np: Int, body: (Instance, LongArray) -> Long) =
            HostFunction("vfs", name, FunctionType.of(List(np) { ValType.I32 }, listOf(ValType.I32))) { i, a ->
                longArrayOf(body(i, a))
            }

        // 락/shm 의 파일 키: 메인 DB/WAL 은 열 때 1회 intern 한 id 로 받는다 (호출마다 C 문자열 디코드 없음, §18).
        // id 0 = intern 안 한 파일 → 이전처럼 z 를 읽는다.
        fun key(id: Long, z: Long): String = if (id != 0L) fileNames.name(id.toInt()) else cstr(null, z)
        val vfsImports = arrayOf(
            hf("name_id", 1) { i, a -> fileNames.intern(cstr(i, a[0])).toLong() },
            // §24 메인 DB 소유권 — 같은 파일을 두 런타임(묶음)이 열지 못하게 (ATTACH 포함)
            hf("open_main", 1) { i, a -> hostPathOf(cstr(i, a[0]))?.let { HostFileOwners.open(it, fileOwner, nativeLocking) }?.toLong() ?: 0L },
            hf("lock", 4) { _, a -> locks.lock(conn(a[0]), key(a[1], a[2]), a[3].toInt()).toLong() },
            hf("unlock", 4) { _, a -> locks.unlock(conn(a[0]), key(a[1], a[2]), a[3].toInt()).toLong() },
            hf("check_reserved", 3) { _, a -> checkReserved(a[0], key(a[1], a[2])).toLong() },
            hf("shm_map", 6) { i, a ->
                val n = key(a[1], a[2])
                walIndex.map(conn(a[0]), n, a[3].toInt(), a[4].toInt(), a[5].toInt()) { bytes ->
                    i.exports().function("malloc").apply(bytes.toLong())[0].toInt()   // 호출한 인스턴스 (스레드마다 스택이 따로)
                }.toLong()
            },
            hf("shm_lock", 6) { _, a ->
                val n = key(a[1], a[2]); val flags = a[5].toInt()
                val rc = locks.shmLock(conn(a[0]), n, a[3].toInt(), a[4].toInt(), flags)
                // §37 네이티브 락이면 다른 프로세스가 WAL 을 바꿀 수 있다 → 헤더로 페이지 캐시 일관성 (JVM 락이면 모든 쓰기가 이 JVM 의 캐시를 지난다)
                if (nativeLocking && rc == JvmVfsLocks.OK && flags and JvmVfsLocks.SHM_LOCK != 0) observeWalIndex(walIndex, n, a[3].toInt(), a[4].toInt(), flags)
                rc.toLong()
            },
            hf("shm_unmap", 4) { _, a ->
                val n = key(a[1], a[2])
                locks.shmUnmap(conn(a[0]), n)
                walIndex.unmap(conn(a[0]), n, a[3].toInt() != 0)
                0L
            },
        )
        val hostFileImports = hostFileImports()
        // §41 사본이 없으니 할 일이 없다 (C 의 jvm_set_shm_sync 를 켜지 않으면 부르지도 않는다 — import 만 남긴다)
        val shmBarrier = HostFunction("vfs", "shm_barrier", FunctionType.of(List(3) { ValType.I32 }, emptyList<ValType>())) { _, _ -> null }

        val pc = pageCache
        val I32 = ValType.I32; val I64 = ValType.I64
        val pageCacheImports = arrayOf(
            HostFunction("vfs", "pc_open", FunctionType.of(listOf(I32, I32), listOf(I32))) { i, a ->
                longArrayOf(pc.open(cstr(i, a[0])).toLong())
            },
            HostFunction("vfs", "pc_read", FunctionType.of(listOf(I32, I32, I32, I64), listOf(I64))) { i, a ->
                longArrayOf(pc.read(a[0].toInt(), i.memory(), a[1].toInt(), a[2].toInt(), a[3]))
            },
            HostFunction("vfs", "pc_fill", FunctionType.of(listOf(I32, I32, I32, I64, I64), emptyList<ValType>())) { i, a ->
                pc.fill(a[0].toInt(), i.memory(), a[1].toInt(), a[2].toInt(), a[3], a[4]); null
            },
            HostFunction("vfs", "pc_write", FunctionType.of(listOf(I32, I64, I32), emptyList<ValType>())) { _, a ->
                pc.write(a[0].toInt(), a[1], a[2].toInt()); null
            },
            HostFunction("vfs", "pc_truncate", FunctionType.of(listOf(I32, I64), emptyList<ValType>())) { _, a ->
                pc.truncate(a[0].toInt(), a[1]); null
            },
            HostFunction("vfs", "pc_drop", FunctionType.of(listOf(I32), emptyList<ValType>())) { i, a ->
                pc.drop(cstr(i, a[0])); null
            },
        )

        // WasmGC 브리지(합성 모듈)의 스트리밍 싱크 — typed funcref 로 call_ref 되는 호스트 함수. 참조 인자라
        // applyWithRefs 경로로만 들어온다 (refArgs[0] = gc_stream 컨텍스트 externref, [1] = 행 GC 배열).
        val gcSink = HostFunction("host", "sink",
            FunctionType.of(listOf(ValType.ExternRef, ValType.AnyRef), listOf(ValType.I32)),
            object : WasmFunctionHandle {
                override fun apply(instance: Instance, vararg args: Long): LongArray =
                    throw UnsupportedOperationException("host.sink 는 참조 인자 — applyWithRefs 전용")
                override fun applyWithRefs(instance: Instance, args: LongArray, refArgs: Array<Any?>): CallResult =
                    CallResult.of(longArrayOf(GcBridge.dispatchSink(refArgs[0], refArgs[1]).toLong()), null)
            })

        val threadSpawn = HostFunction("wasi", "thread-spawn", FunctionType.of(listOf(ValType.I32), listOf(ValType.I32)), spawnHandle)

        // UDF (§19): helpers.c 트램펄린 → 브리지 gc_udf_call → host.udf(env, udf, kind, ctx, argc, argv).
        // user_data 가 브리지 $objs 핸들이라 Udf 객체와 이 child 의 CallbackEnv 가 externref 로 바로 들어온다 —
        // 런타임 맵/락 없음. host.env 는 child 마다 첫 UDF 호출 때 1회만 불린다 (브리지가 전역에 보관).
        val udfHost = HostFunction("host", "udf",
            FunctionType.of(listOf(ValType.ExternRef, ValType.ExternRef, ValType.I32, ValType.I32, ValType.I32, ValType.I32), emptyList()),
            object : WasmFunctionHandle {
                override fun apply(instance: Instance, vararg args: Long): LongArray =
                    throw UnsupportedOperationException("host.udf 는 참조 인자 — applyWithRefs 전용")
                override fun applyWithRefs(instance: Instance, args: LongArray, refArgs: Array<Any?>): CallResult {
                    val env = unwrapRef(refArgs[0]) as CallbackEnv
                    val udf = unwrapRef(refArgs[1]) as? JvmCallbacks.Udf ?: error("user_data 핸들에 Udf 가 없음")
                    val ctx = args[3].toInt()
                    when (args[2].toInt()) {
                        0 -> udf.xFunc(env, ctx, args[4].toInt(), args[5].toInt())
                        1 -> udf.xStep(env, ctx, args[4].toInt(), args[5].toInt())
                        2 -> udf.xFinal(env, ctx)
                        3 -> udf.xValue(env, ctx)
                        else -> udf.xInverse(env, ctx, args[4].toInt(), args[5].toInt())
                    }
                    return CallResult.of(LongArray(0), null)
                }
            })
        // 가상 테이블 (§30): helpers.c 트램펄린 → 브리지 gc_vt → host.vt(env, obj, op, a..e) : rc
        val vtHost = HostFunction("host", "vt",
            FunctionType.of(listOf(ValType.ExternRef, ValType.ExternRef) + List(6) { ValType.I32 }, listOf(ValType.I32)),
            object : WasmFunctionHandle {
                override fun apply(instance: Instance, vararg args: Long): LongArray =
                    throw UnsupportedOperationException("host.vt 는 참조 인자 — applyWithRefs 전용")
                override fun applyWithRefs(instance: Instance, args: LongArray, refArgs: Array<Any?>): CallResult {
                    val env = unwrapRef(refArgs[0]) as CallbackEnv
                    val rc = VtabDispatch.dispatch(env, unwrapRef(refArgs[1]), args[2].toInt(),
                        args[3].toInt(), args[4].toInt(), args[5].toInt(), args[6].toInt(), args[7].toInt())
                    return CallResult.of(longArrayOf(rc.toLong()), null)
                }
            })
        val envHost = HostFunction("host", "env",
            FunctionType.of(emptyList(), listOf(ValType.ExternRef)),
            object : WasmFunctionHandle {
                override fun apply(instance: Instance, vararg args: Long): LongArray =
                    throw UnsupportedOperationException("host.env 는 참조 결과 — applyWithRefs 전용")
                // 인자가 없으면 endive 가 args/refArgs 를 null 로 넘긴다
                override fun applyWithRefs(instance: Instance, args: LongArray?, refArgs: Array<Any?>?): CallResult =
                    CallResult.of(longArrayOf(0), arrayOf<Any?>(newEnv(instance)))
            })

        // helpers.c 의 나머지 콜백 (콜레이션·훅, env.*) — user_data 키로 레지스트리 디스패치. 콜레이션은 sorter
        // 보조 스레드(별도 child)에서도 불리므로 child 별 브리지 테이블이 아니라 런타임 레지스트리에 둔다.
        // 콜백의 JVM 예외는 wasm 프레임을 관통해 step 호출자에게 전파된다 (sqlite4j 와 동일 시맨틱).
        val i32 = ValType.I32
        val i64 = ValType.I64
        val cb = callbacks
        val callbackImports = arrayOf(
            HostFunction("env", "xCompare", FunctionType.of(listOf(i32, i32, i32, i32, i32), listOf(i32))) { i, a ->
                val m = i.memory()
                val r = cb.collation(a[0].toInt())
                    .compare(m.readBytes(a[2].toInt(), a[1].toInt()), m.readBytes(a[4].toInt(), a[3].toInt()))
                longArrayOf(r.toLong())
            },
            HostFunction("env", "xDestroyCollation", FunctionType.of(listOf(i32), emptyList<ValType>())) { _, a ->
                cb.free(a[0].toInt()); null
            },
            HostFunction("env", "xBusy", FunctionType.of(listOf(i32, i32), listOf(i32))) { _, a ->
                longArrayOf(cb.busy(a[0].toInt()).callback(a[1].toInt()).toLong())
            },
            HostFunction("env", "xProgress", FunctionType.of(listOf(i32), listOf(i32))) { _, a ->
                // §23: 가상 스레드면 여기서 캐리어를 내어 준다 (wasm 프레임도 전부 Java 프레임이라 unmount 가능).
                // 사용자 progress handler 가 걸린 동안에도 같은 지점에서 양보한다.
                if (yieldEveryOps > 0 && Thread.currentThread().isVirtual) { vtYields.increment(); vtYield() }
                // §49: 스레드 인터럽트 = 문장 중단. 생성 코드의 인터럽트 확인은 꺼 두었으므로 (게스트를 아무 데서나 끊지 않게)
                // 여기서 SQLITE_INTERRUPT 로 깨끗이 끝낸다. 플래그는 지우지 않는다 (호출자가 본다).
                val k = a[0].toInt()
                longArrayOf(when {
                    Thread.currentThread().isInterrupted -> 1L
                    k == YIELD_ONLY_KEY -> 0L
                    else -> cb.progress(k).progress().toLong()
                })
            },
            HostFunction("env", "xCommit", FunctionType.of(listOf(i32), listOf(i32))) { _, a ->
                longArrayOf(cb.commit(a[0].toInt()).commit().toLong())
            },
            HostFunction("env", "xRollback", FunctionType.of(listOf(i32), emptyList<ValType>())) { _, a ->
                cb.rollback(a[0].toInt()).rollback(); null
            },
            HostFunction("env", "xUpdate", FunctionType.of(listOf(i32, i32, i32, i32, i64), emptyList<ValType>())) { i, a ->
                val m = i.memory()
                cb.update(a[0].toInt())
                    .update(a[1].toInt(), mem.cstr(a[2].toInt()).orEmpty(), mem.cstr(a[3].toInt()).orEmpty(), a[4])
                null
            },
        )

        // 공유 WASI 1개 + RW-락 정책 (§9.1 — stateless 벌크 Memory(ByteArrayMemory)가 선행 조건):
        //  - writeLock: fd table 구조 변형 3종 — path_open(allocate)/fd_close(free)/fd_renumber(free+set)
        //  - readLock: 데이터플레인 fd_*/path_*/sock_*(table 은 get 만) + poll_oneoff(sleep 이 I/O 비차단)
        //  - 무락: clock/random/environ/args/sched_yield — 결과 쓰기도 stateless 벌크라 안전
        val lockedWasi = wasi.toHostFunctions().map { old ->
            val name = old.name()
            when {
                name == "path_readlink" ->
                    HostFunction(old.module(), old.name(), old.functionType()) { a, b ->
                        wasiGuard(name) { wasiLock.read { readlink(a, b) ?: old.handle().apply(a, *b) } }
                    }
                name == "path_open" || name == "fd_close" || name == "fd_renumber" ->
                    HostFunction(old.module(), old.name(), old.functionType()) { a, b ->
                        wasiGuard(name) { wasiLock.write { old.handle().apply(a, *b) } }
                    }
                // §49: 잠자는 도중 인터럽트되면 endive 는 예외를 던지고 InterruptedException 이 플래그를 지운다 →
                // 플래그를 되살리고 EINTR. busy handler 의 잠은 짧게 끝나고 다음 progress 확인이 문장을 끝낸다.
                name == "poll_oneoff" ->
                    HostFunction(old.module(), old.name(), old.functionType()) { a, b ->
                        try {
                            wasiLock.read { old.handle().apply(a, *b) }
                        } catch (e: RuntimeException) {
                            if (e.cause is InterruptedException) { Thread.currentThread().interrupt(); longArrayOf(WASI_EINTR) }
                            else wasiGuard(name) { throw e }
                        }
                    }
                name.startsWith("fd_") ||
                    name.startsWith("path_") || name.startsWith("sock_") ->
                    HostFunction(old.module(), old.name(), old.functionType()) { a, b ->
                        wasiGuard(name) { wasiLock.read { old.handle().apply(a, *b) } }
                    }
                else -> old
            }
        }.toTypedArray()

        return ImportValues.builder()
            .addFunction(*lockedWasi)
            .addFunction(threadSpawn)
            .addFunction(*vfsImports)
            .addFunction(shmBarrier)
            .addFunction(HostFunction("vfs", "close_main", FunctionType.of(listOf(ValType.I32), emptyList<ValType>())) { i, a ->
                hostPathOf(mem.cstr(a[0].toInt()).orEmpty())?.let { HostFileOwners.close(it, fileOwner) }; null
            })
            .addFunction(*pageCacheImports)
            .addFunction(*hostFileImports)
            .addFunction(gcSink, udfHost, envHost, vtHost)
            .addFunction(*callbackImports)
            .addMemory(ImportMemory("env", "memory", mem))
            .build()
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
     * **스레드 없는 워커** (§22) — wasm pthread 의 정체성(스택/TLS/tid)은 child 인스턴스 전역과 공유 메모리에만 있고,
     * 그걸 붙잡고 잠든 JVM 스레드는 없다. export 호출은 caller 스레드가 [exports] 로 **직접** 한다 (§9.2).
     * [tid]/[args] = wasi_thread_start 를 다시 불러 libc exit 을 태우는 데 쓰는 값 ([closeChild]).
     *
     * 호출은 child 당 직렬화 필수 (__stack_pointer 전역 공유) — [SqliteWorker] 의 per-child 락이 담당.
     */
    class ChildModule internal constructor(
        val exports: JvmVfsModule_ModuleExports,
        internal val tid: Int,
        internal val args: Int,
        /** child 인스턴스 자체 — 런타임 로드 확장(§28)을 이 child 의 테이블·export 에 묶을 때. */
        internal val instance: Instance,
    )

    /**
     * 워커 1개 spawn — **스레드를 만들지 않는다** (§22). route A(pthread_create 안)에서 child 인스턴스를 만들고,
     * pthread_create 가 리턴한 뒤 이 스레드가 child 의 wasi_thread_start 를 직접 불러 TLS/SP/tid 를 세팅한다.
     * route B 는 detach 후 [SpawnWorkerHandle.Suspend] 로 wasm 스택을 접고 돌아온다 — 이후 export 호출은
     * 아무 caller 스레드가 per-child 락 아래에서 한다. 종료는 [closeChild] 가 같은 start_args 로 다시 들어가 리턴.
     */
    fun spawnPthread(): ChildModule {
        val req: SpawnWorkerHandle.Phase1
        mainLock.withLock {
            val pt = malloc(4)
            // route A 는 이 pthread_create 호출 **안에서 이 스레드에 동기로** 일어난다. 디스패처는 start_args 의
            // (fn=0, arg=SENTINEL) 로 알아보고 결과를 routeA 에 남긴다 (mainLock 아래라 한 번에 하나).
            spawnHandle.routeA = null
            val rc = exports.pthreadCreate(pt, 0, /*start_func=테이블 slot*/ 0, SpawnWorkerHandle.ARG_SENTINEL)
            free(pt)
            check(rc == 0) { "pthread_create rc=$rc (route A 실패 포함); workerErrors=$workerErrors" }
            req = checkNotNull(spawnHandle.routeA) { "route A 미수행 (fn=0 spawn 인데 디스패처 미호출)" }
            spawnHandle.routeA = null
        }
        val childExports = req.exports
        try {
            // route B: wasi_thread_start 는 start_args 의 arg 를 slot 0 디스패처에 그대로 넘긴다 → 표식으로 단계를 알린다
            mem.writeI32(req.args + SpawnWorkerHandle.START_ARG_OFFSET, SpawnWorkerHandle.ARG_START)
            childExports.wasiThreadStart(req.tid, req.args)
            error("route B 가 접히지 않음 (Start 단계 미도달)")
        } catch (t: Throwable) {
            if (!t.isSuspend()) throw t
        }
        return ChildModule(childExports, req.tid, req.args, req.instance)
    }

    private fun Throwable.isSuspend(): Boolean =
        generateSequence(this) { it.cause }.any { it === SpawnWorkerHandle.Suspend }

    /**
     * 워커 종료: 같은 start_args 로 wasi_thread_start 에 다시 들어가 이번엔 리턴 → libc detached exit
     * (스택/TLS 자가 해제, thread list 정리) — 예전 워커 VT 가 깨어나 리턴하던 것과 같은 wasm 경로를 이 스레드가 탄다.
     * 호출측은 in-flight export 호출이 없음을 보장할 것 ([SqliteWorker] 가 락으로 담당).
     */
    fun closeChild(c: ChildModule) {
        mem.writeI32(c.args + SpawnWorkerHandle.START_ARG_OFFSET, SpawnWorkerHandle.ARG_EXIT)
        c.exports.wasiThreadStart(c.tid, c.args)
    }

    /**
     * 실행 중 문장 중단 — `sqlite3_interrupt` 는 "다른 스레드에서 호출해도 안전"이 문서화된 API
     * (db 구조체에 플래그만 씀). 실행 중인 문장은 SQLITE_INTERRUPT(9)로 중단되고, 문장이 없으면 no-op.
     */
    fun interruptDb(dbPtr: Int) {
        if (directMain) {
            // 실행 중인 문장이 mainLock 과 인스턴스의 __stack_pointer 를 쥐고 있다 → export 를 부르지 않고 플래그만 쓴다.
            // (스레드 없는 빌드의 AtomicLoad 는 일반 load — fence 로 바로 보이게.)
            mem.writeI32(dbPtr + interruptOffset, 1)
            java.lang.invoke.VarHandle.fullFence()
            return
        }
        mainLock.withLock { exports.sqlite3Interrupt(dbPtr) }
    }

    fun malloc(n: Int): Int = mainLock.withLock { exports.malloc(n) }
    fun free(ptr: Int) { if (ptr != 0) mainLock.withLock { exports.free(ptr) } }

    /** NUL 종단 C 문자열을 main 힙에 복사 — 호출측이 [free]. */
    fun cString(s: String): Int {
        val b = s.toByteArray(Charsets.UTF_8)
        val p = malloc(b.size + 1)
        mem.putBytes(p, b, nulTerminate = true)
        return p
    }

    private inline fun <T> withCString(s: String, f: (Int) -> T): T {
        val p = cString(s)
        try { return f(p) } finally { free(p) }
    }

    // ---- 메인 인스턴스에서 직접 쓰는 간이 C API (셋업/검증용) — 전부 mainLock 하 ----
    fun openDb(path: String): Int = mainLock.withLock {
        val pp = malloc(4)
        try {
            val rc = withCString(path) { exports.sqlite3Open(it, pp) }
            val db = mem.readInt(pp)
            if (rc != 0) throw SqliteNativeException(rc, "sqlite3_open($path) rc=$rc")
            db
        } finally {
            free(pp)
        }
    }

    fun exec(db: Int, sql: String): Int = mainLock.withLock { withCString(sql) { exports.sqlite3Exec(db, it, 0, 0, 0) } }
    fun closeDb(db: Int): Unit = mainLock.withLock { exports.sqlite3CloseV2(db) }

    private fun <T> scalar(db: Int, sql: String, read: (Int) -> T, empty: T): T = mainLock.withLock {
        val pp = malloc(4)
        try {
            withCString(sql) { exports.sqlite3PrepareV2(db, it, -1, pp, 0) }
            val st = mem.readInt(pp)
            try {
                if (exports.sqlite3Step(st) == 100) read(st) else empty
            } finally {
                exports.sqlite3Finalize(st)
            }
        } finally {
            free(pp)
        }
    }

    fun scalarLong(db: Int, sql: String): Long = scalar(db, sql, { exports.sqlite3ColumnInt64(it, 0) }, 0L)
    fun scalarText(db: Int, sql: String): String =
        scalar(db, sql, { mem.cstr(exports.sqlite3ColumnText(it, 0)).orEmpty() }, "")

    /**
     * 워커 1개 생성 — 런타임의 유일한 spawn 경로 ([spawnLock] 직렬화). open + WAL/synchronous/busy_timeout + warmup.
     * DataSource·WAL 풀·JDBC 포트 모두 여기로 온다.
     */
    internal fun newWorker(guestPath: String, flags: OpenFlags = OpenFlags.DEFAULT): SqliteWorker =
        if (directMain) mainLock.withLock { SqliteWorker.direct(this, guestPath, flags) }
        else spawnLock.withLock { SqliteWorker.spawn(this, guestPath, flags) }

    /**
     * 워커 커넥션의 기본 progress handler — 인터럽트 확인(§49) + 가상 스레드 양보(§23, 켜져 있을 때).
     * 사용자 handler 를 해제할 때도 이걸로 되돌린다. 주기는 [yieldEveryOps] 가 있으면 그것, 없으면 [INTERRUPT_CHECK_OPS].
     */
    internal fun installProgress(x: JvmVfsModule_ModuleExports, db: Int) {
        x.sqlite3ProgressHandler(db, if (yieldEveryOps > 0) yieldEveryOps else INTERRUPT_CHECK_OPS, cbPtrs.xProgress, YIELD_ONLY_KEY)
    }

    /** 워커 커넥션에 정적 링크 확장을 등록한다 (§47). 0 이면 아무것도 안 한다. */
    internal fun installExtensions(x: JvmVfsModule_ModuleExports, db: Int) {
        if (extensions == 0) return
        val rc = x.jvmRegisterExtensions(db, extensions)
        if (rc != 0) throw SqliteNativeException(rc, "정적 확장 등록 실패 rc=$rc")
    }

    /** WASI(in-flight I/O 와 배타) + sorter/워커 VT executor 종료. 워커는 호출측이 먼저 닫는다 ([RuntimeHandle]). */
    private val closedFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    val isClosed: Boolean get() = closedFlag.get()

    /**
     * `path_readlink` 보강 — 링크 대상이 **preopen 안의 호스트 절대 경로**면 guest 절대 경로로 바꿔 돌려준다
     * (`abs.db -> /host/dir/a.db` 를 `/db/a.db` 로). 그 밖(상대 경로, preopen 밖, 오류)은 endive 원래 구현 (null).
     * endive 1.1.0 은 링크 대상의 마지막 이름만 돌려줘(§32) 상대 경로까지 여기서 다뤘지만, 1.3.1 은 링크 전체를 '/' 구분자로 돌려준다 (§33).
     * dirFd: wasi-libc 의 readlink 는 preopen fd(3 부터, [preopens] 순서 = endive 의 LinkedHashMap 순서) + 상대 경로로 부른다.
     */
    private fun readlink(inst: Instance, a: LongArray): LongArray? {
        val pre = preopens.entries.toList().getOrNull(a[0].toInt() - 3) ?: return null
        val m = inst.memory()
        val raw = m.readString(a[1].toInt(), a[2].toInt())
        if (raw.startsWith("/")) return null
        val dir = pre.value.toAbsolutePath().normalize()
        val path = dir.resolve(raw).normalize()
        if (!path.startsWith(dir)) return null
        val target = try { java.nio.file.Files.readSymbolicLink(path) } catch (_: Exception) { return null }
        if (!target.isAbsolute) return null
        val t = target.normalize()
        val (g, h) = preopens.entries.firstOrNull { t.startsWith(it.value.toAbsolutePath().normalize()) } ?: return null
        // guest 구분자는 '/' 뿐 — Windows 호스트의 '\' 를 바꾼다
        val rel = h.toAbsolutePath().normalize().relativize(t)
        val out = g.trimEnd('/') + "/" + rel.toString().replace(rel.fileSystem.separator, "/")
        val bytes = out.toByteArray(Charsets.UTF_8)
        val used = minOf(bytes.size, a[4].toInt())
        m.write(a[3].toInt(), bytes, 0, used)
        m.writeI32(a[5].toInt(), used)
        return longArrayOf(0L)
    }

    /** close 직후 한 번 불린다 — 이 런타임을 목록에 둔 쪽이 참조를 놓게 (§27 커넥션 런타임 회수). */
    @Volatile internal var onClose: (() -> Unit)? = null

    override fun close() {
        if (!closedFlag.compareAndSet(false, true)) return
        try {
            wasiLock.write { wasi.close() }
            // §32 닫히지 않은 호스트 파일·매핑(비정상 종료 경로) — 참조를 돌려줘야 채널·락이 남지 않는다
            locks.releaseOwner(connTag)
            walIndex.closeAll()
            hostHandles.values.forEach { runCatching { HostFiles.close(it.h) } }
            hostHandles.clear()
        } finally {
            try { ownedExecutor?.shutdown() } finally { onClose?.invoke(); onClose = null }
        }
    }

    companion object {
        private const val INITIAL_PAGES = 512
        /** 커넥션별 메모리 모드의 첫 크기 (4MiB = 모듈 최소) — 커넥션마다 32MiB 를 미리 잡지 않는다. */
        private const val ISOLATED_INITIAL_PAGES = 64
        /** wal.c `WAL_READ_LOCK(0)` — shm 락 슬롯 3..7 = read mark 슬롯. */
        private const val WAL_READ_LOCK0 = 3
        /** 양보 전용 progress handler 의 user_data — [JvmCallbacks] 키(1부터)와 겹치지 않는다. */
        internal const val YIELD_ONLY_KEY = -1
        /** 인터럽트 확인 주기 (VDBE 명령 수, §49) — 1000 명령마다 호스트 호출 한 번. */
        internal const val INTERRUPT_CHECK_OPS = 1000
        private const val WASI_EINTR = 27L

        /**
         * JDK 25 부터 `Thread.yield()` (와 `sleep(0)`) 는 캐리어가 모두 바쁠 때 **타이머로 깨어난** 가상 스레드
         * (busy handler 의 sleep 등)에게 차례를 넘기지 못한다 — 순수 Java 로도 재현 (§55). `parkNanos(1)` 은 넘긴다.
         * JDK 21 은 yield 로 충분하고 parkNanos 가 ~5µs 로 비싸 그대로 둔다.
         */
        private val YIELD_BY_PARK = Runtime.version().feature() >= 25

        /** 가상 스레드에서 캐리어를 내어 준다 — 인터럽트 플래그가 서 있으면 parkNanos 는 바로 돌아온다 (플래그 유지, §49). */
        internal fun vtYield() {
            if (YIELD_BY_PARK) java.util.concurrent.locks.LockSupport.parkNanos(1) else Thread.yield()
        }
        private const val MAX_PAGES = 32768
        /** wal-index 슬롯 상한 — 8MiB = region 쌍 128개 (WAL 프레임 약 100만 개분). 지연 할당. */
        private const val SHM_BYTES = 8 * 1024 * 1024
        /** 테스트 전용 — wal-index 슬롯 상한 (region 소진 검증). null = [SHM_BYTES]. */
        @Volatile internal var shmBytesForTest: Int? = null
        /** memsys5 최소 할당 단위 — 작은 할당은 lookaside 가 받으므로 64B 면 제어 바이트 오버헤드 ~1.5%. */
        private const val FIXED_HEAP_MIN_ALLOC = 64
        // §32 호스트 파일 I/O 결과 코드 (sqlite3.h)
        private const val SQLITE_CANTOPEN = 14
        private const val SQLITE_OPEN_CREATE = 0x4
        private const val SQLITE_IOERR_READ = 266
        private const val SQLITE_IOERR_SHORT_READ = 522
        private const val SQLITE_IOERR_WRITE = 778
        private const val SQLITE_IOERR_FSYNC = 1034
        private const val SQLITE_IOERR_TRUNCATE = 1546
        private const val SQLITE_IOERR_FSTAT = 1802
        private const val SQLITE_SYNC_DATAONLY = 0x10
    }
}

/**
 * 하이브리드 thread-spawn 디스패처 — main 의 `wasi.thread-spawn` import 와 child 테이블 slot 0 ref 가 모두 여기를 가리킨다
 * (테이블은 LLD min=max 고정이라 grow 불가 → null-trap 예약석 slot 0 재활용).
 *
 * 세 갈래 (§9, §9.2):
 *  - **route A** — [JvmVfsRuntime.spawnPthread] 가 `pthread_create(fn=0, arg=ARG_SENTINEL)` 를
 *    부르면, libc 의 thread-spawn 이 그 호출 **안에서 같은 스레드로** 여기 들어온다. child 인스턴스만 만들어
 *    [routeA] 에 돌려준다. (fn=0 은 위조 spawn 만 쓴다 — 정상 guest 는 null 함수 포인터로 생성할 수 없다.)
 *  - **route B** — pthread_create 리턴 뒤 같은 caller 스레드가 child 의 `wasi_thread_start` 를 부르면 slot 0 을 거쳐 `ARG_START`:
 *    detach 후 [Suspend] 로 wasm 스택을 접는다. 종료 때는 `ARG_EXIT` 로 다시 들어가 리턴 → libc detached exit. **워커 전용 스레드 없음** (§22).
 *  - **guest 발 진짜 spawn** (sorter 보조 스레드 등) — fn ≠ 0. lazy 로 child 를 만들어 VT 에서 실행.
 */
internal class SpawnWorkerHandle(
    val delegatedSpawns: AtomicInteger,
    val spawnFuncIdx: Int,
    /** child 인스턴스의 import — 런타임 [JvmVfsRuntime.store] 의 한 벌 (첫 spawn 때 읽으므로 지연 공급). */
    private val imports: () -> ImportValues,
    /** guest 발 스레드 실행기 — 런타임의 [JvmVfsRuntime.executor] (소유·종료는 런타임). */
    private val executor: Executor,
    private val workerErrors: Thread.UncaughtExceptionHandler,
) : WasmFunctionHandle {

    /** wasi_thread_start 에 넘길 tid — 고유 양수면 충분 (tls+40 에 저장됨). */
    private val threadCounter = AtomicInteger(1)

    /** route A 결과 — child 인스턴스와 그 tid/start_args. */
    class Phase1(val exports: JvmVfsModule_ModuleExports, val instance: Instance, val tid: Int, val args: Int)

    /**
     * route A 의 결과를 [JvmVfsRuntime.spawnPthread] 에 넘기는 자리 — 같은 스레드에서 mainLock 아래 pthread_create 호출 안에서만 채워진다
     * (ThreadLocal·ScopedValue·전역 없이 런타임 객체 상태로).
     */
    @Volatile internal var routeA: Phase1? = null

    /**
     * route B 를 접는 신호. 이 시점의 wasm 스택은 wasi_thread_start → __wasi_thread_start_C → (call_indirect) 뿐이고
     * 어떤 libc 락도 쥐지 않는다 — TLS·tid·stack pointer 전역은 child 인스턴스에 남는다 (pthread 는 "살아 있는" 상태).
     */
    internal object Suspend : RuntimeException(null, null, false, false) {
        private fun readResolve(): Any = Suspend
    }

    companion object {
        /** 위조 spawn 의 start_arg — 디스패처가 route A 를 알아보는 표식 (start_args = {.., fn@8 = 0, arg@12 = 이것}). */
        internal const val ARG_SENTINEL = 0x5EA1
        /** route B 진입·종료 표식 — start_args 의 arg 칸에 써 두면 slot 0 디스패처의 첫 인자로 온다. 홀수 = 정렬된 포인터와 안 겹친다. */
        internal const val ARG_START = 0x5EA3
        internal const val ARG_EXIT = 0x5EA5
        /** wasi-libc `struct start_args` 의 arg 오프셋 (fn = 8, arg = 12 — §9.1 자가 검증과 같은 레이아웃). */
        internal const val START_ARG_OFFSET = 12
    }


    /** child 인스턴스 생성 + 트램펄린 패치 — route A(eager)와 진짜 spawn(lazy) 공용. */
    private fun buildChild(instance: Instance): Instance {
        // 런타임 Store 의 ("wasi","thread-spawn") 가 이미 이 디스패처라 child 도 같은 import 한 벌을 쓴다.
        val w = Instance.builder(instance.module())
            .withMachineFactory(JvmVfsModule::create)
            .withImportValues(imports())
            .withStart(false).withInitialize(true)
            .build()
        // 부트스트랩 트램펄린: child 테이블 slot 0(LLD null-trap 예약석) → 이 디스패처.
        // spawnPthread 가 위조한 fn=0 의 call_indirect 만 여기를 지난다 (진짜 pthread_create
        // 는 fn≠0 이라 무관). setRef 의 ref 는 "모듈 함수 인덱스 공간"(import 섹션 순서 —
        // spawnFuncIdx 가 그 안에서 thread-spawn import 의 번호)이고, imports().functions()
        // 의 추가 순서 배열과는 다른 공간이다. 테이블은 인스턴스별 사본이라 main 은 불변.
        w.table(0).setRef(0, spawnFuncIdx, w)
        return w
    }

    override fun apply(instance: Instance, vararg args: Long): LongArray {
        val v = args[0].toInt()
        ThreadLocalRandom.current()   // 이 스레드의 TLR 시드 초기화 (wasi random_get 이 TLR 공유 사용)

        // route B (slot 0 = start_func(arg)): arg 가 표식이면 단계. 그 밖의 v 는 thread-spawn import 의 start_args 포인터.
        if (v == ARG_START) {
            // caller 스레드, wasi_thread_start 의 call_indirect(slot 0). TLS/SP 세팅 완료 상태. wasm 스택을 예외로 접고 돌아간다 —
            // pthread 정체성(TLS·tid·스택)은 인스턴스와 메모리에 그대로 남는다.
            val x = JvmVfsModule_ModuleExports(instance)
            check(x.pthreadDetach(x.pthreadSelf()) == 0) { "pthread_detach 실패" }
            throw Suspend
        }
        if (v == ARG_EXIT) return longArrayOf(0)   // 리턴 → __wasi_thread_start_C 의 detached exit (스택/TLS 해제)

        val sMem = instance.memory()
        if (sMem.readInt(v + 8) == 0 && sMem.readInt(v + START_ARG_OFFSET) == ARG_SENTINEL) {
            // route A — main 의 pthread_create **안** (libc 가 __tl_lock 보유 구간): fn=0 은 위조 spawn 뿐 (정상 guest 는 null 함수로 못 만든다).
            // **여기서 Java 예외가 wasm 을 관통하면 락이 고아가 된다** → 무예외, 실패 = 음수 (pthread_create 가 EAGAIN).
            return try {
                // child **eager 생성** (이 스레드 — 인스턴스 생성은 스레드 무관). route B 는 여기서 하지 않는다 — 아직 __tl_lock 안.
                val child = buildChild(instance)
                val tid = threadCounter.getAndIncrement()
                routeA = Phase1(JvmVfsModule_ModuleExports(child), child, tid, v)
                longArrayOf(tid.toLong())
            } catch (t: Throwable) {
                workerErrors.uncaughtException(Thread.currentThread(), t)
                longArrayOf(-1)
            }
        }

        // guest 발 진짜 pthread_create (예: sorter) — lazy 생성 (sqlite 의 create 는 빨리 리턴)
        // 여기는 guest 의 pthread_create 안(__tl_lock 구간)이라 예외를 wasm 으로 흘리면 안 된다 → 실패는 음수 (EAGAIN).
        val tid = threadCounter.getAndIncrement()
        return try {
            executor.execute {
                try {
                    ThreadLocalRandom.current()
                    JvmVfsModule_ModuleExports(buildChild(instance)).wasiThreadStart(tid, v)
                } catch (t: Throwable) {
                    workerErrors.uncaughtException(Thread.currentThread(), t)   // 넘겨받은 실행기도 런타임에 보고
                }
            }
            this.delegatedSpawns.incrementAndGet()
            longArrayOf(tid.toLong())
        } catch (t: Throwable) {
            workerErrors.uncaughtException(Thread.currentThread(), t)
            longArrayOf(-1)
        }
    }
}

/** WASI preview1 errno: EIO */
private const val WASI_EIO = 29L

/** 파일명 ↔ 작은 정수 id (1부터). 이름 수가 유한한 파일(메인 DB/WAL)만 등록된다 — 읽기는 락 없이 배열 조회. */
internal class FileNameTable {
    private val ids = ConcurrentHashMap<String, Int>()
    @Volatile private var names: Array<String?> = arrayOfNulls(16)
    private var next = 1
    private val lock = ReentrantLock()

    fun intern(name: String): Int = ids[name] ?: lock.withLock {
        ids[name] ?: next++.also { id ->
            if (id >= names.size) names = names.copyOf(names.size * 2)
            names[id] = name
            ids[name] = id          // 배열에 넣은 뒤 공개 → name(id) 가 항상 채워진 칸을 본다
        }
    }

    fun name(id: Int): String = names[id] ?: error("미등록 파일 id=$id")
}


/** 호스트로 들어온 externref → Java 객체 (endive 가 [WasmExternRef] 로 감싸 줄 때가 있다). */
internal fun unwrapRef(o: Any?): Any? = if (o is WasmExternRef && o.isObjectRef) o.objectValue() else o

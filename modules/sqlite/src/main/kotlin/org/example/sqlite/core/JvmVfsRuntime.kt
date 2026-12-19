package org.example.sqlite.core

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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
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
 *  - 파일 I/O 는 WASI 위임(RW-락 정책), 락/shm 은 [JvmVfsLocks] + [ShmArena] (JVM 인메모리)로
 *    처리하는 커스텀 VFS(`os_jvm`)
 *  - 워커는 wasm 내부 `pthread_create` → `wasi.thread-spawn` import → `wasi_thread_start` 정석 부트스트랩
 *
 * 생성 = 배선: 프로퍼티 초기화 순서가 곧 부팅 순서다 (공유메모리 → WASI → 디스패처 → main 인스턴스
 * → `_initialize` → `install_jvm_vfs` → shm arena). 순수 JVM (네이티브/JNI 없음).
 *
 * @param preopens guest 경로 → host 디렉터리 (예: "/db" to dbDir)
 * @param fixedHeapBytes 0 보다 크면 SQLite C 힙을 이 크기의 memsys5 고정 풀로 (§17). 0 = dlmalloc (기존).
 */
class JvmVfsRuntime internal constructor(
    preopens: Map<String, Path>,
    val fixedHeapBytes: Int,
    /**
     * null = 기본 모드 (커넥션들이 이 런타임의 공유 memory 0 하나를 같이 쓴다).
     * 아니면 커넥션별 메모리 모드(§21): 이 런타임이 커넥션 하나이고, 락·wal-index 원본·페이지 캐시만 [shared] 로 나눈다.
     */
    private val shared: SharedVfs?,
) : AutoCloseable {

    @JvmOverloads
    constructor(preopens: Map<String, Path> = emptyMap(), fixedHeapBytes: Int = 0) : this(preopens, fixedHeapBytes, null)

    /** 커넥션별 메모리 모드면 이 런타임의 conn 키 상위 32비트 (파일 핸들 포인터가 메모리마다 겹치므로). */
    private val connTag: Long = (shared?.nextRuntimeId() ?: 0).toLong() shl 32
    private fun conn(raw: Long): Long = connTag or (raw and 0xffffffffL)

    /**
     * 공유 linear memory — [ByteArrayMemory] 는 벌크가 원래 절대 인덱스(`System.arraycopy`)라
     * position 상태가 없어 동시 접근 안전 (§9.1 함정 3 — ByteBufferMemory 한정 레이스라 래퍼 불필요).
     */
    val mem: Memory = ByteArrayMemory(MemoryLimits(if (shared == null) INITIAL_PAGES else ISOLATED_INITIAL_PAGES, MAX_PAGES, true))

    /** VFS 파일명 intern 표 (os_jvm.c `vfs.name_id`) — 락/shm 호출은 이름 대신 id 로 들어온다. */
    private val fileNames = FileNameTable()

    /**
     * main 인스턴스 export 의 유일한 입구 — 인스턴스는 `__stack_pointer` 가 하나라 동시 진입 시 스택이 충돌한다.
     * main 을 만지는 모든 공개 경로(malloc/free/셋업 C API/spawn/interrupt/진단)가 이 락을 지난다.
     */
    private val mainLock = ReentrantLock()

    /**
     * 워커 spawn 직렬화 (§9: 동시 open/WAL 초기화/memory.grow 경합 금지) — 런타임의 **유일한** spawn 경로
     * [newWorker] 안에만 있다 (호출측 DataSource/WAL 풀/JDBC 는 락을 따로 두지 않는다).
     */
    private val spawnLock = ReentrantLock()

    internal val locks = shared?.locks ?: JvmVfsLocks()
    internal val arena = ShmArena(mem)
    /** 커넥션별 메모리 모드의 wal-index 사본 (기본 모드면 null — arena 가 곧 공유 wal-index). */
    private val replica: ShmReplica? = shared?.let { ShmReplica(mem, it.hub, arena) }
    internal fun shmDiag(): String = replica?.diag() ?: "-"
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
    val pageCache = shared?.pageCache ?: JvmPageCache()

    /**
     * child 인스턴스의 [CallbackEnv] — 브리지가 child 마다 첫 UDF 호출 때 `host.env` 로 1회 받아 자기 전역에 둔다 (§19).
     * 그래서 런타임 맵이 없다. (전에는 `synchronizedMap(WeakHashMap<Instance, CallbackEnv>)` 였는데, 값(env → exports
     * → instance)이 키를 강하게 쥐어 weak 키가 풀리지 않았다 — child 가 닫혀도 엔트리가 남는 누수.)
     */
    private fun newEnv(i: Instance): CallbackEnv = CallbackEnv(JvmVfsModule_ModuleExports(i), i.memory())

    private val wasi: WasiPreview1 = WasiPreview1.builder()
        .withOptions(
            WasiOptions.builder()
                .inheritSystem()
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

    private val spawnHandle = SpawnWorkerHandle(delegatedSpawns, spawnFuncIdx, { importValues }) { t, e ->
        workerErrors.add(e)
    }

    /**
     * 이 런타임의 import 레지스트리 — WASI(RW-락)·thread-spawn·VFS·페이지 캐시·GC 브리지 호스트 함수와
     * 공유 메모리. main 과 모든 child 가 **같은 한 벌**로 인스턴스화된다 (child 마다 parent 의
     * `imports()` 를 다시 모으지 않는다). 커넥션별 메모리 같은 변형은 이 Store 를 복사해 바꾼다.
     */
    internal val store: Store = Store().addImportValues(buildImports())
    private val importValues: ImportValues = store.toImportValues()

    val main: Instance = Instance.builder(module)
        .withMachineFactory(JvmVfsModule::create)
        .withImportValues(importValues)
        .withStart(false).withInitialize(true).build()

    val exports = JvmVfsModule_ModuleExports(main)

    init {
        exports._initialize()
        if (fixedHeapBytes > 0) {
            // sqlite3_initialize(= install_jvm_vfs 안의 vfs_register) 전에만 설정 가능
            val rc = exports.jvmConfigFixedHeap(fixedHeapBytes, FIXED_HEAP_MIN_ALLOC)
            check(rc == 0) { "memsys5 고정 힙 설정 실패 rc=$rc (${fixedHeapBytes}B)" }
        }
        check(exports.installJvmVfs() == 0) { "install_jvm_vfs 실패" }
        if (fixedHeapBytes > 0) {
            // 풀의 3/4 에서 soft limit: 넘으면 pcache1 이 새 페이지 대신 LRU 재활용 + sqlite3_release_memory.
            // (풀 자체가 hard 상한 — memsys5 가 NULL 을 주면 SQLITE_NOMEM.)
            exports.sqlite3SoftHeapLimit64(fixedHeapBytes.toLong() * 3 / 4)
        }
        val arenaBytes = if (shared == null) ARENA_BYTES else ISOLATED_ARENA_BYTES
        arena.base = exports.malloc(arenaBytes)
        arena.capacity = arenaBytes
        if (shared != null) exports.jvmSetShmSync(1)
    }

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
            HostFunction("vfs", name, List(np) { ValType.I32 }, listOf(ValType.I32)) { i, a ->
                longArrayOf(body(i, a))
            }

        // 락/shm 의 파일 키: 메인 DB/WAL 은 열 때 1회 intern 한 id 로 받는다 (호출마다 C 문자열 디코드 없음, §18).
        // id 0 = intern 안 한 파일 → 이전처럼 z 를 읽는다.
        fun key(id: Long, z: Long): String = if (id != 0L) fileNames.name(id.toInt()) else cstr(null, z)
        val vfsImports = arrayOf(
            hf("name_id", 1) { i, a -> fileNames.intern(cstr(i, a[0])).toLong() },
            hf("lock", 4) { _, a -> locks.lock(conn(a[0]), key(a[1], a[2]), a[3].toInt()).toLong() },
            hf("unlock", 4) { _, a -> locks.unlock(conn(a[0]), key(a[1], a[2]), a[3].toInt()).toLong() },
            hf("check_reserved", 3) { _, a -> locks.checkReserved(conn(a[0]), key(a[1], a[2])).toLong() },
            hf("shm_map", 5) { _, a ->
                val n = key(a[0], a[1])
                (replica?.map(n, a[2].toInt(), a[3].toInt(), a[4].toInt())
                    ?: arena.map(n, a[2].toInt(), a[3].toInt(), a[4].toInt())).toLong()
            },
            hf("shm_lock", 6) { _, a ->
                val n = key(a[1], a[2]); val flags = a[5].toInt()
                val r = replica
                if (r == null) {
                    locks.shmLock(conn(a[0]), n, a[3].toInt(), a[4].toInt(), flags).toLong()
                } else if (flags and JvmVfsLocks.SHM_UNLOCK != 0) {
                    r.sync(n)   // 풀기 직전: 락 아래에서 쓴 것을 원본에
                    r.noteLock(n, a[3].toInt(), a[4].toInt(), exclusive = false, unlock = true)
                    locks.shmLock(conn(a[0]), n, a[3].toInt(), a[4].toInt(), flags).toLong()
                } else {
                    val rc = locks.shmLock(conn(a[0]), n, a[3].toInt(), a[4].toInt(), flags)
                    if (rc == JvmVfsLocks.OK) {
                        r.sync(n)   // 잡은 직후: 남이 쓴 것을 사본으로
                        r.noteLock(n, a[3].toInt(), a[4].toInt(), flags and JvmVfsLocks.SHM_EXCLUSIVE != 0, unlock = false)
                    }
                    rc.toLong()
                }
            },
            hf("shm_unmap", 4) { _, a ->
                val n = key(a[1], a[2])
                locks.shmUnmap(conn(a[0]), n)
                val r = replica
                if (r != null) r.unmap(n, a[3].toInt() != 0) else if (a[3].toInt() != 0) arena.dropFile(n)
                0L
            },
        )
        val shmBarrier = HostFunction("vfs", "shm_barrier", List(3) { ValType.I32 }, emptyList<ValType>()) { _, a ->
            replica?.sync(key(a[1], a[2])); null
        }

        val pc = pageCache
        val I32 = ValType.I32; val I64 = ValType.I64
        val pageCacheImports = arrayOf(
            HostFunction("vfs", "pc_open", listOf(I32, I32), listOf(I32)) { i, a ->
                longArrayOf(pc.open(cstr(i, a[0])).toLong())
            },
            HostFunction("vfs", "pc_read", listOf(I32, I32, I32, I64), listOf(I64)) { i, a ->
                longArrayOf(pc.read(a[0].toInt(), i.memory(), a[1].toInt(), a[2].toInt(), a[3]))
            },
            HostFunction("vfs", "pc_fill", listOf(I32, I32, I32, I64, I64), emptyList<ValType>()) { i, a ->
                pc.fill(a[0].toInt(), i.memory(), a[1].toInt(), a[2].toInt(), a[3], a[4]); null
            },
            HostFunction("vfs", "pc_write", listOf(I32, I64, I32), emptyList<ValType>()) { _, a ->
                pc.write(a[0].toInt(), a[1], a[2].toInt()); null
            },
            HostFunction("vfs", "pc_truncate", listOf(I32, I64), emptyList<ValType>()) { _, a ->
                pc.truncate(a[0].toInt(), a[1]); null
            },
            HostFunction("vfs", "pc_drop", listOf(I32), emptyList<ValType>()) { i, a ->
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

        val threadSpawn = HostFunction("wasi", "thread-spawn", listOf(ValType.I32), listOf(ValType.I32), spawnHandle)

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
            HostFunction("env", "xCompare", listOf(i32, i32, i32, i32, i32), listOf(i32)) { i, a ->
                val m = i.memory()
                val r = cb.collation(a[0].toInt())
                    .compare(m.readBytes(a[2].toInt(), a[1].toInt()), m.readBytes(a[4].toInt(), a[3].toInt()))
                longArrayOf(r.toLong())
            },
            HostFunction("env", "xDestroyCollation", listOf(i32), emptyList<ValType>()) { _, a ->
                cb.free(a[0].toInt()); null
            },
            HostFunction("env", "xBusy", listOf(i32, i32), listOf(i32)) { _, a ->
                longArrayOf(cb.busy(a[0].toInt()).callback(a[1].toInt()).toLong())
            },
            HostFunction("env", "xProgress", listOf(i32), listOf(i32)) { _, a ->
                longArrayOf(cb.progress(a[0].toInt()).progress().toLong())
            },
            HostFunction("env", "xCommit", listOf(i32), listOf(i32)) { _, a ->
                longArrayOf(cb.commit(a[0].toInt()).commit().toLong())
            },
            HostFunction("env", "xRollback", listOf(i32), emptyList<ValType>()) { _, a ->
                cb.rollback(a[0].toInt()).rollback(); null
            },
            HostFunction("env", "xUpdate", listOf(i32, i32, i32, i32, i64), emptyList<ValType>()) { i, a ->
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
                name == "path_open" || name == "fd_close" || name == "fd_renumber" ->
                    HostFunction(old.module(), old.name(), old.functionType()) { a, b ->
                        wasiGuard(name) { wasiLock.write { old.handle().apply(a, *b) } }
                    }
                name == "poll_oneoff" || name.startsWith("fd_") ||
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
            .addFunction(*pageCacheImports)
            .addFunction(gcSink, udfHost, envHost)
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
        internal val shutdown: CompletableFuture<Unit>,
        internal val lifetime: CompletableFuture<Void>,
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
        req.started.get(30, TimeUnit.SECONDS)   // route B 실패도 여기로 전파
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
        c.lifetime.get(10, TimeUnit.SECONDS)
    }

    /**
     * 실행 중 문장 중단 — `sqlite3_interrupt` 는 "다른 스레드에서 호출해도 안전"이 문서화된 API
     * (db 구조체에 플래그만 씀). 실행 중인 문장은 SQLITE_INTERRUPT(9)로 중단되고, 문장이 없으면 no-op.
     */
    fun interruptDb(dbPtr: Int): Unit = mainLock.withLock {
        exports.sqlite3Interrupt(dbPtr)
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
        spawnLock.withLock { SqliteWorker.spawn(this, guestPath, flags) }

    /** WASI(in-flight I/O 와 배타) + sorter/워커 VT executor 종료. 워커는 호출측이 먼저 닫는다 ([RuntimeHandle]). */
    override fun close() {
        try {
            wasiLock.write { wasi.close() }
        } finally {
            spawnHandle.shutdown()
        }
    }

    companion object {
        private const val INITIAL_PAGES = 512
        /** 커넥션별 메모리 모드의 첫 크기 (4MiB = 모듈 최소) — 커넥션마다 32MiB 를 미리 잡지 않는다. */
        private const val ISOLATED_INITIAL_PAGES = 64
        /** 커넥션별 메모리 모드의 wal-index 사본 arena — region 32KiB × 16 (WAL 프레임 약 6만 개분). */
        private const val ISOLATED_ARENA_BYTES = 512 * 1024
        private const val MAX_PAGES = 32768
        private const val ARENA_BYTES = 8 * 1024 * 1024
        /** memsys5 최소 할당 단위 — 작은 할당은 lookaside 가 받으므로 64B 면 제어 바이트 오버헤드 ~1.5%. */
        private const val FIXED_HEAP_MIN_ALLOC = 64
    }
}

/**
 * 하이브리드 thread-spawn 디스패처 — main 의 `wasi.thread-spawn` import 와 child 테이블 slot 0 ref 가 모두 여기를 가리킨다
 * (테이블은 LLD min=max 고정이라 grow 불가 → null-trap 예약석 slot 0 재활용).
 *
 * 세 갈래 (§9, §9.2):
 *  - **route A** — [JvmVfsRuntime.spawnPthread] 가 [childCallbackScope] 에 [Phase1] 을 바인딩한 채 `pthread_create(fn=0)` 를
 *    부르면, libc 의 thread-spawn 이 그 호출 **안에서 같은 스레드로** 여기 들어온다. child 인스턴스를 즉시 만들고 워커 VT 를
 *    띄운 뒤 exports 를 [Phase1] 에 돌려준다. (fn=0 은 위조 spawn 만 쓴다 — 정상 guest 는 null 함수 포인터로 생성할 수 없다.)
 *  - **route B** — 워커 VT 의 `wasi_thread_start` 가 slot 0 을 call_indirect 하면 [Phase2]: detach 후 [Phase2.shutdown] 이
 *    완성될 때까지 잠든다 (= 스택/TLS/tid 를 가진 정체성 캐리어; 실제 호출은 caller 스레드가 exports 로 직접).
 *  - **guest 발 진짜 spawn** (sorter 보조 스레드 등) — 스코프 미바인딩. lazy 로 child 를 만들어 VT 에서 실행.
 */
class SpawnWorkerHandle(
    val delegatedSpawns: AtomicInteger,
    val spawnFuncIdx: Int,
    /** child 인스턴스의 import — 런타임 [JvmVfsRuntime.store] 의 한 벌 (첫 spawn 때 읽으므로 지연 공급). */
    private val imports: () -> ImportValues,
    private val workerErrors: Thread.UncaughtExceptionHandler,
) : WasmFunctionHandle {

    /** wasi_thread_start 에 넘길 tid — 고유 양수면 충분 (tls+40 에 저장됨). */
    private val threadCounter = AtomicInteger(1)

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
        @Volatile var lifetime: CompletableFuture<Void>? = null
        val started = CompletableFuture<Unit>()
        val shutdown = CompletableFuture<Unit>()
    }

    class Phase2(
        val started: CompletableFuture<Unit>,
        val shutdown: CompletableFuture<Unit>,
    ) : SpawnPhase

    companion object {
        internal val childCallbackScope: ScopedValue<SpawnPhase> = ScopedValue.newInstance()

        /** 위조 spawn 의 start_arg 상수 — start_args@12 레이아웃 자가 검증용 (키 역할 아님). */
        internal const val ARG_SENTINEL = 0x5EA1
    }

    private val factory = Thread.ofVirtual().name("sqlite-worker-", 1)
        .uncaughtExceptionHandler(workerErrors).inheritInheritableThreadLocals(false)
        .factory()

    private val executor = Executors.newThreadPerTaskExecutor(factory)

    /** 런타임 종료 시 — 새 spawn 을 받지 않는다 (워커 VT 는 [JvmVfsRuntime.closeChild] 로 이미 끝났고 sorter VT 는 단명). */
    fun shutdown() = executor.shutdown()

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
                    val lifetime = CompletableFuture.runAsync({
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
                    // 런타임 workerErrors 로 (spawnPthread 의 실패 메시지가 그걸 보여준다)
                    workerErrors.uncaughtException(Thread.currentThread(), t)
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

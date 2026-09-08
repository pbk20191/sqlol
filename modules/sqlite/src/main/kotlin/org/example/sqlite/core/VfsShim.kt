package org.example.sqlite.core

import run.endive.runtime.HostFunction
import run.endive.runtime.ImportValues
import run.endive.runtime.Instance
import run.endive.runtime.Memory
import run.endive.wasm.WasmModule
import run.endive.wasm.types.FunctionImport
import run.endive.wasm.types.FunctionType
import run.endive.wasm.types.ImportSection
import run.endive.wasm.types.TypeSection
import run.endive.wasm.types.ValType
import run.endive.wasm.types.Value
import java.lang.invoke.VarHandle
import java.util.Collections
import java.util.WeakHashMap

/**
 * 커스텀 VFS `jvmvfs` — **`os_jvm.c` 대체**. 이로써 wasm 안의 우리 C 가 0 줄이 된다.
 *
 * ### 하는 일 (`os_jvm.c` 와 동일)
 * 기본(WASI) VFS 를 복사해 파일 I/O 는 **그대로 위임**하고, 락(`xLock`/`xUnlock`/
 * `xCheckReservedLock`)과 공유메모리(`xShm*`)만 JVM 으로 뺀다 → 다중 커넥션 WAL 을
 * JVM 인메모리 락 + 공유 linear memory 의 wal-index 로 구현한다.
 *
 * ### 세 원시기능 (전부 `VfsAbiSpikeTest` 로 실측 — BUILD.md §14)
 * 1. **구조체 ABI**: `sqlite3_vfs`/`sqlite3_io_methods` 는 공개 ABI 이고 wasm32 에선 전 필드가
 *    4바이트다. 오프셋이 틀리면 컴파일도 링크도 통과하고 **조용히 이상하게 돌기** 때문에,
 *    스파이크가 등록된 구조체를 되읽어 아는 값(`zName`, `szOsFile`, 슬롯 연속성)과 대조한다.
 * 2. **위임**: 16 메서드 중 9개는 원본을 되불러야 한다 —
 *    `table.instance(slot).getMachine().call(table.ref(slot), args)` ([Ctx.delegate]).
 * 3. **함수 포인터 공급**: [CallbackShim] 과 같은 합성 shim — import 가 함수 인덱스를 선점한다.
 *
 * ### 왜 인스턴스마다 shim 인가 (불변식 8)
 * 위임은 **호출한 호스트의 테이블**에서 슬롯을 읽어 **그 호스트의 인스턴스**로 실행돼야 한다.
 * 워커 한가운데서 main 의 인스턴스로 `xRead` 를 돌리면 main 의 `__stack_pointer` 를 쓴다.
 * 구조체는 **공유 메모리에 하나**뿐이므로 슬롯 인덱스는 전 인스턴스 동일해야 한다 —
 * [install] 이 main 기준으로 base 를 한 번 정하고 이후엔 그 인덱스에 심기만 한다.
 *
 * ### 폐기한 설계
 * "원본 정적 vtable 의 7개 항목만 전역 패치하면 커스텀 VFS 가 아예 불필요" — 원본 vtable 이
 * **파일 종류마다 다르다**(실측: main 과 journal/wal 이 다른 주소). 변종을 하나 놓치면 그 파일만
 * 조용히 락 없이 돈다.
 */
internal class VfsShim(
    private val main: Instance,
    private val exports: com.example.wasm.JvmVfsModule_ModuleExports,
    private val mem: Memory,
    private val locks: JvmVfsLocks,
    private val arena: ShmArena,
    /** 무예외 구간에서 삼킨 오류를 여기로 올린다 ([JvmVfsRuntime.workerErrors]). */
    private val errors: MutableCollection<Throwable>,
) {

    /** 첫 슬롯의 테이블 인덱스. [install] 전에는 -1. */
    var base: Int = -1
        private set

    /** 조립한 구조체 주소 (공유 메모리, 런타임 수명 내내 유효 — 해제하지 않는다). */
    private var vfsPtr = 0
    private var ioMethodsPtr = 0

    /** 위임 대상 원본 VFS 와 그 `szOsFile` — [SPECS] 의 `xOpen` 이 real 핸들을 그 크기로 잡는다. */
    private var origVfs = 0
    private var origSzOsFile = 0

    private val shims: MutableMap<Instance, Instance> = Collections.synchronizedMap(WeakHashMap())

    /**
     * 원본 조회 → 슬롯 확보 → 구조체 조립 → `sqlite3_vfs_register(makeDefault=1)`. 부팅 때 **1회**.
     *
     * 호출 시점: `_initialize()` 직후, 커넥션이 열리기 전 (불변식 6 — main export 직접 호출).
     * 순서가 중요하다 — [attachTo] 가 만드는 [Ctx] 는 [origVfs] 를 호출 시점에 읽지만,
     * 구조체 조립은 [base] 를 필요로 하므로 슬롯 확보가 먼저다.
     */
    fun install() {
        check(base < 0) { "이미 설치됨 (base=$base)" }

        origVfs = exports.sqlite3VfsFind(0)
        check(origVfs != 0) { "기본 VFS 를 찾을 수 없다" }
        origSzOsFile = mem.readInt(origVfs + Vfs.SZ_OS_FILE)
        check(origSzOsFile > 0) { "원본 szOsFile=$origSzOsFile — ABI 가정 재검토" }

        base = main.table(0).grow(SPECS.size, Value.REF_NULL_VALUE, main)
        check(base >= 0) {
            "VFS 슬롯 확보 실패 — wasm 을 `-Wl,--growable-table` 로 빌드했는지 확인 (BUILD.md §14)"
        }
        attachTo(main)

        // ── sqlite3_io_methods (iVersion 2 = shm 지원) ──────────────────────────────
        ioMethodsPtr = exports.malloc(Io.SIZE)
        check(ioMethodsPtr != 0) { "io_methods 할당 실패" }
        mem.writeI32(ioMethodsPtr + Io.I_VERSION, 2)
        for ((k, spec) in SPECS.withIndex()) {
            val off = IO_OFFSET[spec.name] ?: continue        // xOpen 은 vfs 쪽이라 여기 없다
            mem.writeI32(ioMethodsPtr + off, base + k)
        }
        check(IO_OFFSET.size == SPECS.size - 1) { "io_methods 항목 수 불일치" }

        // ── sqlite3_vfs: 원본을 통째로 복사하고 4필드만 교체 ────────────────────────
        // 나머지(delete/access/fullPathname/randomness/time…)는 원본 함수 포인터 그대로라
        // 위임 코드조차 필요 없다 — `os_jvm.c` 의 `gJvmVfs = *gOrig` 와 같은 수법이다.
        val size = Vfs.sizeFor(mem.readInt(origVfs + Vfs.I_VERSION))
        vfsPtr = exports.malloc(size)
        check(vfsPtr != 0) { "sqlite3_vfs 할당 실패" }
        mem.write(vfsPtr, mem.readBytes(origVfs, size))
        mem.writeI32(vfsPtr + Vfs.SZ_OS_FILE, VFile.SIZE)
        mem.writeI32(vfsPtr + Vfs.P_NEXT, 0)
        mem.writeI32(vfsPtr + Vfs.Z_NAME, cString("jvmvfs"))
        mem.writeI32(vfsPtr + Vfs.X_OPEN, base + SPECS.indexOfFirst { it.name == X_OPEN })

        val rc = exports.sqlite3VfsRegister(vfsPtr, 1)
        check(rc == 0) { "sqlite3_vfs_register 실패 rc=$rc" }
    }

    /** `zName` 용 영속 C 문자열 — 등록된 VFS 가 계속 가리키므로 해제하지 않는다. */
    private fun cString(s: String): Int {
        val b = s.toByteArray(Charsets.UTF_8)
        val p = exports.malloc(b.size + 1)
        check(p != 0) { "zName 할당 실패" }
        mem.write(p, b)
        mem.writeByte(p + b.size, 0)
        return p
    }

    /**
     * [host] 에 shim 을 붙이고 슬롯을 채운다. child 생성 훅에서 불린다.
     *
     * **예외를 던지지 않는다** — route A(= `pthread_create` 안)는 무예외 구간이다(불변식 3).
     */
    fun attachTo(host: Instance) {
        if (base < 0) return
        try {
            val table = host.table(0)
            val need = base + SPECS.size
            if (table.size() < need) {
                val got = table.grow(need - table.size(), Value.REF_NULL_VALUE, host)
                check(got >= 0 && table.size() >= need) { "VFS 슬롯 증설 실패 (need=$need)" }
            }
            val ctx = Ctx(this, host)
            val functions = SPECS.map { spec ->
                val zeros = LongArray(spec.type.returns().size) { SQLITE_IOERR.toLong() }
                HostFunction(MODULE_NAME, spec.name, spec.type) { _: Instance, args: LongArray ->
                    // VFS 는 wasm 한가운데서 불린다 — Java 예외가 관통하면 sqlite 가 정리를 못 한다.
                    // rc 로 바꾸고 진단은 workerErrors 로 올린다 (조용히 삼키지 않는다).
                    try {
                        spec.body(ctx, args)
                    } catch (t: Throwable) {
                        errors.add(IllegalStateException("VFS ${spec.name} 실패", t))
                        zeros
                    }
                }
            }
            val shim = Instance.builder(MODULE)
                .withImportValues(ImportValues.builder().addFunction(*functions.toTypedArray()).build())
                .build()
            shims[host] = shim
            for (k in SPECS.indices) table.setRef(base + k, k, shim)
        } catch (t: Throwable) {
            errors.add(IllegalStateException("VFS shim 배선 실패 — 이 인스턴스는 파일 I/O 불가", t))
        }
    }

    /**
     * 위임과 JVM 호출에 필요한 **host 별** 컨텍스트.
     *
     * 런타임 상태([origVfs] 등)는 **호출 시점에** shim 에서 읽는다 — [attachTo] 가 [install] 중간에
     * 불리므로 생성 시점에 캡처하면 아직 안 채워진 값을 잡는다.
     */
    private class Ctx(private val shim: VfsShim, val host: Instance) {
        val mem: Memory = host.memory()
        val locks: JvmVfsLocks get() = shim.locks
        val arena: ShmArena get() = shim.arena

        /** `JvmFile.real` — 위임 대상 파일 핸들. */
        fun real(f: Int) = mem.readInt(f + VFile.REAL)

        /** `JvmFile.fid` — 락/shm 키 (`xOpen` 에서 1회 발급). */
        fun fid(f: Int) = mem.readInt(f + VFile.FID)

        /** 커넥션 식별자 = 파일 핸들 포인터 (`os_jvm.c` 의 `CONN(f)` 과 같다 — 고유하면 된다). */
        fun conn(f: Int) = f

        fun sqliteMalloc(n: Int) = shim.exports.sqlite3Malloc(n)
        fun sqliteFree(p: Int) = shim.exports.sqlite3Free(p)

        /** 테이블 슬롯을 함수 포인터로 보고 호출한다 — **이 호스트의** 테이블·인스턴스로. */
        fun callSlot(slot: Int, args: LongArray): Long {
            val table = host.table(0)
            val target = table.instance(slot) ?: host
            return target.getMachine().call(table.ref(slot), args)[0]
        }

        /** 원본 VFS 의 `xOpen` 슬롯. */
        fun origOpenSlot() = mem.readInt(shim.origVfs + Vfs.X_OPEN)
        fun origVfsPtr() = shim.origVfs
        fun origSzOsFile() = shim.origSzOsFile
        fun ioMethods() = shim.ioMethodsPtr

        /**
         * 원본 vtable 의 [off] 메서드를 부른다. 첫 인자는 항상 **real** 핸들이다.
         * 슬롯이 0(원본이 그 메서드를 안 가짐)이면 [absent] — C 의 `m->x ? m->x(...) : 기본값`.
         */
        fun delegate(f: Int, off: Int, vararg args: Long, absent: Long): Long {
            val real = real(f)
            val slot = mem.readInt(mem.readInt(real) + off)
            if (slot == 0) return absent
            return callSlot(slot, longArrayOf(real.toLong(), *args))
        }
    }

    private class Spec(val name: String, val type: FunctionType, val body: (Ctx, LongArray) -> LongArray?)

    // ── 구조체 레이아웃 (wasm32 — 전 필드 4바이트, 실측 확인) ───────────────────────

    /** `sqlite3_vfs` 필드 오프셋. */
    private object Vfs {
        const val I_VERSION = 0
        const val SZ_OS_FILE = 4
        const val P_NEXT = 12
        const val Z_NAME = 16
        const val X_OPEN = 24

        /** iVersion 별 크기 — v1 은 `xGetLastError`(68)까지, v2 는 +`xCurrentTimeInt64`, v3 은 +3필드. */
        fun sizeFor(iVersion: Int) = when {
            iVersion <= 1 -> 72
            iVersion == 2 -> 76
            else -> 88
        }
    }

    /** `sqlite3_io_methods` (iVersion 2) — 오프셋은 [IO_OFFSET]. */
    private object Io {
        const val I_VERSION = 0
        const val SIZE = 68
    }

    /** 우리 `sqlite3_file` = `{ pMethods, real, fid }` — `os_jvm.c` 의 `JvmFile` 과 동일. */
    private object VFile {
        const val P_METHODS = 0
        const val REAL = 4
        const val FID = 8
        const val SIZE = 12
    }

    companion object {
        private const val MODULE_NAME = "vfsm"
        private const val X_OPEN = "xOpen"

        private const val SQLITE_OK = 0L
        private const val SQLITE_NOMEM = 7L
        private const val SQLITE_IOERR = 10L
        private const val SQLITE_NOTFOUND = 12L

        /** `SQLITE_IOERR | (21<<8)` */
        private const val SQLITE_IOERR_SHMMAP = 5386L

        private val I32 = ValType.I32
        private val I64 = ValType.I64

        private fun sig(vararg params: ValType, result: ValType? = null) =
            FunctionType.of(params.toList(), listOfNotNull(result))

        private fun rc(v: Long) = longArrayOf(v)

        /** `sqlite3_io_methods` 안에서 각 메서드가 놓일 오프셋. `xOpen` 은 vfs 쪽이라 없다. */
        private val IO_OFFSET = mapOf(
            "xClose" to 4, "xRead" to 8, "xWrite" to 12, "xTruncate" to 16, "xSync" to 20,
            "xFileSize" to 24, "xLock" to 28, "xUnlock" to 32, "xCheckReservedLock" to 36,
            "xFileControl" to 40, "xSectorSize" to 44, "xDeviceCharacteristics" to 48,
            "xShmMap" to 52, "xShmLock" to 56, "xShmBarrier" to 60, "xShmUnmap" to 64,
        )

        /**
         * **VFS 17종의 단일 진실** — 이름·시그니처·본문 ([CallbackShim] 과 같은 규율).
         * 위임 9종은 원본 vtable 로, 락·shm 7종은 JVM 으로. `xOpen` 만 vfs 구조체 쪽이다.
         */
        private val SPECS: List<Spec> = listOf(
            // ── xOpen — real 핸들을 원본 크기로 잡아 위임하고, fid 를 발급한다 ────────
            // 파일명 문자열을 다루는 곳은 **여기 하나**다 (i32 fileId 전환의 요점).
            Spec(X_OPEN, sig(I32, I32, I32, I32, I32, result = I32)) { c, a ->
                val zName = a[1].toInt()
                val file = a[2].toInt()
                for (i in 0 until VFile.SIZE step 4) c.mem.writeI32(file + i, 0)
                val real = c.sqliteMalloc(c.origSzOsFile())
                if (real == 0) return@Spec rc(SQLITE_NOMEM)
                val openRc = c.callSlot(
                    c.origOpenSlot(),
                    longArrayOf(c.origVfsPtr().toLong(), a[1], real.toLong(), a[3], a[4]),
                )
                if (openRc != SQLITE_OK) {
                    c.sqliteFree(real)
                    return@Spec rc(openRc)
                }
                // NULL(임시 파일)은 "" 로 묶는다 — `os_jvm.c` 와 동일 시맨틱.
                val name = if (zName == 0) "" else c.mem.readCString(zName)
                c.mem.writeI32(file + VFile.REAL, real)
                c.mem.writeI32(file + VFile.FID, c.locks.idFor(name))
                c.mem.writeI32(file + VFile.P_METHODS, c.ioMethods())
                rc(SQLITE_OK)
            },

            // ── 위임 9종 ─────────────────────────────────────────────────────────────
            Spec("xClose", sig(I32, result = I32)) { c, a ->
                val f = a[0].toInt()
                val real = c.real(f)                       // 해제 전에 잡아 둔다
                val r = c.delegate(f, 4, absent = SQLITE_OK)
                c.sqliteFree(real)
                rc(r)
            },
            Spec("xRead", sig(I32, I32, I32, I64, result = I32)) { c, a ->
                rc(c.delegate(a[0].toInt(), 8, a[1], a[2], a[3], absent = SQLITE_IOERR))
            },
            Spec("xWrite", sig(I32, I32, I32, I64, result = I32)) { c, a ->
                rc(c.delegate(a[0].toInt(), 12, a[1], a[2], a[3], absent = SQLITE_IOERR))
            },
            Spec("xTruncate", sig(I32, I64, result = I32)) { c, a ->
                rc(c.delegate(a[0].toInt(), 16, a[1], absent = SQLITE_IOERR))
            },
            Spec("xSync", sig(I32, I32, result = I32)) { c, a ->
                rc(c.delegate(a[0].toInt(), 20, a[1], absent = SQLITE_OK))
            },
            Spec("xFileSize", sig(I32, I32, result = I32)) { c, a ->
                rc(c.delegate(a[0].toInt(), 24, a[1], absent = SQLITE_IOERR))
            },
            Spec("xFileControl", sig(I32, I32, I32, result = I32)) { c, a ->
                rc(c.delegate(a[0].toInt(), 40, a[1], a[2], absent = SQLITE_NOTFOUND))
            },
            Spec("xSectorSize", sig(I32, result = I32)) { c, a ->
                rc(c.delegate(a[0].toInt(), 44, absent = 4096L))
            },
            Spec("xDeviceCharacteristics", sig(I32, result = I32)) { c, a ->
                rc(c.delegate(a[0].toInt(), 48, absent = 0L))
            },

            // ── 락: JVM 인메모리 ─────────────────────────────────────────────────────
            Spec("xLock", sig(I32, I32, result = I32)) { c, a ->
                val f = a[0].toInt()
                rc(c.locks.lock(c.conn(f), c.fid(f), a[1].toInt()).toLong())
            },
            Spec("xUnlock", sig(I32, I32, result = I32)) { c, a ->
                val f = a[0].toInt()
                rc(c.locks.unlock(c.conn(f), c.fid(f), a[1].toInt()).toLong())
            },
            Spec("xCheckReservedLock", sig(I32, I32, result = I32)) { c, a ->
                val f = a[0].toInt()
                c.mem.writeI32(a[1].toInt(), c.locks.checkReserved(c.conn(f), c.fid(f)))
                rc(SQLITE_OK)
            },

            // ── shm: 바이트는 공유 linear memory, 조율은 JVM ─────────────────────────
            Spec("xShmMap", sig(I32, I32, I32, I32, I32, result = I32)) { c, a ->
                val f = a[0].toInt()
                val bExtend = a[3].toInt()
                val ptr = c.arena.map(c.fid(f), a[1].toInt(), a[2].toInt(), bExtend)
                c.mem.writeI32(a[4].toInt(), ptr)
                rc(if (ptr != 0) SQLITE_OK else if (bExtend != 0) SQLITE_IOERR_SHMMAP else SQLITE_OK)
            },
            Spec("xShmLock", sig(I32, I32, I32, I32, result = I32)) { c, a ->
                val f = a[0].toInt()
                rc(
                    c.locks.shmLock(
                        c.conn(f), c.fid(f), a[1].toInt(), a[2].toInt(), a[3].toInt(),
                    ).toLong(),
                )
            },
            // `__atomic_thread_fence(SEQ_CST)` 의 JVM 대응물 (BUILD.md 의 배리어 사슬 그대로).
            Spec("xShmBarrier", sig(I32)) { _, _ -> VarHandle.fullFence(); null },
            Spec("xShmUnmap", sig(I32, I32, result = I32)) { c, a ->
                val f = a[0].toInt()
                val fid = c.fid(f)
                c.locks.shmUnmap(c.conn(f), fid)
                if (a[1].toInt() != 0) c.arena.dropFile(fid)
                rc(SQLITE_OK)
            },
        )

        /** [SPECS] 에서 코드 0줄 모듈을 합성한다 ([CallbackShim] 과 같은 방식). */
        private fun synthesize(specs: List<Spec>): WasmModule {
            val types = TypeSection.builder()
            val imports = ImportSection.builder()
            val typeIndex = LinkedHashMap<FunctionType, Int>()
            for (spec in specs) {
                val ti = typeIndex.getOrPut(spec.type) {
                    types.addFunctionType(spec.type)
                    typeIndex.size
                }
                imports.addImport(FunctionImport(MODULE_NAME, spec.name, ti))
            }
            return WasmModule.builder()
                .setTypeSection(types.build())
                .setImportSection(imports.build())
                .build()
        }

        private val MODULE: WasmModule = synthesize(SPECS)
    }
}

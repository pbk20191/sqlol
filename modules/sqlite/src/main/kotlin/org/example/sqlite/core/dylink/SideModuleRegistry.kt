package org.example.sqlite.core.dylink

import org.example.sqlite.core.JvmVfsRuntime
import run.endive.runtime.Instance
import java.util.Collections
import java.util.WeakHashMap

/**
 * 런타임 하나가 로드한 side module 들과 그 인스턴스별 바인딩을 관리한다.
 *
 * ### 왜 인스턴스마다 바인딩해야 하는가 (불변식 8, 전부 실측)
 * [JvmVfsRuntime] 은 워커(child)마다 **같은 모듈의 새 `Instance`** 를 만든다 — 메모리는 공유지만
 * globals/테이블은 인스턴스별 사본이다. PIC side module 은 자기 스택이 없고 **호출자의
 * `__stack_pointer` 를 import 해서** 쓰므로, 인스턴스를 하나만 두고 특정 SP 에 묶으면 다른 워커가
 * 호출하는 순간 남의 스택을 밟는다. 그 이전에, **endive `Instance` 하나를 여러 스레드에서 동시
 * 호출하는 것 자체가 안전하지 않다**(인터프리터 상태가 인스턴스 필드).
 *
 * ### 왜 테이블 base 가 인스턴스 간 같아야 하는가
 * 확장이 등록하는 함수 포인터(vtab 모듈 구조체, UDF)는 **공유 메모리**에 저장된다. 따라서 모든
 * 인스턴스의 테이블에서 **같은 인덱스가 같은 함수**여야 한다. 정적 링크에선 "같은 모듈 → 같은
 * 테이블"로 자동 보장되던 성질을 동적 로드에선 로더가 유지해야 한다: 모든 호스트의 테이블을
 * **같은 순서로 같은 크기만큼** 늘려 base 를 일치시키고, 어긋나면 즉시 실패한다.
 */
internal class SideModuleRegistry(private val rt: JvmVfsRuntime) {

    private val lock = Any()

    /**
     * host 모듈(main)의 data 세그먼트 — side module 바인딩이 공유 `Memory` 의 세그먼트 표를 덮어쓰므로
     * 바인딩 직후 이것으로 되돌린다 ([SideModuleBinder.bind] 의 설명 참조).
     */
    private val hostSegments: Array<run.endive.wasm.types.DataSegment>? =
        rt.main.module().dataSection()?.dataSegments()

    /** 로드 순서 = 테이블/메모리 예약 순서. child 팬아웃도 이 순서를 그대로 재생해야 base 가 맞는다. */
    private val loaded = mutableListOf<LoadedSideModule>()

    /**
     * 팬아웃 대상 호스트 인스턴스(= child). weak: 워커는 커넥션 churn 으로 계속 생기고 죽는다.
     * [JvmVfsRuntime.envCache] 와 같은 이유·같은 방식.
     */
    private val liveChildren: MutableSet<Instance> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    /**
     * 호스트 인스턴스 → 그 위에 만든 side 인스턴스들. 호스트가 살아 있는 동안 side 인스턴스를
     * 붙잡아 둔다(테이블 슬롯이 그 인스턴스를 참조하므로 GC 되면 안 된다). 호스트가 죽으면 함께 해제.
     */
    private val bindings: MutableMap<Instance, MutableList<Instance>> =
        Collections.synchronizedMap(WeakHashMap())

    val loadedNames: List<String> get() = synchronized(lock) { loaded.map { it.image.name } }

    /**
     * 확장을 로드하고 이후 열리는 모든 커넥션에 자동 등록한다 (`sqlite3_auto_extension`).
     *
     * 로더 절차 (BUILD.md §14):
     *  1. `dylink.0` 파싱 + 거부 조건 검사 ([SideModule.prepare])
     *  2. 메모리 예약 — `malloc` 후 정렬 올림, **`memorySize` 만큼 0 으로 채움**(함정 7:
     *     `__wasm_init_memory` 의 once-only 플래그가 이 영역에 살기 때문에, 0 이 아니면
     *     "이미 초기화됨"으로 읽혀 `.data` 가 영영 적용되지 않는다)
     *  3. main 테이블 증설 → `__table_base` (+진입점 슬롯 1)
     *  4. main 에 primary 바인딩 (start → data_relocs → _initialize)
     *  5. 진입점을 테이블에 심고 `sqlite3_auto_extension` 등록
     *  6. 이미 살아 있는 child 전부에 팬아웃
     *
     * **호출 시점 제약**: main 인스턴스 export 를 직접 부르므로 (불변식 6) 동시 사용 전,
     * 즉 커넥션을 열기 전에 호출해야 한다.
     */
    fun load(name: String, wasm: ByteArray): LoadedSideModule = synchronized(lock) {
        val image = SideModule.prepare(name, wasm)
        val entry = image.entryPoint
            ?: error("$name: sqlite3_<x>_init 진입점이 없다 — sqlite 확장이 아니다")

        val memoryBase = reserveZeroed(image.dylink)                                    // ②
        // ③ 테이블: elem(dylink.tableSize) + 진입점 1 + GOT.func 심볼당 1.
        //    슬롯 인덱스는 **모든 인스턴스에서 같아야** 하므로 여기서 한 번만 정한다.
        val tableBase = SideModuleBinder.reserveTable(rt.main, image.dylink, image.gotFuncNames.size)
        val gotSlots = image.gotFuncNames.withIndex().associate { (i, n) ->
            n to (tableBase + image.dylink.tableSize + 1 + i)
        }
        val space = SideModuleSpace(memoryBase, tableBase, image.dylink.tableSize, gotSlots)

        val side = SideModuleBinder.bind(image, space, rt.main, rt.mem, primary = true, hostDataSegments = hostSegments)   // ④
        remember(rt.main, side)

        // ⑤ 진입점 슬롯: elem 세그먼트에는 주소가 취해진 함수만 들어가므로 진입점은 직접 심는다.
        rt.main.table(0).setRef(space.entrySlot, image.functionIndexOf(entry), side)
        val rc = rt.main.export("sqlite3_auto_extension").apply(space.entrySlot.toLong())[0]
        check(rc == 0L) { "$name: sqlite3_auto_extension 실패 rc=$rc" }

        val record = LoadedSideModule(image, space, side)
        loaded += record

        for (child in liveChildren.toList()) attachOne(child, record)                     // ⑥
        record
    }

    /**
     * 새로 만들어진 child 에 로드된 확장 전부를 붙인다.
     *
     * **예외를 던지지 않는다.** 이 함수는 route A(= `pthread_create` 안의 host 함수)에서 호출될 수
     * 있고, 그 구간에서 Java 예외가 wasm 을 관통하면 libc 의 `__tl_lock` 이 고아가 된다(불변식 3).
     * 실패는 [JvmVfsRuntime.workerErrors] 에 적는다 — 그 child 는 확장 슬롯이 비어 있으므로 확장을
     * 실제로 쓰는 순간 트랩하지만, no-throw 구간에서 할 수 있는 최선이다.
     */
    fun attachTo(child: Instance) {
        liveChildren += child
        val snapshot = synchronized(lock) { loaded.toList() }
        if (snapshot.isEmpty()) return
        try {
            for (record in snapshot) attachOne(child, record)
        } catch (t: Throwable) {
            rt.workerErrors.add(IllegalStateException("확장 팬아웃 실패 — 이 워커는 확장을 쓸 수 없다", t))
        }
    }

    /**
     * 확장 하나를 호스트 하나에 붙인다.
     *
     * base 는 [load] 가 main 기준으로 정한 값을 **그대로 재사용**한다 — 호스트마다 grow 를 다시 해서
     * 반환값을 쓰면 안 된다(endive 가 모듈 `TableLimits` 를 변형하므로 인스턴스마다 시작 크기가 다르다).
     * 여기서는 그 인덱스가 **존재하도록** 보장만 하고, 값은 elem 세그먼트와 진입점 setRef 가 채운다.
     */
    private fun attachOne(host: Instance, record: LoadedSideModule) {
        SideModuleBinder.ensureCapacity(
            host, record.space.tableBase, record.image.dylink, record.image.gotFuncNames.size,
        )
        val side = SideModuleBinder.bind(record.image, record.space, host, rt.mem, primary = false, hostDataSegments = hostSegments)
        remember(host, side)
        host.table(0).setRef(
            record.space.entrySlot,
            record.image.functionIndexOf(record.image.entryPoint!!),
            side,
        )
    }

    private fun remember(host: Instance, side: Instance) {
        bindings.computeIfAbsent(host) { Collections.synchronizedList(mutableListOf()) } += side
    }

    /**
     * `memorySize` 만큼(정렬 올림) 확보하고 **0 으로 채운다**.
     * `malloc` 은 0 을 보장하지 않는데, zero-init 은 위생이 아니라 초기화 프로토콜의 전제다(함정 7).
     */
    private fun reserveZeroed(dylink: DylinkInfo): Int {
        if (dylink.memorySize == 0) return 0
        val raw = rt.exports.malloc(dylink.memoryReserveBytes)
        check(raw != 0) { "malloc(${dylink.memoryReserveBytes}) 실패" }
        val align = 1 shl dylink.memoryAlign
        val base = (raw + align - 1) and (align - 1).inv()
        var remaining = dylink.memorySize
        var at = base
        val zeros = ByteArray(minOf(remaining, 4096))
        while (remaining > 0) {
            val n = minOf(remaining, zeros.size)
            rt.mem.write(at, zeros, 0, n)
            at += n
            remaining -= n
        }
        return base
    }
}

package org.example.sqlite.core.dylink

import run.endive.runtime.GlobalInstance
import run.endive.runtime.ImportGlobal
import run.endive.runtime.ImportMemory
import run.endive.runtime.Instance
import run.endive.runtime.Store
import run.endive.wasm.Parser
import run.endive.wasm.WasmModule
import run.endive.wasm.types.ExternalType
import run.endive.wasm.types.MutabilityType
import run.endive.wasm.types.ValType
import run.endive.wasm.types.Value

/**
 * 로드 준비가 끝난 side module **이미지** — 불변이고 런타임 간 재사용 가능하다.
 *
 * 3층 분리(BUILD.md §14)의 첫 층: **Image(불변) / [SideModuleSpace](런타임당 1개) /
 * 바인딩(인스턴스마다)**. 이 경계는 취향이 아니라 실측된 제약에서 나온다 —
 * Space 는 모든 인스턴스가 **같은 값**을 봐야 하고(sqlite 가 함수 포인터를 공유 메모리에 보관),
 * 바인딩은 **인스턴스마다 달라야** 한다(불변식 8: 각자 그 child 의 `__stack_pointer`).
 */
internal class SideModule private constructor(
    val name: String,
    val module: WasmModule,
    val dylink: DylinkInfo,
    /** export 이름 집합 — `__wasm_apply_data_relocs` 같은 선택적 export 유무 판정에 쓴다. */
    val exportNames: Set<String>,
    /** `sqlite3_<x>_init` 진입점. 없으면 sqlite 확장이 아니다. */
    val entryPoint: String?,
    /** `GOT.func.<n>` import 의 심볼 이름 — 각각 테이블 슬롯 하나가 필요하다. */
    val gotFuncNames: List<String>,
    /** `GOT.mem.<n>` import 의 심볼 이름 — 각각 주소 하나로 해소된다. */
    val gotMemNames: List<String>,
) {
    /** export 이름 → 함수 인덱스 (없으면 null). */
    fun functionIndexOrNull(exportName: String): Int? {
        val es = module.exportSection()
        for (i in 0 until es.exportCount()) {
            val e = es.getExport(i)
            if (e.name() == exportName && e.exportType() == ExternalType.FUNCTION) return e.index()
        }
        return null
    }

    /** export 이름 → 글로벌 인덱스 (없으면 null). */
    fun globalIndexOrNull(exportName: String): Int? {
        val es = module.exportSection()
        for (i in 0 until es.exportCount()) {
            val e = es.getExport(i)
            if (e.name() == exportName && e.exportType() == ExternalType.GLOBAL) return e.index()
        }
        return null
    }
    /** side module 의 함수 export 인덱스 (테이블 슬롯에 심을 대상). */
    fun functionIndexOf(exportName: String): Int {
        val es = module.exportSection()
        for (i in 0 until es.exportCount()) {
            val e = es.getExport(i)
            if (e.name() == exportName) return e.index()
        }
        error("export 없음: $exportName")
    }

    companion object {
        /** sqlite 확장 진입점 규약: `sqlite3_<name>_init`. */
        private val ENTRY = Regex("^sqlite3_[A-Za-z0-9_]+_init$")

        /**
         * wasm 바이트를 검사해 [SideModule] 로 만든다.
         *
         * 여기서 **거부**하는 것 (전부 실측 근거가 있는 제약 — BUILD.md §14):
         *  - `dylink.0` 없음 → side module 이 아니다 (`-fPIC -shared` 로 빌드하지 않았다).
         *  - `tls` export 존재 → 확장이 `thread_local` 을 쓴다. 채택 툴체인의 산출물은
         *    `__tls_base` 를 **초기화 코드 없는 정의된 global(0)** 로 갖기 때문에, 그대로 쓰면
         *    0번지 근처를 밟는다. 로더가 child 마다 TLS 블록을 잡아주지 않는 한 지원 불가다.
         */
        fun prepare(name: String, wasm: ByteArray): SideModule {
            // ① 값싼 사전 검사: `dylink.0` 가 **첫 섹션**인가 (명세 요구, WasmModule 은 맵이라 순서를
            //    모른다). 디코딩 없이 섹션 헤더만 훑으므로, side module 이 아닌 입력을 전체 디코딩
            //    전에 거른다 — 확장은 서드파티 바이트라 이 순서가 낫다.
            require(DylinkInfo.isSideModuleBinary(wasm)) {
                "$name: dylink.0 가 첫 섹션이 아니다 — side module 이 아니거나 " +
                    "`-fPIC -shared` 로 빌드하지 않았다 (BUILD.md §14)"
            }
            // ② 본 파싱은 한 번. `dylink.0` 는 커스텀 파서가 등록된 [DylinkInfo.PARSER] 가
            //    **파싱된 [DylinkSection] 으로** 만들어 모듈에 담아 준다.
            val module = DylinkInfo.PARSER.parse { wasm.inputStream() }   // 인스턴스 parse 는 Supplier 를 받는다
            val dylink = DylinkInfo.from(module)
                ?: error("$name: dylink.0 섹션을 읽을 수 없다")
            require(dylink.tlsExports.isEmpty()) {
                "$name: thread-local 심볼을 쓰는 확장은 지원하지 않는다 (__tls_base 미초기화): " +
                    dylink.tlsExports.joinToString()
            }
            // GOT.mem / GOT.func — 명세상 "외부 심볼의 주소를 담는 **가변** i32 글로벌".
            //   GOT.func.<n> → `<n>` 의 **테이블 인덱스**  /  GOT.mem.<n> → `<n>` 의 **주소**
            // 가변이어야 하는 이유는 인스턴스화 **후에** 로더가 값을 채울 수 있어야 하기 때문이다
            // (자기 모듈의 심볼을 가리키는 GOT 는 인스턴스가 생기기 전에 풀 수 없다).
            val imp = module.importSection()
            val gotFunc = mutableListOf<String>()
            val gotMem = mutableListOf<String>()
            for (k in 0 until imp.importCount()) {
                val im = imp.getImport(k)
                when (im.module()) {
                    "GOT.func" -> gotFunc += im.name()
                    "GOT.mem" -> gotMem += im.name()
                }
            }

            val es = module.exportSection()
            val names = (0 until es.exportCount()).mapTo(LinkedHashSet()) { es.getExport(it).name() }
            return SideModule(
                name, module, dylink, names, names.firstOrNull { ENTRY.matches(it) },
                gotFunc.toList(), gotMem.toList(),
            )
        }
    }
}

/**
 * 런타임 안에서 side module 하나가 차지하는 **자리** — 딱 한 번 할당하고 모든 인스턴스가 공유한다.
 *
 * @property memoryBase `__memory_base`. [DylinkInfo.memoryAlign] 을 만족하도록 정렬 올림된 주소이고,
 *   **`memorySize` 만큼 0 으로 채워져 있다** (함정 7).
 * @property tableBase  `__table_base`. `[tableBase, tableBase + tableSize)` 는 side module 의 elem
 *   세그먼트가 채우고, [entrySlot] 은 그 바로 뒤의 여분 한 칸이다.
 */
internal class SideModuleSpace(
    val memoryBase: Int,
    val tableBase: Int,
    val tableSize: Int,
    /** `GOT.func.<n>` 심볼 → 그 함수 포인터가 놓일 테이블 슬롯. 공간과 함께 **한 번만** 정한다. */
    val gotFuncSlots: Map<String, Int> = emptyMap(),
) {
    /**
     * 진입점(`sqlite3_<x>_init`)을 심을 슬롯.
     *
     * elem 세그먼트에는 **주소가 취해진 함수만** 들어간다 — 진입점은 보통 그냥 export 라 빠져 있다.
     * 그래서 `tableSize + 1` 을 예약해 마지막 칸을 진입점 전용으로 쓴다.
     * `sqlite3_auto_extension` 에 넘길 함수 포인터가 바로 이 인덱스다.
     */
    val entrySlot: Int get() = tableBase + tableSize
}

/**
 * 로드 완료된 확장 — [SideModule] + [SideModuleSpace] + 인스턴스별 바인딩의 묶음.
 *
 * `sqlite3_auto_extension` 에 [SideModuleSpace.entrySlot] 을 등록했으므로, 이후 열리는 모든
 * 커넥션이 자동으로 초기화된다. 등록 상태는 sqlite 의 공유 WSD 메모리 + `STATIC_MAIN` 뮤텍스에
 * 있어 워커 전체에 한 번으로 유효하다.
 */
internal class LoadedSideModule(
    val image: SideModule,
    val space: SideModuleSpace,
    /** main 에 붙인 primary side 인스턴스 (데이터를 실제로 깐 인스턴스). */
    val primary: Instance,
)

/**
 * side module 을 하나의 wasm 인스턴스에 **바인딩**한다.
 *
 * 배선은 endive [Store] 로 한다 — 손으로 `HostFunction` 브리지를 만드는 것보다 정확하다:
 *  - export 타입을 `Instance.exportType` 에서 그대로 가져온다(타입 섹션 수동 조회 불필요)
 *  - `ImportFunction.exportAsImport` 가 **`sourceInstance`** 를 채운다 — endive 1.1.0 의
 *    교차 모듈 canonical 타입 매칭(#88/#90)이 쓰는 값이다
 *  - `env.__indirect_function_table` / `env.__stack_pointer` 가 **대상 인스턴스**의 export 에서
 *    자동으로 잡힌다 → child 에 바인딩하면 그 child 의 테이블·SP 가 자동 선택된다(불변식 8)
 *  - main 이 export 하지 않는 심볼은 **링크 시점에 실패**한다. 손수 배선은 없는 export 를 가리키는
 *    죽은 바인딩을 만들어 호출 시점까지 숨겼다 (실제로 `__wasi_init_tp` 로 겪음)
 *
 * `__stack_pointer` 는 **GlobalInstance 객체 자체**가 바인딩되므로, 아직 부트스트랩되지 않은 child
 * (SP 초기값이 모듈 기본값)에 바인딩해도 안전하다 — libc 가 나중에 그 global 에 실제 스택을 세팅하고,
 * side module 은 호출 시점의 값을 읽는다. 불변식 9("부트스트랩 이후에 붙는다")는 **값**이 아니라
 * **호출 시점**에 대한 요구다.
 */
internal object SideModuleBinder {

    /** 생성자 진입점 후보 — 모듈은 **최대 하나**만 export 한다 (앞의 것 우선). */
    private val CTOR_ENTRIES = listOf("_initialize", "__wasm_call_ctors")

    /**
     * @param primary 이 바인딩이 **최초**(= 데이터를 실제로 깔아야 하는) 인스턴스인가.
     *   - `true`  : `withStart(true)` 로 `__wasm_init_memory`(공유메모리 once-only 프로토콜)를 돌리고,
     *               `__wasm_apply_data_relocs` → `_initialize` 순으로 초기화한다.
     *   - `false` : child 바인딩. globals/elem/data 등록은 **하되**(elem 이 없으면 그 child 의 테이블에
     *               확장 함수 포인터가 안 깔린다) `withStart(false)` 로 `__wasm_init_memory` 는 돌리지
     *               않는다. 채택 툴체인의 data 세그먼트는 **passive** 라 등록만으로는 복사되지 않으므로
     *               정적 상태가 덮어써지지 않고(함정 6), 아직 SP 가 세팅되지 않은 child 에서 스택을 쓰는
     *               일도 없다. (non-threads 산출물은 data 가 active 라 이 성질이 깨진다 — 툴체인을
     *               sdk34 threads-PIC 으로 고정하는 이유다.)
     */
    fun bind(
        image: SideModule,
        space: SideModuleSpace,
        target: Instance,
        sharedMemory: run.endive.runtime.Memory,
        primary: Boolean,
        /** 바인딩 후 공유 메모리에 되돌려 놓을 host 모듈의 data 세그먼트 (아래 설명 참조). */
        hostDataSegments: Array<run.endive.wasm.types.DataSegment>?,
    ): Instance {
        fun konst(v: Int): GlobalInstance = GlobalInstance.builder()
            .valueLow(v.toLong()).valType(ValType.I32)
            .mutabilityType(MutabilityType.Const).build()

        // ── GOT 해소 (명세 "Imports" 절, toywasm libdyld 와 같은 구조) ─────────────────
        // 인스턴스화 **전에** 호스트에서 풀 수 있는 것은 풀고, 자기 모듈을 가리키는 것은 0 으로 두었다가
        // 인스턴스화 **후에 패치**한다. GOT 글로벌이 mutable 이어야 하는 이유가 정확히 이것이다.
        fun mutGlobal(v: Int): GlobalInstance = GlobalInstance.builder()
            .valueLow(v.toLong()).valType(ValType.I32)
            .mutabilityType(MutabilityType.Var).build()

        val gotFuncGlobals = LinkedHashMap<String, GlobalInstance>()
        val gotMemGlobals = LinkedHashMap<String, GlobalInstance>()
        val unresolvedFunc = mutableListOf<String>()
        val unresolvedMem = mutableListOf<String>()

        val hostModule = target.module()
        val hostExports = hostModule.exportSection()
        fun hostExportIndex(n: String, type: ExternalType): Int? {
            for (i in 0 until hostExports.exportCount()) {
                val e = hostExports.getExport(i)
                if (e.name() == n && e.exportType() == type) return e.index()
            }
            return null
        }

        for (n in image.gotFuncNames) {
            val slot = space.gotFuncSlots[n] ?: error("${image.name}: GOT.func 슬롯 미할당 ($n)")
            val hostIdx = hostExportIndex(n, ExternalType.FUNCTION)
            if (hostIdx != null) {
                // 호스트(main)의 함수 — funcIdx 는 같은 모듈의 모든 인스턴스에서 유효하고,
                // 인스턴스는 **이 호스트**여야 한다(호출이 그 호스트에서 실행되도록).
                target.table(0).setRef(slot, hostIdx, target)
            } else {
                unresolvedFunc += n            // 자기 모듈 심볼일 수 있다 → 인스턴스화 후 패치
            }
            gotFuncGlobals[n] = mutGlobal(slot)
        }
        for (n in image.gotMemNames) {
            val gi = hostExportIndex(n, ExternalType.GLOBAL)
            if (gi != null) {
                // main 은 non-PIC 이라 export 한 주소가 곧 절대 주소다 (memory_base = 0).
                gotMemGlobals[n] = mutGlobal(target.global(gi).value.toInt())
            } else {
                gotMemGlobals[n] = mutGlobal(0)
                unresolvedMem += n
            }
        }

        val store = Store()
            .register("env", target)
            // main 은 memory 를 **import** 하므로 register 로는 안 잡힌다 → 직접 넣는다.
            .addMemory(ImportMemory("env", "memory", sharedMemory))
            // ⚠️ 순서 주의: main 은 non-PIC 이라 __memory_base/__table_base 를 **값 0 으로 export** 한다.
            //   register 가 그걸 먼저 넣으므로 우리 base 로 **뒤에서 덮어써야** 한다 (addGlobal = put).
            .addGlobal(
                ImportGlobal("env", "__memory_base", konst(space.memoryBase)),
                ImportGlobal("env", "__table_base", konst(space.tableBase)),
            )
            .addGlobal(*gotFuncGlobals.map { (n, g) -> ImportGlobal("GOT.func", n, g) }.toTypedArray())
            .addGlobal(*gotMemGlobals.map { (n, g) -> ImportGlobal("GOT.mem", n, g) }.toTypedArray())

        // ⚠️ `withInitialize` 는 `_initialize` 만이 아니라 **globals·elem·data 세그먼트 초기화 전부**를
        //   가리킨다 (`if (initialize) initialize(start)`). 따라서 **항상 true** 여야 한다 —
        //   false 로 두면 elem 세그먼트가 안 깔려 확장의 함수 포인터 슬롯이 비고, data 도 안 붙는다.
        //   primary/child 차이는 **start 함수(`__wasm_init_memory`)를 돌리는지**로만 준다.
        //
        // `store.instantiate` 를 쓰면 만든 인스턴스의 export 가 store 에 **되등록**된다 —
        // 나중에 확장끼리 의존하는 경우(needed) 그 store 를 그대로 이어 쓸 수 있다.
        val side = store.instantiate(image.name) { imports ->
            Instance.builder(image.module)
                .withImportValues(imports)
                .withInitialize(true)
                .withStart(primary)
                .build()
        }

        // 인스턴스화 후에야 풀 수 있는 GOT — 자기 모듈의 심볼. 글로벌이 mutable 이라 지금 채운다.
        for (n in unresolvedFunc) {
            val idx = image.functionIndexOrNull(n)
                ?: error("${image.name}: GOT.func.$n 를 해소할 수 없다 (호스트에도 자기 모듈에도 없음)")
            target.table(0).setRef(space.gotFuncSlots.getValue(n), idx, side)
        }
        for (n in unresolvedMem) {
            val gi = image.globalIndexOrNull(n)
                ?: error("${image.name}: GOT.mem.$n 를 해소할 수 없다 (호스트에도 자기 모듈에도 없음)")
            // 명세: side module 이 export 한 주소는 **재배치 전** 값이라 memory_base 를 더해야 한다.
            gotMemGlobals.getValue(n).value = (side.global(gi).value.toInt() + space.memoryBase).toLong()
        }

        if (primary) {
            // 명세 순서: 인스턴스화(start) → __wasm_apply_data_relocs → 그 다음에야 다른 어떤 함수도.
            if ("__wasm_apply_data_relocs" in image.exportNames) {
                side.export("__wasm_apply_data_relocs").apply()
            }
            // 생성자 진입점은 **둘 중 하나**다 (toywasm libdyld 의 `ctor_funcs` 와 같은 순서):
            //   - wasi reactor 모델: crt1 이 주는 `_initialize` 가 `__wasm_call_ctors` 를 부른다.
            //     이 경우 `__wasm_call_ctors` 는 보통 export 되지 않는다.
            //   - 그 외: `-shared` 의 기본 진입점이라 wasm-ld 가 `__wasm_call_ctors` 를 export 한다.
            // 우리 산출물은 현재 전부 `_initialize` 지만, 다르게 빌드된 확장은 후자다 —
            // 폴백이 없으면 **생성자가 조용히 안 돌아** 전역 초기화가 빠진다.
            CTOR_ENTRIES.firstOrNull { it in image.exportNames }?.let { side.export(it).apply() }
        }

        // ⚠️ **공유 메모리의 data 세그먼트 표를 host 것으로 되돌린다.**
        //
        // endive 의 `Memory` 는 passive data 세그먼트 배열을 **가변 필드로** 들고 있고, 인스턴스화 때
        // `imports.memory(i).memory().initialize(this, dataSegments, i)` 가 그것을 **교체**한다.
        // side module 을 main 과 같은 `Memory` 에 붙이므로, 방금의 인스턴스화가 공유 표를 side 것
        // (예: 2개)으로 갈아치웠다. 그대로 두면 이후 main 모듈 코드가 자기 세그먼트를 `memory.init`
        // 할 때 터진다 — 실측: `ByteArrayMemory.initPassiveSegment: Index 2 out of bounds for length 2`
        // (워커 생성 경로에서 main 의 `__wasm_init_memory` 가 돌면서 발생).
        //
        // 복원이 **안전한** 이유: main wasm 은 공유메모리 빌드라 data 세그먼트가 **전부 passive** 이고
        // (실측 3개), passive 만 있으면 `initialize` 는 배열을 저장할 뿐 아무것도 적용하지 않는
        // 순수 setter 다. 따라서 main 의 정적 데이터가 리셋될 위험이 없다.
        // (`Memory` 위임 파사드로 표를 분리하는 방법도 시도했으나, Kotlin `by` 위임이 Java default
        //  메서드를 위임하지 않아 `atomicCmpxchgInt` 가 `ByteArrayMemory.lock()`(미지원) 경로로
        //  떨어졌다 — 85개 메서드를 손으로 전달해야 해서 기각.)
        hostDataSegments?.let { sharedMemory.initialize(target, it, 0) }
        return side
    }

    /**
     * 확장용 슬롯을 **처음** 예약한다 (main 기준). 반환값이 `__table_base` 가 된다.
     *
     * 주의: endive 의 `TableInstance.grow` 는 `table.limits().grow(size)` 로 **모듈의 `TableLimits`
     * 객체를 변형**한다. 그 `Table` 은 `WasmModule` 에 속하므로, 한 인스턴스에서 늘리면 **이후 만드는
     * 같은 모듈 인스턴스의 초기 테이블 크기까지 커진다**(실측: 런타임을 새로 만들어도 base 가
     * 782→786→788… 로 증가). 그래서 base 는 **여기서 한 번만** 정하고, 다른 인스턴스에는
     * [ensureCapacity] 로 "그 인덱스가 존재하는지"만 보장한다 — grow 반환값에 기대면 어긋난다.
     */
    fun reserveTable(target: Instance, dylink: DylinkInfo, gotFuncCount: Int = 0): Int {
        val slots = dylink.tableSize + 1 + gotFuncCount   // elem + 진입점 + GOT.func 심볼당 1
        val base = target.table(0).grow(slots, Value.REF_NULL_VALUE, target)
        check(base >= 0) {
            "테이블 증설 실패 — wasm 을 `-Wl,--growable-table` 로 빌드했는지 확인 (BUILD.md §14). " +
                "현재 크기=${target.table(0).size()}, 요청=$slots"
        }
        return base
    }

    /**
     * [host] 의 테이블이 `[base, base+slots)` 를 담을 수 있도록 **부족한 만큼만** 늘린다.
     * 이미 충분하면(위 limits 변형 때문에 흔하다) 아무것도 하지 않는다.
     */
    fun ensureCapacity(host: Instance, base: Int, dylink: DylinkInfo, gotFuncCount: Int = 0) {
        val need = base + dylink.tableSize + 1 + gotFuncCount
        val table = host.table(0)
        val short = need - table.size()
        if (short <= 0) return
        val got = table.grow(short, Value.REF_NULL_VALUE, host)
        check(got >= 0 && table.size() >= need) {
            "테이블 증설 실패 (need=$need, size=${table.size()}) — `-Wl,--growable-table` 확인"
        }
    }
}

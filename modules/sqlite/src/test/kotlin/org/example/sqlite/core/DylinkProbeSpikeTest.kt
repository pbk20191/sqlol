package org.example.sqlite.core

import com.example.wasm.JvmVfsModule
import run.endive.runtime.GlobalInstance
import run.endive.runtime.HostFunction
import run.endive.runtime.ImportFunction
import run.endive.runtime.ImportTable
import run.endive.runtime.TableInstance
import run.endive.wasm.types.Table
import run.endive.wasm.types.TableLimits
import run.endive.runtime.ImportGlobal
import run.endive.runtime.ImportMemory
import run.endive.runtime.ImportValues
import run.endive.runtime.Instance
import run.endive.wasm.Parser
import run.endive.wasm.types.MutabilityType
import run.endive.wasm.types.ValType
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 스파이크(버리는 코드) — dylink side module 을 런타임에 끼울 때의 **인스턴스 정합성** 검증.
 *
 * 배경: [JvmVfsRuntime.buildChild] 는 child 마다 **같은 모듈의 새 Instance** 를 만든다 —
 * 메모리는 공유지만 globals/테이블은 인스턴스별 사본이다. 정적 링크된 코드는 모든 인스턴스에
 * 동일하게 들어있어 이 사실이 드러나지 않지만, PIC side module 은 자기 스택이 없고
 * **호출자의 `__stack_pointer` 를 import 해서** 쓴다. 따라서 side module 인스턴스를 하나만
 * 두고 특정 인스턴스의 SP 에 묶으면, 다른 워커가 호출하는 순간 남의 스택을 밟는다.
 *
 * probe.wasm 은 실제 `-fPIC -shared` 산출물과 같은 import 3종(env.memory /
 * env.__memory_base / env.__stack_pointer)만 쓰는 손수 만든 side module 흉내다.
 */
class DylinkProbeSpikeTest {

    private val ITERS = 200_000
    private val SQLITE_ROW = 100L
    private val REF_NULL = run.endive.wasm.types.Value.REF_NULL_VALUE
    private val STACK = 64 * 1024

    private fun probeModule() =
        javaClass.getResourceAsStream("/probe.wasm").use { Parser.parse(it) }

    /**
     * [JvmVfsRuntime.buildChild] 와 같은 방식의 child 인스턴스.
     *
     * 주의: 실제 시스템에서 child 의 SP 는 pthread 부트스트랩(§9)이 그 스레드 스택으로
     * 세팅한다. 여기선 부트스트랩을 건너뛰므로 **직접 스택을 할당해 SP 를 세팅**한다 —
     * 안 하면 모든 child 가 모듈 초기값(=같은 주소)을 그대로 갖는다.
     */
    private fun newChild(rt: JvmVfsRuntime): Instance {
        val main = rt.main
        val w = Instance.builder(main.module())
            .withMachineFactory(JvmVfsModule::create)
            .withImportValues(
                ImportValues.builder()
                    .addFunction(*main.imports().functions())
                    .addMemory(ImportMemory("env", "memory", main.memory()))
                    .build()
            )
            .withStart(false).withInitialize(true).build()
        val stackTop = rt.exports.malloc(STACK) + STACK
        w.exports().global("__stack_pointer").setValue(stackTop.toLong())
        return w
    }

    /** 로더가 하는 일: side module 을 memory 공유 + base 주입 + **지정한 SP** 에 묶어 인스턴스화. */
    private fun loadProbe(main: Instance, memoryBase: Int, sp: GlobalInstance): Instance =
        Instance.builder(probeModule())
            .withImportValues(
                ImportValues.builder()
                    .addMemory(ImportMemory("env", "memory", main.memory()))
                    .addGlobal(
                        ImportGlobal(
                            "env", "__memory_base",
                            GlobalInstance.builder()
                                .valueLow(memoryBase.toLong()).valType(ValType.I32)
                                .mutabilityType(MutabilityType.Const).build()
                        )
                    )
                    .addGlobal(ImportGlobal("env", "__stack_pointer", sp))
                    .build()
            )
            .withStart(false).build()

    private fun touchConcurrently(probes: List<Instance>): List<Long> {
        val barrier = CyclicBarrier(probes.size)
        Executors.newFixedThreadPool(probes.size).use { pool ->
            val tasks = probes.mapIndexed { i, p ->
                Callable {
                    val f = p.export("probe_touch")
                    barrier.await()
                    f.apply((i + 1).toLong(), ITERS.toLong())[0]
                }
            }
            return pool.invokeAll(tasks).map { it.get() }
        }
    }

    /**
     * 본 검증: side module 을 **child 마다 1개**, 각자 그 child 의 SP 에 묶으면 동시 호출이 안전한가.
     */
    @Test
    fun `child 마다 인스턴스를 두면 스택 오염이 없다`() {
        JvmVfsRuntime().use { rt ->
            val base = rt.exports.malloc(64)
            val children = List(2) { newChild(rt) }
            val probes = children.map { loadProbe(rt.main, base, it.exports().global("__stack_pointer")) }

            assertEquals(base.toLong(), probes[0].export("probe_base").apply()[0], "__memory_base 주입 확인")
            assertNotEquals(
                probes[0].export("probe_sp").apply()[0], probes[1].export("probe_sp").apply()[0],
                "각 probe 가 서로 다른 child 의 SP 를 봐야 함",
            )

            val bad = touchConcurrently(probes)
            assertTrue(bad.all { it == 0L }, "child 별 SP 바인딩인데 스택 오염 발생: $bad")
        }
    }

    /**
     * 음성 대조군 ①: probe 인스턴스는 2개지만 **같은 SP** 에 묶으면?
     * 이게 깨져야 위 테스트가 실제로 무언가를 검증한 것이 된다.
     * (인스턴스를 2개로 나눈 건 대조군 ②의 교란요인을 빼기 위함 — SP 변수만 남긴다.)
     */
    @Test
    fun `SP 를 공유하면 스택이 오염된다`() {
        JvmVfsRuntime().use { rt ->
            val base = rt.exports.malloc(64)
            val sp = newChild(rt).exports().global("__stack_pointer")
            val probes = List(2) { loadProbe(rt.main, base, sp) }

            val bad = touchConcurrently(probes)
            println("[spike] SP 공유 시 오염 횟수 = $bad")
            assertTrue(bad.any { it > 0L }, "오염이 안 잡혔다 — 대조군이 무력하므로 본 검증도 무의미")
        }
    }

    /**
     * 음성 대조군 ②(별건 발견): **하나의 Instance 를 여러 스레드에서 동시 호출하면 안전하지 않다.**
     * endive 의 InterpreterMachine 은 `stack`/`callStack` 을 인스턴스 필드로 갖는다 —
     * SP 논의 이전에 인터프리터 자체 상태가 공유되어 깨진다.
     * → side module 을 "런타임당 1개"로 두는 설계는 애초에 불가능하다.
     *
     * 주의: 파손은 **타이밍 의존**이라 한 번의 시도로는 조용히 지나갈 수 있다 (실측함).
     * "가끔 통과"는 안전하다는 뜻이 아니라 **조용히 오염된다**는 뜻이므로, 여러 라운드를 돌려
     * 위험이 실재함을 보인다. 예외 또는 결과 오염 중 무엇이든 나오면 안전하지 않은 것.
     */
    @Test
    fun `하나의 Instance 를 동시 호출하는 것은 안전하지 않다`() {
        JvmVfsRuntime().use { rt ->
            val base = rt.exports.malloc(64)
            val one = loadProbe(rt.main, base, newChild(rt).exports().global("__stack_pointer"))

            val observed = mutableListOf<String>()
            repeat(20) {
                val r = runCatching { touchConcurrently(listOf(one, one)) }
                val ex = r.exceptionOrNull()
                when {
                    ex != null -> observed += "예외: ${(ex.cause ?: ex)::class.simpleName}"
                    r.getOrThrow().any { v -> v > 0L } -> observed += "오염: ${r.getOrThrow()}"
                }
            }
            println("[spike] 단일 Instance 동시 호출 20회 중 불안전 ${observed.size}회 — ${observed.take(3)}")
            assertTrue(observed.isNotEmpty(), "20회 모두 무사통과 — 이 발견은 재검토 필요")
        }
    }

    /**
     * 부트스트랩 없이 만든 child 들은 SP 초기값이 **같다**.
     * → 로더가 child 마다 인스턴스를 만들어도, SP 를 그 child 것으로 제대로 세팅해 주지 않으면
     *   아무 소용이 없다는 뜻. (실제 시스템에선 §9 pthread 부트스트랩이 이 일을 한다.)
     */
    @Test
    fun `부트스트랩 전 child 들은 SP 초기값이 같다`() {
        JvmVfsRuntime().use { rt ->
            val raw = List(2) {
                Instance.builder(rt.main.module())
                    .withMachineFactory(JvmVfsModule::create)
                    .withImportValues(
                        ImportValues.builder()
                            .addFunction(*rt.main.imports().functions())
                            .addMemory(ImportMemory("env", "memory", rt.main.memory()))
                            .build()
                    )
                    .withStart(false).withInitialize(true).build()
            }
            val sps = raw.map { it.exports().global("__stack_pointer").value }
            println("[spike] 부트스트랩 전 child SP = $sps")
            assertEquals(sps[0], sps[1])
        }
    }

    /**
     * 실물 검증: wasi-sdk 33 의 `-fPIC -shared` 산출물(= 진짜 dylink side module)을
     * endive 가 main 의 공유 메모리 위에 인스턴스화하는가.
     *
     * ext_stack.wasm 의 import: env.memory(initial=1, **non-shared 선언**) /
     * env.__indirect_function_table / env.__stack_pointer / env.__memory_base /
     * env.__table_base / env.sqlite3_* . main 은 이 심볼을 모두 export 한다.
     *
     * 테이블은 main 것(min=max=782, 증설 불가) 대신 별도 TableInstance 를 쓴다 —
     * 여기서 확인하려는 건 "인스턴스화 + data/elem 세그먼트 적용"이고,
     * 공유 테이블 연결은 main 을 `--growable-table` 로 재빌드한 뒤의 과제다.
     */
    @Test
    fun `실제 PIC side module 이 main 메모리 위에 인스턴스화된다`() {
        JvmVfsRuntime().use { rt ->
            val mod = javaClass.getResourceAsStream("/ext_stack.wasm").use { Parser.parse(it) }
            val base = rt.exports.malloc(4096)
            val stackTop = rt.exports.malloc(STACK) + STACK
            val sideTable = TableInstance(Table(ValType.FuncRef, TableLimits(64, 64)), 0)

            fun konst(v: Int) = GlobalInstance.builder()
                .valueLow(v.toLong()).valType(ValType.I32)
                .mutabilityType(MutabilityType.Const).build()

            val side = Instance.builder(mod)
                .withImportValues(
                    ImportValues.builder()
                        .addMemory(ImportMemory("env", "memory", rt.main.memory()))
                        .addTable(ImportTable("env", "__indirect_function_table", sideTable))
                        .addGlobal(
                            ImportGlobal("env", "__memory_base", konst(base)),
                            ImportGlobal("env", "__table_base", konst(0)),
                            ImportGlobal(
                                "env", "__stack_pointer",
                                GlobalInstance.builder()
                                    .valueLow(stackTop.toLong()).valType(ValType.I32)
                                    .mutabilityType(MutabilityType.Var).build()
                            ),
                        )
                        .addFunction(*mainFunctionImports(rt, mod))
                        .build()
                )
                .withStart(false).build()

            // 데이터 재배치가 있는 모듈만 이 export 를 갖는다 (이 확장은 rodata 만 있어 없음).
            val es = mod.exportSection()
            val exportNames = (0 until es.exportCount()).map { es.getExport(it).name() }
            if ("__wasm_apply_data_relocs" in exportNames) side.export("__wasm_apply_data_relocs").apply()

            val entry = side.export("sqlite3_probe_init")   // 로더가 sqlite3_auto_extension 에 넘길 진입점
            println("[spike] side module 인스턴스화 성공. exports=$exportNames, elem[0] ref=${sideTable.ref(0)}")
            assertTrue(sideTable.ref(0) != 0, "elem 세그먼트가 __table_base 기준으로 적용돼야 함")
            assertTrue(entry != null)
        }
    }

    /**
     * **end-to-end**: 확장을 main 의 진짜 테이블에 끼우고 SQL 로 호출한다.
     *
     * 로더 6단계 전부를 손으로 수행:
     *  ① dylink.0 (mem_size=12, table_size=1 — 이 스파이크는 하드코딩)
     *  ② malloc 으로 데이터 자리 확보 → __memory_base
     *  ③ main 테이블 증설 → __table_base   (`--growable-table` 재빌드가 전제)
     *  ④ base 주입 + SP 바인딩
     *  ⑤ env.sqlite3_* import → main export 연결
     *  ⑥ 진입점 호출로 확장 등록
     * 그 뒤 `SELECT length(vecish('abc'))` 가 128 을 내면, sqlite 가 공유 테이블 슬롯으로
     * call_indirect 해서 **side module 안의 함수**를 실행한 것이다.
     */
    @Test
    fun `확장을 main 테이블에 끼워 SQL 로 호출한다`() {
        JvmVfsRuntime().use { rt ->
            val mem = rt.main.memory()
            // 타입 인덱스를 main 과 맞춘 변종 (아래 주석 참조 — endive 가 인덱스로 비교하기 때문)
            val mod = javaClass.getResourceAsStream("/ext_aligned.wasm").use { Parser.parse(it) }

            val memBase = rt.exports.malloc(16)                       // ② dylink mem_size=12
            val table = rt.main.table(0)
            val tableBase = table.grow(1, REF_NULL, rt.main)          // ③ dylink table_size=1
            assertTrue(tableBase >= 0, "테이블 증설 실패 — --growable-table 재빌드가 안 된 wasm")
            println("[spike] 테이블 증설: size ${table.size()}, __table_base=$tableBase, __memory_base=$memBase")

            fun konst(v: Int) = GlobalInstance.builder()
                .valueLow(v.toLong()).valType(ValType.I32)
                .mutabilityType(MutabilityType.Const).build()

            val side = Instance.builder(mod)                          // ④⑤
                .withImportValues(
                    ImportValues.builder()
                        .addMemory(ImportMemory("env", "memory", mem))
                        .addTable(ImportTable("env", "__indirect_function_table", table))
                        .addGlobal(
                            ImportGlobal("env", "__memory_base", konst(memBase)),
                            ImportGlobal("env", "__table_base", konst(tableBase)),
                            ImportGlobal(
                                "env", "__stack_pointer",
                                rt.main.exports().global("__stack_pointer")
                            ),
                        )
                        .addFunction(*mainFunctionImports(rt, mod))
                        .build()
                )
                .withStart(false).build()

            fun call(name: String, vararg a: Long) = rt.main.export(name).apply(*a)[0]
            fun cstr(s: String): Int = rt.exports.malloc(s.length + 1).also { mem.writeCString(it, s) }

            val ppDb = rt.exports.malloc(4)
            assertEquals(0L, call("sqlite3_open", cstr(":memory:").toLong(), ppDb.toLong()))
            val db = mem.readI32(ppDb)

            assertEquals(0L, side.export("sqlite3_probe_init").apply(db, 0L, 0L)[0], "확장 등록 실패")  // ⑥

            val ppStmt = rt.exports.malloc(4)
            assertEquals(
                0L,
                call("sqlite3_prepare_v2", db, cstr("SELECT length(vecish('abc'))").toLong(), -1L, ppStmt.toLong(), 0L),
                "prepare 실패 — 확장 함수가 등록되지 않았다",
            )
            val stmt = mem.readI32(ppStmt)
            assertEquals(SQLITE_ROW, call("sqlite3_step", stmt))
            val len = call("sqlite3_column_int", stmt, 0L)
            println("[spike] SELECT length(vecish('abc')) = $len  ← side module 안에서 실행됨")
            assertEquals(128L, len, "float[32] blob = 128 바이트여야 함")

            call("sqlite3_finalize", stmt)
            call("sqlite3_close", db)
        }
    }

    /**
     * **핵심 제약(현행 endive)**: 공유 테이블을 통한 `call_indirect` 는 **모듈 경계를 못 넘는다.**
     *
     * `InterpreterMachine.verifyIndirectCallByTypeIdx` (및 AOT 의 같은 로직)가 함수 타입을
     * **타입 인덱스 숫자로** 비교한다 — 구조적 비교가 아니다. 인덱스는 모듈마다 자기 타입
     * 섹션 기준이라 교차 모듈에선 의미가 없다.
     *
     * 실측: `vecish` 는 `(i32,i32,i32)->nil`. main 에선 type[1], side module 에선 type[5].
     * 시그니처는 완전히 같은데 인덱스가 달라 "indirect call type mismatch" 로 트랩한다.
     * ext_aligned.wasm 은 타입 순서만 손으로 맞춘 변종이고, 그것만으로 위 테스트가 통과한다.
     *
     * → dylink 로더의 실제 블로커는 relocation 도 SP 도 아니라 **이것**이다.
     *   해소 경로: ⓐ endive 를 구조적 타입 비교로 고쳐 업스트림 기여, 또는
     *   ⓑ 로더가 `sqlite3_create_function` 등 등록 호출을 가로채 main 의 기존 콜백 슬롯으로
     *     치환하고 user_data 로 side 인스턴스에 라우팅(= 기존 §11.2 기계장치 재사용).
     */
    @Test
    fun `타입 인덱스가 어긋난 side module 은 교차 호출이 막힌다`() {
        JvmVfsRuntime().use { rt ->
            val mem = rt.main.memory()
            val mod = javaClass.getResourceAsStream("/ext_stack.wasm").use { Parser.parse(it) }
            val memBase = rt.exports.malloc(16)
            val table = rt.main.table(0)
            val tableBase = table.grow(1, REF_NULL, rt.main)

            fun konst(v: Int) = GlobalInstance.builder()
                .valueLow(v.toLong()).valType(ValType.I32)
                .mutabilityType(MutabilityType.Const).build()

            val side = Instance.builder(mod)
                .withImportValues(
                    ImportValues.builder()
                        .addMemory(ImportMemory("env", "memory", mem))
                        .addTable(ImportTable("env", "__indirect_function_table", table))
                        .addGlobal(
                            ImportGlobal("env", "__memory_base", konst(memBase)),
                            ImportGlobal("env", "__table_base", konst(tableBase)),
                            ImportGlobal("env", "__stack_pointer", rt.main.exports().global("__stack_pointer")),
                        )
                        .addFunction(*mainFunctionImports(rt, mod))
                        .build()
                )
                .withStart(false).build()

            fun call(name: String, vararg a: Long) = rt.main.export(name).apply(*a)[0]
            fun cstr(s: String): Int = rt.exports.malloc(s.length + 1).also { mem.writeCString(it, s) }

            val ppDb = rt.exports.malloc(4)
            check(call("sqlite3_open", cstr(":memory:").toLong(), ppDb.toLong()) == 0L)
            val db = mem.readI32(ppDb)
            check(side.export("sqlite3_probe_init").apply(db, 0L, 0L)[0] == 0L)

            val ppStmt = rt.exports.malloc(4)
            check(call("sqlite3_prepare_v2", db, cstr("SELECT vecish('abc')").toLong(), -1L, ppStmt.toLong(), 0L) == 0L)
            val stmt = mem.readI32(ppStmt)

            val ex = runCatching { call("sqlite3_step", stmt) }.exceptionOrNull()
            println("[spike] 타입 인덱스 불일치 시: ${ex?.message}")
            assertTrue(
                ex?.message?.contains("indirect call type mismatch") == true,
                "endive 가 구조적 타입 비교로 바뀌었다면 이 테스트를 지우고 ext_aligned 우회도 제거할 것 (현재: ${ex?.message})",
            )
            call("sqlite3_close", db)
        }
    }

    /**
     * **불변식 8 의 대가 (확인됨 — 함정 6)**: 확장 인스턴스를 child 마다 만들면
     * **data 세그먼트가 매 인스턴스화마다 재적용되어 확장의 정적 상태를 초기값으로 되돌린다.**
     *
     * 워커가 지연 생성되는 우리 구조에서는 조용한 데이터 손실이다 — 이미 돌고 있는 확장의 상태를
     * 새 워커가 붙는 순간 날린다. probe_data.wasm 은 초기값 42 를 갖고, 99 로 바꾼 뒤 두 번째
     * 인스턴스를 만들면 42 로 되돌아온다 (실측).
     *
     * → **로더 요구사항**: 첫 인스턴스만 원본 모듈로 로드(+`__wasm_apply_data_relocs`)하고,
     *   이후 child 인스턴스는 **data 섹션을 제거한 모듈 변종**으로 만들어야 한다. base 가 모든
     *   인스턴스에서 동일하므로 재적용 없이도 메모리 내용은 이미 올바르다.
     *   (대안인 "인스턴스화 전후로 데이터 영역 저장/복원"은 다른 워커가 동시에 도는 공유
     *    메모리에서 경합이라 기각.)
     *
     * 이 테스트는 endive 의 현 동작을 못박는 회귀 가드다 — 동작이 바뀌면 로더 요구사항도 바뀐다.
     */
    @Test
    fun `data 세그먼트는 인스턴스마다 재적용된다`() {
        JvmVfsRuntime().use { rt ->
            val mem = rt.main.memory()
            val mod = javaClass.getResourceAsStream("/probe_data.wasm").use { Parser.parse(it) }
            val base = rt.exports.malloc(16)

            fun load() = Instance.builder(mod)
                .withImportValues(
                    ImportValues.builder()
                        .addMemory(ImportMemory("env", "memory", mem))
                        .addGlobal(
                            ImportGlobal(
                                "env", "__memory_base",
                                GlobalInstance.builder().valueLow(base.toLong())
                                    .valType(ValType.I32).mutabilityType(MutabilityType.Const).build()
                            )
                        )
                        .build()
                )
                .withStart(false).build()

            val first = load()
            assertEquals(42L, first.export("read").apply()[0], "초기 data 세그먼트 적용")

            first.export("write").apply(99L)
            assertEquals(99L, mem.readI32(base), "공유 메모리에 99 기록됨")

            val second = load()                       // ← child 2 를 흉내: 같은 base 로 두 번째 인스턴스
            val after = mem.readI32(base)
            println("[spike] 두 번째 인스턴스화 후 값 = $after (42=재적용/상태 리셋, 99=보존)")
            assertEquals(
                42L, after,
                "재적용이 사라졌다면 로더의 'data 제거 변종' 요구사항도 함께 재검토할 것",
            )
            assertEquals(42L, second.export("read").apply()[0])
        }
    }

    /**
     * **확장 툴체인 계약**: 확장은 **wasi-sdk 34 의 `wasm32-wasip1-threads -fPIC -shared`** 로 빌드한다.
     *
     * 이 조합의 산출물은 `env.memory` 를 이미 **shared `[1, 65536]`** 로 선언하므로, host 메모리
     * (shared `initial=512, max=32767`)에 **패치 없이** 붙는다. 대비: sdk 33 은 threads+PIC 링크
     * 자체가 실패했고(sysroot libc 가 PIC 아님), non-threads 산출물은 memory 를 non-shared 로
     * 선언해 endive 가 거부했다(`incompatible import type ... host shared: true`).
     *
     * main 은 sdk 33 빌드 그대로다 — 확장과 main 은 `env.sqlite3_*`/memory/table 로만 만나므로
     * 툴체인이 같을 필요가 없다. 이 테스트가 그 **교차 SDK 호환**을 회귀로 감시한다.
     */
    @Test
    fun `확장은 sdk34 threads-PIC 로 빌드하면 메모리 패치 없이 붙는다`() {
        JvmVfsRuntime().use { rt ->
            val mod = javaClass.getResourceAsStream("/ext_thr34.wasm").use { Parser.parse(it) }
            val base = rt.exports.malloc(32)
            val table = rt.main.table(0)
            val tableBase = table.grow(1, REF_NULL, rt.main)

            fun konst(v: Int) = GlobalInstance.builder()
                .valueLow(v.toLong()).valType(ValType.I32)
                .mutabilityType(MutabilityType.Const).build()

            val r = runCatching {
                Instance.builder(mod)
                    .withImportValues(
                        ImportValues.builder()
                            .addMemory(ImportMemory("env", "memory", rt.main.memory()))
                            .addTable(ImportTable("env", "__indirect_function_table", table))
                            .addGlobal(
                                ImportGlobal("env", "__memory_base", konst(base)),
                                ImportGlobal("env", "__table_base", konst(tableBase)),
                                ImportGlobal("env", "__stack_pointer", rt.main.exports().global("__stack_pointer")),
                            )
                            .addFunction(*mainFunctionImports(rt, mod))
                            .build()
                    )
                    .withStart(false).build()
            }
            println("[spike] sdk34 threads-PIC 교차 SDK 인스턴스화 = " + (r.exceptionOrNull()?.message ?: "성공(패치 불필요)"))
            assertTrue(r.isSuccess, "메모리 import 거부: ${r.exceptionOrNull()?.message}")
        }
    }

    /**
     * **함정 6 재검토 (sdk34 threads-PIC)**: 이 툴체인의 산출물은 data 세그먼트가 **passive** 이고
     * `__wasm_init_memory` 를 start 함수로 갖는다 (공유메모리용 atomic once-only 프로토콜).
     * sdk33 non-threads 산출물의 **active** 세그먼트와 대비된다.
     *
     * 그렇다면 인스턴스마다 재적용되지 않을 것이다 — 즉 **함정 6 이 이 경로에선 소멸**하고
     * 로더의 "data 섹션 제거 변종"이 불필요해진다. 여기서 확정한다.
     *
     * 함께 확인: `mem_size`(16) > data 세그먼트(.data 4바이트) — 나머지는 **.bss** 다.
     * 명세(`docs/DynamicLinking.md`)가 로더에게 예약 영역의 **zero 초기화**를 요구한다.
     * malloc 은 0 을 보장하지 않으므로 로더는 명시적으로 0 을 채워야 한다.
     */
    @Test
    fun `sdk34 threads-PIC 은 data 를 인스턴스마다 재적용하지 않는다`() {
        JvmVfsRuntime().use { rt ->
            val mem = rt.main.memory()
            val mod = javaClass.getResourceAsStream("/pdata34.wasm").use { Parser.parse(it) }
            val base = rt.exports.malloc(16)
            mem.write(base, ByteArray(16))            // 로더가 해야 할 zero-init (malloc 은 0 을 보장 안 함)

            fun load() = Instance.builder(mod)
                .withImportValues(
                    ImportValues.builder()
                        .addMemory(ImportMemory("env", "memory", mem))
                        .addTable(ImportTable("env", "__indirect_function_table", rt.main.table(0)))
                        .addGlobal(
                            ImportGlobal(
                                "env", "__memory_base",
                                GlobalInstance.builder().valueLow(base.toLong())
                                    .valType(ValType.I32).mutabilityType(MutabilityType.Const).build()
                            ),
                            ImportGlobal(
                                "env", "__table_base",
                                GlobalInstance.builder().valueLow(0L)
                                    .valType(ValType.I32).mutabilityType(MutabilityType.Const).build()
                            ),
                            ImportGlobal("env", "__stack_pointer", rt.main.exports().global("__stack_pointer")),
                        )
                        .build()
                )
                .withStart(true).build()          // ← __wasm_init_memory 를 돌린다

            val first = load()
            assertEquals(42L, first.export("probe_read").apply()[0], ".data 초기값이 적용돼야 함")
            assertEquals(0L, first.export("probe_bss").apply()[0], ".bss 는 0 이어야 함")

            first.export("probe_write").apply(99L)
            val second = load()                    // ← child 2 를 흉내
            val after = second.export("probe_read").apply()[0]
            println("[spike] sdk34 threads-PIC 두 번째 인스턴스화 후 = $after (99=재적용 없음/함정6 소멸, 42=재적용)")
            assertEquals(99L, after, "passive+__wasm_init_memory 인데 재적용됐다 — data 제거 변종이 여전히 필요")
        }
    }

    /**
     * **zero-init 은 선택이 아니다.** `__wasm_init_memory` 의 once-only 플래그가 예약 영역 안에
     * 산다. 로더가 영역을 0 으로 채우지 않으면 쓰레기 값이 "이미 초기화됨"으로 읽혀
     * `.data` 가 **영영 적용되지 않는다**. 명세(`docs/DynamicLinking.md`)의
     * "reserve room ... and initialize it to zero" 요구가 여기에 걸린다.
     */
    @Test
    fun `zero-init 을 빠뜨리면 data 초기화가 통째로 실패한다`() {
        JvmVfsRuntime().use { rt ->
            val mem = rt.main.memory()
            val mod = javaClass.getResourceAsStream("/pdata34.wasm").use { Parser.parse(it) }
            val base = rt.exports.malloc(16)
            mem.write(base, ByteArray(16) { 0xFF.toByte() })   // ← 일부러 zero-init 생략

            val inst = Instance.builder(mod)
                .withImportValues(
                    ImportValues.builder()
                        .addMemory(ImportMemory("env", "memory", mem))
                        .addTable(ImportTable("env", "__indirect_function_table", rt.main.table(0)))
                        .addGlobal(
                            ImportGlobal(
                                "env", "__memory_base",
                                GlobalInstance.builder().valueLow(base.toLong())
                                    .valType(ValType.I32).mutabilityType(MutabilityType.Const).build()
                            ),
                            ImportGlobal(
                                "env", "__table_base",
                                GlobalInstance.builder().valueLow(0L)
                                    .valType(ValType.I32).mutabilityType(MutabilityType.Const).build()
                            ),
                            ImportGlobal("env", "__stack_pointer", rt.main.exports().global("__stack_pointer")),
                        )
                        .build()
                )
                .withStart(true).build()

            val v = inst.export("probe_read").apply()[0]
            println("[spike] zero-init 생략 시 .data 값 = $v (42 가 아니면 초기화 실패)")
            assertNotEquals(42L, v, "zero-init 없이도 초기화됐다 — 이 요구사항을 재검토할 것")
        }
    }

    /** side module 의 `env.<sqlite3_*>` import 를 main 의 같은 이름 export 로 잇는다 (로더가 할 일). */
    private fun mainFunctionImports(rt: JvmVfsRuntime, mod: run.endive.wasm.WasmModule): Array<ImportFunction> =
        mod.importSection().stream().toList()
            .filter { it.importType() == run.endive.wasm.types.ExternalType.FUNCTION }
            .map { imp ->
                val name = imp.name()
                val sig = mod.typeSection().getType((imp as run.endive.wasm.types.FunctionImport).typeIndex())
                HostFunction("env", name, sig.params(), sig.returns()) { _: Instance, a: LongArray ->
                    rt.main.export(name).apply(*a)
                } as ImportFunction
            }.toTypedArray()

    /** 정적 데이터는 __memory_base 를 통해 인스턴스 간 공유되어야 한다 (sqlite 가 포인터를 공유메모리에 보관). */
    @Test
    fun `정적 데이터는 인스턴스 간 공유된다`() {
        JvmVfsRuntime().use { rt ->
            val base = rt.exports.malloc(64)
            rt.main.memory().writeI32(base, 0)
            val children = List(2) { newChild(rt) }
            val probes = children.map { loadProbe(rt.main, base, it.exports().global("__stack_pointer")) }

            assertEquals(5L, probes[0].export("probe_data_add").apply(5L)[0])
            assertEquals(12L, probes[1].export("probe_data_add").apply(7L)[0], "다른 인스턴스가 같은 데이터를 봐야 함")
        }
    }
}

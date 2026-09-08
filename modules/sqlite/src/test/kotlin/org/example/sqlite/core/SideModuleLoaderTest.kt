package org.example.sqlite.core

import com.example.wasm.JvmVfsModule_ModuleExports
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * dylink 확장 로더 ([JvmVfsRuntime.loadExtension]) 검증.
 *
 * `ext_state.wasm` 은 초기화 체인 전체를 SQL 한 줄로 검사하도록 만든 확장이다:
 * `SELECT ext_state()` 가 **42** 를 내려면 아래가 전부 성립해야 한다.
 *  - `dylink.0` 파싱 → 메모리/테이블 예약
 *  - 예약 영역 **zero-init** — `.bss` 의 `bump` 가 0 이어야 42+0 (함정 7: 0 이 아니면
 *    `__wasm_init_memory` 의 once-only 플래그가 "초기화됨"으로 읽혀 `.data` 가 아예 안 깔린다)
 *  - `withStart(true)` → `__wasm_init_memory` 가 passive data 세그먼트 적용 → `.data` 의 `state`=42
 *  - 진입점 슬롯을 테이블에 심고 `sqlite3_auto_extension` 등록
 *  - sqlite 가 공유 테이블로 **교차 모듈 `call_indirect`** (endive 1.1.0 이 해소한 함정 5)
 *
 * 즉 42 라는 값 하나가 로더 6단계 전부의 통합 검사다.
 */
class SideModuleLoaderTest {

    private val SQLITE_ROW = 100

    private fun bytes(resource: String): ByteArray =
        javaClass.getResourceAsStream(resource).use { it!!.readBytes() }

    /** [exports] 로 `:memory:` 를 열고 스칼라 int 하나를 읽는다 (main/child 공용). */
    private fun scalarInt(rt: JvmVfsRuntime, exports: JvmVfsModule_ModuleExports, sql: String): Int {
        val pp = rt.malloc(4)
        check(exports.sqlite3Open(rt.cString(":memory:"), pp) == 0) { "open 실패" }
        val db = rt.mem.readInt(pp)
        val ppStmt = rt.malloc(4)
        val rc = exports.sqlite3PrepareV2(db, rt.cString(sql), -1, ppStmt, 0)
        check(rc == 0) {
            "prepare 실패 rc=$rc msg=${rt.mem.readCString(exports.sqlite3Errmsg(db))}"
        }
        val stmt = rt.mem.readInt(ppStmt)
        check(exports.sqlite3Step(stmt) == SQLITE_ROW) { "step 이 ROW 를 안 냈다" }
        val v = exports.sqlite3ColumnInt(stmt, 0)
        exports.sqlite3Finalize(stmt)
        exports.sqlite3CloseV2(db)
        rt.free(pp); rt.free(ppStmt)
        return v
    }

    @Test
    fun `확장을 로드하면 이후 커넥션이 자동으로 갖는다`() {
        JvmVfsRuntime().use { rt ->
            rt.loadExtension("ext_state", bytes("/ext_state.wasm"))
            // 커넥션은 로드 **이후** 에 연다 → sqlite3_auto_extension 경로를 지난다.
            assertEquals(42, scalarInt(rt, rt.exports, "SELECT ext_state()"))
        }
    }

    /**
     * 불변식 8 — 확장은 워커(child)마다 인스턴스를 갖고 그 child 의 `__stack_pointer` 에 묶인다.
     * 로드 **후** 생성된 워커는 [SpawnWorkerHandle.onChildCreated] 훅으로 팬아웃된다.
     */
    @Test
    fun `로드 후 생긴 워커도 확장을 갖는다`() {
        JvmVfsRuntime().use { rt ->
            rt.loadExtension("ext_state", bytes("/ext_state.wasm"))
            val child = rt.spawnPthread()
            try {
                assertEquals(42, scalarInt(rt, child.exports, "SELECT ext_state()"))
            } finally {
                rt.closeChild(child)
            }
        }
    }

    /**
     * 반대 순서 — 워커가 먼저 있고 그 뒤에 확장을 로드해도 붙어야 한다
     * (레지스트리가 살아 있는 child 목록에 팬아웃한다).
     */
    @Test
    fun `로드 전에 있던 워커에도 확장이 붙는다`() {
        JvmVfsRuntime().use { rt ->
            val child = rt.spawnPthread()
            try {
                rt.loadExtension("ext_state", bytes("/ext_state.wasm"))
                assertEquals(42, scalarInt(rt, child.exports, "SELECT ext_state()"))
            } finally {
                rt.closeChild(child)
            }
        }
    }

    /** 워커와 main 이 **같은 테이블 인덱스**를 봐야 한다 — 둘 다 성공하면 base 가 일치한 것. */
    @Test
    fun `main 과 워커가 같은 확장을 동시에 쓴다`() {
        JvmVfsRuntime().use { rt ->
            rt.loadExtension("ext_state", bytes("/ext_state.wasm"))
            val child = rt.spawnPthread()
            try {
                assertEquals(42, scalarInt(rt, rt.exports, "SELECT ext_state()"))
                assertEquals(42, scalarInt(rt, child.exports, "SELECT ext_state()"))
                assertEquals(42, scalarInt(rt, rt.exports, "SELECT ext_state()"))
            } finally {
                rt.closeChild(child)
            }
            assertTrue(rt.workerErrors.isEmpty(), "워커 오류: ${rt.workerErrors}")
        }
    }

    /**
     * child 의 호스트 import 가 **endive `Store` 경로**로 배선되는지 감시한다.
     *
     * `buildChild` 에는 부팅 미완 대비 폴백(종전 `imports().functions()` 복사)이 남아 있는데,
     * 그게 조용히 살아 있으면 Store 배선은 죽은 코드가 된다. 정상 부팅에서 폴백 횟수는 0 이어야 한다.
     */
    @Test
    fun `워커 import 는 Store 경로로 배선된다`() {
        JvmVfsRuntime().use { rt ->
            val child = rt.spawnPthread()
            try {
                // 워커가 실제로 동작하는지(= import 배선이 온전한지) 함께 확인
                assertEquals(1, scalarInt(rt, child.exports, "SELECT 1"))
            } finally {
                rt.closeChild(child)
            }
            assertEquals(
                0, rt.spawnHandleFallbacks(),
                "child import 가 폴백 경로로 배선됐다 — Store 배선이 쓰이지 않고 있다",
            )
        }
    }

    /**
     * **GOT 해소** — `GOT.func.<n>`(테이블 인덱스) / `GOT.mem.<n>`(주소)을 로더가 채우는지.
     *
     * `ext_got.wasm` 은 둘 다 쓴다 (`volatile` 로 주소를 탈출시켜야 `-O2` 가 접지 않는다):
     *  - `got_fn()`  → `GOT.func.sqlite3_libversion` 로 얻은 포인터를 **호출**해 버전 문자열
     *  - `got_mem()` → `GOT.mem.sqlite3_temp_directory` 주소를 정수로 (0 이 아니어야 한다)
     *
     * 이 모듈은 우리 자산 중 처음으로 **`__wasm_apply_data_relocs` 를 export** 한다 —
     * 데이터 재배치 경로도 여기서 처음 실제로 돈다.
     */
    @Test
    fun `GOT_func 와 GOT_mem 을 해소한다`() {
        JvmVfsRuntime().use { rt ->
            rt.loadExtension("ext_got", bytes("/ext_got.wasm"))
            val pp = rt.malloc(4)
            check(rt.exports.sqlite3Open(rt.cString(":memory:"), pp) == 0)
            val db = rt.mem.readInt(pp)

            // GOT.func: 포인터로 부른 sqlite3_libversion 이 main 의 버전과 같아야 한다
            val ppStmt = rt.malloc(4)
            check(rt.exports.sqlite3PrepareV2(db, rt.cString("SELECT got_fn()"), -1, ppStmt, 0) == 0) {
                "prepare 실패: ${rt.mem.readCString(rt.exports.sqlite3Errmsg(db))}"
            }
            var st = rt.mem.readInt(ppStmt)
            check(rt.exports.sqlite3Step(st) == SQLITE_ROW)
            val ver = rt.mem.readCString(rt.exports.sqlite3ColumnText(st, 0))
            rt.exports.sqlite3Finalize(st)
            println("[loader] GOT.func 로 부른 sqlite3_libversion() = $ver")
            assertEquals(rt.scalarText(db, "SELECT sqlite_version()"), ver, "GOT.func 해소 실패")

            // GOT.mem: sqlite3_temp_directory 의 주소가 0 이 아니어야 한다
            check(rt.exports.sqlite3PrepareV2(db, rt.cString("SELECT got_mem()"), -1, ppStmt, 0) == 0)
            st = rt.mem.readInt(ppStmt)
            check(rt.exports.sqlite3Step(st) == SQLITE_ROW)
            val addr = rt.exports.sqlite3ColumnInt(st, 0)
            rt.exports.sqlite3Finalize(st)
            println("[loader] GOT.mem 으로 얻은 sqlite3_temp_directory 주소 = $addr")
            assertTrue(addr != 0, "GOT.mem 이 0 이다 — 해소되지 않았다")

            rt.exports.sqlite3CloseV2(db)
        }
    }

    @Test
    fun `dylink 섹션이 없으면 거부한다`() {
        JvmVfsRuntime().use { rt ->
            // probe.wasm 은 손으로 쓴 wat — side module 이 아니다.
            val e = runCatching { rt.loadExtension("probe", bytes("/probe.wasm")) }.exceptionOrNull()
            assertTrue(
                e?.message?.contains("dylink.0") == true,
                "dylink.0 없음을 이유로 거부해야 함 (실제: ${e?.message})",
            )
        }
    }

    @Test
    fun `진입점이 없으면 거부한다`() {
        JvmVfsRuntime().use { rt ->
            // pdata34.wasm 은 진짜 side module 이지만 sqlite3_<x>_init 이 없다.
            val e = runCatching { rt.loadExtension("pdata34", bytes("/pdata34.wasm")) }.exceptionOrNull()
            assertTrue(
                e?.message?.contains("sqlite3_") == true,
                "진입점 부재를 이유로 거부해야 함 (실제: ${e?.message})",
            )
        }
    }
}

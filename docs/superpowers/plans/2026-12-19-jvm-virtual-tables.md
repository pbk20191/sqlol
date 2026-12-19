# JVM 가상 테이블 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Kotlin/Java 로 SQLite 가상 테이블을 구현할 수 있게 한다 — `sqlite3_module` 1:1 저수준 API + 테이블 값 함수·컬렉션 테이블 편의 API, 그리고 JDBC 진입점.

**Architecture:** SQLite → `helpers.c` C 트램펄린(`sqlite3_module` 구조체 2개) → GC 브리지 `gc_vt` → host import `host.vt` → Kotlin `VtabDispatch` → 사용자 객체. 모듈·테이블은 브리지 `$objs` 테이블의 "등록 함수" 슬롯(`gc_fn_put`/`gc_udf_destroy`), 커서는 일시 슬롯(`gc_obj_put`/`gc_obj_drop`). UDF 경로(§19)와 같은 모양.

**Tech Stack:** C (wasi-sdk-34 clang), WAT (wasm-tools), binaryen wasm-merge, endive 1.1.0 AOT, Kotlin (JDK 25 toolchain), JUnit 5 / kotlin.test.

**Spec:** `docs/superpowers/specs/2026-12-19-jvm-virtual-tables-design.md`

## Global Constraints

- 예외가 wasm 프레임을 관통하지 않는다: 모든 `host.vt` 진입은 try/catch → rc 반환 (`VirtualMachineError` 만 재던짐).
- 불변식 4: `jvm_vtab`/`jvm_vcursor`/`zErrMsg`/`*pzErr`/`idxStr` 은 `sqlite3_malloc`/`sqlite3_mprintf`/`sqlite3_free` 로만. libc malloc 금지 (Kotlin 스크래치 문자열은 기존처럼 `x.malloc`/`x.free` 로 잡고 C 헬퍼가 mprintf 로 복사).
- `--export-all` + 기존 링크 플래그 유지 (build.sh 그대로). 두 빌드(threads, `-DSQLOL_SINGLE_THREAD`) 모두 같은 helpers.c.
- `sqlite3_index_info` 오프셋 (wasm32): nConstraint@0, aConstraint@4, nOrderBy@8, aOrderBy@12, aConstraintUsage@16, idxNum@20, idxStr@24, needToFreeIdxStr@28, orderByConsumed@32, estimatedCost@40(f64), estimatedRows@48(i64), idxFlags@56, colUsed@64(u64). constraint 12B {iColumn@0, op@4, usable@5}, orderby 8B {iColumn@0, desc@4}, usage 8B {argvIndex@0, omit@4}. `jvm_vtab.h`@12, `jvm_vcursor.h`@4. 전부 C `_Static_assert`.
- 등록은 커넥션별. 콜백 안에서 같은 커넥션으로 SQL 실행은 미지원 (문서화).
- 툴체인: `WASI_SDK=$HOME/Downloads/wasi-sdk-34.0-arm64-macos`, `brew install binaryen wasm-tools`. 기준선이 깨지면 wasi-sdk-33 을 받아 쓴다.

## Review Focus

1. 가상 테이블 메서드(특히 `eof`/`column`/`filter`)가 던짐 → 그 문장만 SQL 오류, 같은 커넥션은 계속 사용 가능. (Task 2 테스트)
2. 쓰기 컬렉션에 다중 행 문장이 중간에 실패 → 컬렉션이 문장 전 상태 그대로. (Task 6 테스트)
3. 문장을 끝까지 step 하지 않고 finalize/reset (`LIMIT 1`, forEachRow 중단) → 커서 닫힘, `liveObjects` 기준선 복귀. (Task 2 테스트)
4. 테이블이 살아 있는 채로 커넥션 close / `dropModule` → 테이블·모듈 슬롯 해제, `liveFunctions` 기준선 복귀. (Task 2 테스트)
5. 같은 가상 테이블 셀프 조인 (커서 2개 동시) → 서로 독립 순회. (Task 2 테스트)

## host.vt op 번호 (C·Kotlin 공유 — 바꾸지 말 것)

| op | 이름 | obj | a | b | c | d | e | 반환 |
|---|---|---|---|---|---|---|---|---|
| 1 | CREATE | module | db | argc | argv | &vtab.h (out) | pzErr | rc |
| 2 | CONNECT | module | (같음) | | | | | rc |
| 3 | BEST_INDEX | table | vtab | info | | | | rc |
| 4 | DISCONNECT | table | vtab | | | | | rc |
| 5 | DESTROY | table | vtab | | | | | rc |
| 6 | OPEN | table | vtab | &cursor.h (out) | | | | rc |
| 7 | CLOSE | cursor | cur | | | | | rc |
| 8 | FILTER | cursor | cur | idxNum | idxStr | argc | argv | rc |
| 9 | NEXT | cursor | cur | | | | | rc |
| 10 | EOF | cursor | cur | | | | | 0/1 |
| 11 | COLUMN | cursor | cur | ctx | i | | | rc |
| 12 | ROWID | cursor | cur | pRowid | | | | rc |
| 13 | UPDATE | table | vtab | argc | argv | pRowid | | rc |
| 14–17 | BEGIN/SYNC/COMMIT/ROLLBACK | table | vtab | | | | | rc |
| 18 | RENAME | table | vtab | zNew | | | | rc |
| 19–21 | SAVEPOINT/RELEASE/ROLLBACK_TO | table | vtab | n | | | | rc |

DISCONNECT/DESTROY 는 Kotlin 이 테이블 슬롯을 `gc_udf_destroy(h)` 로, CLOSE 는 커서 슬롯을 `gc_obj_drop(h)` 로 해제한 뒤 반환하고, C 가 구조체를 `sqlite3_free` 한다. 커서 오류는 `mem.readInt(cur)`(= pVtab) 로 vtab 을 얻어 `jvm_vt_set_error` 에 쓴다.

---

### Task 0: 툴체인 + 기준선 재빌드

**Files:** Modify: `modules/sqlite/chicory-aot/sqlite3-jvm.wasm`, `sqlite3-jvm-st.wasm` (재생성), `modules/sqlite/BUILD.md` (툴체인 기록 한 줄)

- [ ] **Step 1:** `brew install binaryen wasm-tools`; `wasm-merge --version` (≥ 130), `wasm-tools --version` 확인.
- [ ] **Step 2:** 소스 변경 없이 `WASI_SDK=$HOME/Downloads/wasi-sdk-34.0-arm64-macos ./modules/sqlite/wasm-lib/build.sh` → 두 wasm 갱신, validate 통과.
- [ ] **Step 3:** `./gradlew :modules:sqlite:test` (기대: 104 중 실패 0) 와 `-Dsqlol.memoryMode=PER_CONNECTION_NO_THREADS --rerun-tasks`, `./gradlew :modules:sqlite-jdbc:test` (471 중 실패 0).
- [ ] **Step 4:** 실패하면 wasi-sdk-33 을 받아 `$HOME/Downloads/wasi-sdk-33.0-arm64-macos` 로 Step 2–3 반복.
- [ ] **Step 5:** BUILD.md §30 "툴체인" 줄 추가, 커밋 `빌드: wasi-sdk-34 + binaryen <ver> 로 재빌드 (기능 변화 없음)`.

### Task 1: C 트램펄린 + 브리지 `gc_vt` + host.vt 배선 (빈 디스패처)

**Files:**
- Modify: `modules/sqlite/wasm-lib/helpers.c` (가상 테이블 절 추가)
- Modify: `modules/sqlite/wasm-lib/gc-bridge/sqlite_gc_bridge.wat` (import `host.vt`, export `gc_vt`)
- Modify: `modules/sqlite/src/main/kotlin/org/example/sqlite/core/JvmVfsRuntime.kt` (host.vt 등록 — `udfHost` 옆, 같은 `applyWithRefs` 형태; 위 표의 op 로 `VtabDispatch.dispatch` 호출)
- Create: `modules/sqlite/src/main/kotlin/org/example/sqlite/core/VtabDispatch.kt` (이 태스크에선 모든 op → SQLITE_ERROR 반환)
- Test: `modules/sqlite/src/test/kotlin/org/example/sqlite/core/VirtualTableTest.kt`

**Interfaces:**
- Produces (C exports): `int jvm_vt_module(int eponymousOnly)` (sqlite3_module* 주소), `void jvm_vt_set_error(sqlite3_vtab*, const char*)`, `void jvm_set_errmsg(char**, const char*)`, `void jvm_index_set_idxstr(sqlite3_index_info*, const char*)`, `int jvm_vtab_config(sqlite3*, int op, int arg)`.
- Produces (WAT): `(func (export "gc_vt") (param i32 i32 i32 i32 i32 i32 i32) (result i32))` = (op, h, a, b, c, d, e); import `(import "host" "vt" (func (param externref externref i32 i32 i32 i32 i32 i32) (result i32)))`.
- Produces (Kotlin): `internal object VtabDispatch { fun dispatch(env: CallbackEnv, obj: Any?, op: Int, a: Int, b: Int, c: Int, d: Int, e: Int): Int }`; `CallbackEnv` 에 `internal val exports` / `internal val memory` 접근자.

- [ ] **Step 1: failing test** — `VirtualTableTest.\`C 모듈 구조체가 export 된다\``: 커넥션 하나 열고 워커 안에서 `x.jvmVtModule(0) != 0 && x.jvmVtModule(1) != 0 && x.jvmVtModule(0) != x.jvmVtModule(1)` (테스트 접근은 기존 테스트가 Session/exports 에 닿는 방식을 따른다).
- [ ] **Step 2:** 실행 → 컴파일 실패 (`jvmVtModule` 없음).
- [ ] **Step 3:** helpers.c: `jvm_vtab`/`jvm_vcursor` 구조체, 21개 트램펄린(op 표대로 `gc_vt` 호출 — CREATE/CONNECT/OPEN 은 C 가 먼저 `sqlite3_malloc`+0 초기화하고 rc≠OK 면 free; DISCONNECT/DESTROY/CLOSE 는 gc_vt 후 free), `iVersion=2` 모듈 2개(eponymous 전용은 `xCreate=0`), 헬퍼 5개, 오프셋 `_Static_assert` 전부. WAT: `gc_vt` 는 `gc_udf_call` 처럼 `$env` 지연 초기화 후 `host_vt(env, obj_get(h), op, a..e)`. Kotlin: host.vt 등록, VtabDispatch 스텁.
- [ ] **Step 4:** build.sh 재실행 → gradle 테스트: 새 테스트 PASS, `:modules:sqlite:test` 전체 실패 0.
- [ ] **Step 5:** 커밋 `가상 테이블 1/7: C 트램펄린 + gc_vt + host.vt 배선`.

### Task 2: 저수준 API — 읽기 경로 + 기본 계획

**Files:**
- Create: `modules/sqlite/src/main/kotlin/org/example/sqlite/core/VirtualTables.kt` (공개 타입)
- Modify: `VtabDispatch.kt` (op 1–12), `SqliteWorker.kt` (Session: `createModule`/`dropModule`), `SqliteDataSource.kt` (`SqliteConnection.createModule`/`dropModule`), `WorkerDbPort.kt` (`createModule`/`dropModule` — JDBC 용), `GcBridge.kt` (`fnPut(Any)` 일반화 또는 `modPut`)
- Test: `VirtualTableTest.kt`

**Interfaces:**
- Produces (spec §5.3 그대로): `VirtualTableModule { create(ctx, args); connect(ctx, args) }`, `VirtualTable { schema; bestIndex(info); open(); disconnect(); destroy(); update(op); begin/sync/commit/rollback; savepoint/release/rollbackTo(n); rename(newName) }`, `VirtualCursor { filter(idxNum, idxStr, args: FilterArgs); next(); eof; column(i, ctx: ColumnContext): Any?; rowid; close() }`, `VtabArgs(moduleName, databaseName, tableName, arguments: List<String>)`, `VtabContext`, `IndexInfo`, `Constraint`, `ConstraintOp`, `OrderTerm`, `FilterArgs`, `ColumnContext`, `VtabException(rc: Int, message: String)`, `VtabConstraintException()`.
- Produces: `SqliteConnection.createModule(name: String, module: VirtualTableModule, eponymousOnly: Boolean = false)`, `SqliteConnection.dropModule(name: String)`; `WorkerDbPort.createModule(name, module, eponymousOnly): Int`, `WorkerDbPort.dropModule(name): Int`.
- 이 태스크의 IndexInfo 범위: constraints(column/op/usable), orderBy, columnsUsed, `use(argvIndex, omit)`, idxNum, idxStr, orderByConsumed, estimatedCost, estimatedRows, uniqueScan, `VtabConstraintException`. (IN/rhs/collation/distinct 는 Task 4.)

- [ ] **Step 1: failing tests** (테스트 모듈 `SeriesModule` = 1..n 정수, `n` 은 `USING series(100)` 인자, `value = ?` EQ 푸시다운 + `ORDER BY value` consumed):
  - `CREATE VIRTUAL TABLE s USING series(100)` → `SELECT count(*), sum(value) FROM s` = (100, 5050).
  - `SELECT value FROM s WHERE value = 42` = [42] 그리고 filter 호출 시 받은 인자 = [42] (테이블이 기록), `EXPLAIN QUERY PLAN` 결과에 `VIRTUAL TABLE INDEX 1:` 포함.
  - `SELECT value FROM s ORDER BY value LIMIT 3` = [1,2,3], plan 에 `USE TEMP B-TREE FOR ORDER BY` 없음.
  - 셀프 조인: `SELECT count(*) FROM s a JOIN s b ON a.value = b.value` = 100 (Review Focus 5).
  - 예외: `column` 이 value=7 에서 던지는 모듈 → `SELECT * FROM s` 가 메시지에 그 예외 메시지를 담은 SQL 오류, 직후 `SELECT 1` 정상 (Review Focus 1). `filter`/`eof` 도 각각.
  - 누수: 기준선 `liveObjects()`/`liveFunctions()` 기록 → `query("SELECT value FROM s LIMIT 1")`, `forEachRow` 중단 → 기준선 복귀 (Review Focus 3). `DROP TABLE s` → 테이블 슬롯 해제; 테이블 2개 열린 채 `dropModule`+close → `liveFunctions` 기준선 (Review Focus 4).
  - xConnect 오류: `schema` 가 잘못된 SQL → `CREATE VIRTUAL TABLE` 이 그 메시지로 실패.
  - 등록 안 된 커넥션에서 스키마의 테이블 사용 → "no such module: series".
- [ ] **Step 2:** 실행 → 컴파일 실패.
- [ ] **Step 3:** 구현. VtabDispatch: CREATE/CONNECT 에서 argv 문자열 읽기(`mem.cstr`), `module.create/connect` → `sqlite3_declare_vtab(db, schema)` (rc≠OK 면 `sqlite3_errmsg(db)` 를 `*pzErr` 로) → `gc_fn_put(table)` 을 `d` 주소에 기록. 모든 op 를 try/catch: `VtabException` → 그 rc, `VtabConstraintException` → SQLITE_CONSTRAINT(19, 메시지 없이), 그 외 → SQLITE_ERROR(1); 메시지는 CREATE/CONNECT 면 `jvm_set_errmsg(pzErr)`, 아니면 `jvm_vt_set_error(vtab)`. COLUMN 반환값은 `env.result(ctx, v)`. FILTER 인자는 `gc.args(argc, argv)`. ROWID 는 `mem.writeLong(pRowid, rowid)`. IndexInfo 는 BEST_INDEX 동안 info 포인터 위의 뷰 (spec 오프셋).
- [ ] **Step 4:** `./gradlew :modules:sqlite:test --tests 'org.example.sqlite.core.VirtualTableTest'` PASS, 전체 실패 0.
- [ ] **Step 5:** 커밋 `가상 테이블 2/7: 저수준 API 읽기 경로`.

### Task 3: 쓰기·트랜잭션·이름 변경·설정

**Files:** Modify: `VirtualTables.kt` (`VtabUpdate` sealed: `Insert(key: Any?, values: List<Any?>)`, `Update(oldKey: Any?, newKey: Any?, values: List<Any?>)`, `Delete(key: Any?)`, `object Unchanged`; `VtabContext.config(VtabConfig)`, `VtabContext.onConflict(): ConflictMode`; `ColumnContext.noChange`), `VtabDispatch.kt` (op 13–21). Test: `VirtualTableWriteTest.kt`

- [ ] **Step 1: failing tests** (테스트 모듈 = `MutableMap<Long, Pair<String, Long>>` 에 쓰는 단순 테이블, 호출된 훅을 리스트에 기록):
  - INSERT 2행(rowid 지정 1, 미지정 1 → 반환 rowid 사용) / UPDATE / DELETE → 맵 내용과 `SELECT` 결과 일치, `last_insert_rowid()` = 반환 rowid.
  - `BEGIN; INSERT; COMMIT` → 훅 순서 `[begin, sync, commit]`; `BEGIN; INSERT; ROLLBACK` → `[begin, rollback]`; `SAVEPOINT a; …; ROLLBACK TO a; RELEASE a` → `savepoint(n)`/`rollbackTo(n)`/`release(n)` 호출.
  - `ALTER TABLE t RENAME TO u` → `rename("u")` 호출 후 `SELECT * FROM u` 동작; rename 이 던지면 ALTER 실패.
  - `UPDATE t SET a = 'x'` (b 안 바꿈) → `Update.values[1] === VtabUpdate.Unchanged` 그리고 그 동안 `column(1, ctx)` 에서 `ctx.noChange == true` (`config(VtabConfig.CONSTRAINT_SUPPORT)` 필요).
  - `INSERT OR REPLACE` → `ctx.onConflict() == ConflictMode.REPLACE`.
  - WITHOUT ROWID: schema `CREATE TABLE x(k TEXT PRIMARY KEY, v) WITHOUT ROWID` → INSERT/UPDATE/DELETE 의 key 가 `String`.
  - 읽기 전용 기본: `update` 미구현 테이블에 INSERT → "read-only virtual table".
- [ ] **Step 2:** 실행 → 실패.
- [ ] **Step 3:** 구현. UPDATE: argc==1 → Delete(argv[0]); argv[0] NULL → Insert(argv[1], argv[2..]); 아니면 Update(argv[0], argv[1], argv[2..]). 값 디코드는 `gc.args` + `sqlite3_value_nochange` 로 Unchanged 치환. Insert 반환 rowid → `pRowid`. config 는 `jvm_vtab_config`, onConflict 는 `sqlite3_vtab_on_conflict(db)` (db 는 CREATE/CONNECT 의 a — VtabContext 가 보관).
- [ ] **Step 4:** 테스트 PASS, 전체 실패 0.
- [ ] **Step 5:** 커밋 `가상 테이블 3/7: 쓰기·트랜잭션·rename·config`.

### Task 4: 고급 계획 입력 — IN, rhs, collation, distinct, LIMIT/OFFSET

**Files:** Modify: `VirtualTables.kt` (`Constraint.collation: String?`, `Constraint.rhsValue: Any?`, `Constraint.useAsInList(): Boolean`, `IndexInfo.distinct: Distinct`, `FilterArgs.inValues(i): List<Any?>`), `VtabDispatch.kt`. Test: `VirtualTableTest.kt` (추가)

- [ ] **Step 1: failing tests** (SeriesModule 확장):
  - `WHERE value IN (3, 5, 7)` + `useAsInList()` → filter 1회, `inValues(0) == [3,5,7]`, 결과 [3,5,7].
  - `WHERE value = 10` 에서 bestIndex 의 `rhsValue == 10L`.
  - `WHERE value = 5 COLLATE NOCASE` (텍스트 컬럼 모듈) → `collation == "NOCASE"`.
  - `SELECT DISTINCT value …` → `distinct != Distinct.NONE`.
  - `LIMIT 5 OFFSET 2` → 제약 목록에 `ConstraintOp.LIMIT`/`OFFSET` 이 있고, 사용하면 filter 인자로 5, 2.
- [ ] **Step 2:** 실행 → 실패.
- [ ] **Step 3:** 구현 (`sqlite3_vtab_in/in_first/in_next/rhs_value/collation/distinct` — 출력 값 포인터는 스크래치 4바이트 `x.malloc`).
- [ ] **Step 4:** PASS, 전체 실패 0.
- [ ] **Step 5:** 커밋 `가상 테이블 4/7: IN·rhs·collation·distinct·LIMIT/OFFSET`.

### Task 5: 테이블 값 함수

**Files:** Create: `modules/sqlite/src/main/kotlin/org/example/sqlite/core/TableFunctions.kt`. Modify: `SqliteDataSource.kt`. Test: `TableFunctionTest.kt`

**Interfaces:**
- Produces: `data class TableParam(val name: String, val default: Any? = NoDefault)` (`object NoDefault`), `fun interface SqlTableFunction { fun rows(args: SqliteArgs): Iterable<Array<Any?>> }`, `SqliteConnection.createTableFunction(name: String, columns: List<String>, params: List<TableParam>, fn: SqlTableFunction)` (eponymous 전용 모듈).

- [ ] **Step 1: failing tests:**
  - `range(start, stop, step=1)`: `SELECT sum(value) FROM range(1, 100)` = 5050; `range(0, 10, 5)` = [0,5,10].
  - 조인 인자: `CREATE TABLE t(a,b); INSERT (1,3),(10,12)` → `SELECT a, value FROM t, range(t.a, t.b)` 6행.
  - 히든 컬럼 조회: `SELECT start, stop FROM range(2, 4) LIMIT 1` = (2, 4).
  - 필수 인자 누락: `SELECT * FROM range(1)` (stop 없음) → 메시지에 `range` 와 `stop` 포함.
  - 람다 예외 → SQL 오류, 커넥션 계속 사용 가능.
- [ ] **Step 2:** 실행 → 실패.
- [ ] **Step 3:** 구현 (spec §5.4(a)). 필수 인자 누락 메시지는 SQLite 의 "no query solution" 을 그대로 두지 말고, bestIndex 가 마지막 거절 사유를 테이블에 기록 → 다음 문장 준비 실패 시 `createTableFunction` 래퍼가 아니라 **filter 단계**에서 판정할 수 없으므로: 누락 파라미터가 있으면 거절(SQLITE_CONSTRAINT) 대신 큰 `estimatedCost`(1e300) 로 계획을 받아 두고 filter 에서 `VtabException(SQLITE_ERROR, "range: missing argument 'stop'")` 을 던진다.
- [ ] **Step 4:** PASS, 전체 실패 0.
- [ ] **Step 5:** 커밋 `가상 테이블 5/7: 테이블 값 함수`.

### Task 6: 컬렉션 테이블 (읽기 전용 + 트랜잭션 쓰기)

**Files:** Create: `modules/sqlite/src/main/kotlin/org/example/sqlite/core/CollectionTables.kt`. Modify: `SqliteDataSource.kt`. Test: `CollectionTableTest.kt`

**Interfaces:**
- Produces: `class TableColumn<T>(val name: String, val type: String = "", val get: (T) -> Any?)`, `fun <T> column(name: String, type: String = "", get: (T) -> Any?): TableColumn<T>`, `SqliteConnection.createCollectionTable(name: String, source: Iterable<T>, columns: List<TableColumn<T>>)`, `SqliteConnection.createCollectionTable(name: String, map: MutableMap<Long, T>, columns: List<TableColumn<T>>, toEntity: (List<Any?>) -> T)` (둘 다 eponymous).

- [ ] **Step 1: failing tests:**
  - 읽기: `data class P(name, age)` 리스트 → `SELECT name FROM people WHERE age > 30 ORDER BY name`; 리스트에 원소 추가 후 같은 쿼리 → 새 원소 보임 (라이브).
  - 실제 테이블과 JOIN.
  - 쓰기: INSERT(rowid 없음 → max+1) / UPDATE / DELETE 가 맵에 반영; `WHERE rowid = 3` 은 bestIndex 에서 EQ+uniqueScan 사용.
  - 트랜잭션: `BEGIN; INSERT…; ROLLBACK` → 맵 원상태. `SAVEPOINT s; DELETE…; ROLLBACK TO s; RELEASE s` → 원상태.
  - 문장 실패 (Review Focus 2): `toEntity` 가 세 번째 행에서 던지는 `INSERT INTO kv SELECT … FROM range(1, 5)` → 맵이 문장 전 상태.
- [ ] **Step 2:** 실행 → 실패.
- [ ] **Step 3:** 구현 (spec §5.4(b)): 되돌리기 로그 = (key, 이전 값 또는 "없었음") 스택 + 세이브포인트 n → 로그 길이 표; ROLLBACK_TO(n) 은 그 길이까지 되감기, COMMIT/ROLLBACK 은 비우기/전부 되감기. SQLite 가 문장 단위 세이브포인트로 xSavepoint/xRollbackTo 를 부르는지 테스트로 확인 — 부르지 않으면 xUpdate 시작 시 `sqlite3_vtab_config(SQLITE_VTAB_CONSTRAINT_SUPPORT)` 를 켜고 재확인, 그래도 아니면 멈추고 보고.
- [ ] **Step 4:** PASS, 전체 실패 0.
- [ ] **Step 5:** 커밋 `가상 테이블 6/7: 컬렉션 테이블`.

### Task 7: 모드·동시성·성능·문서 + JDBC

**Files:**
- Test: `VirtualTableModesTest.kt` (SHARED/PER_CONNECTION/PER_CONNECTION_NO_THREADS 각각 Task 2·5·6 대표 시나리오, 커넥션 6개 동시 `range`/컬렉션 조회)
- Test: `VirtualTableBenchTest.kt` (`-Dsqlol.bench=true`: `SELECT sum(value) FROM range(1, 1000000)` vs 재귀 CTE, 행당 ns 출력)
- Modify: `modules/sqlite/BUILD.md` (§30: 구조·op 표·측정·남은 것 = xFindFunction/xShadowName/xIntegrity·콜백 안 SQL)
- Modify: `modules/sqlite-jdbc/build.gradle.kts` (`implementation(project(":modules:sqlite"))` → `api(...)` — JDBC 사용자가 `VirtualTableModule` 등 코어 타입을 구현해야 하므로), `modules/sqlite-jdbc/src/main/kotlin/org/example/sqlite/jdbc/core/WorkerDB.kt` (`createModule`/`dropModule` — `create_function` 과 같은 `lock` + `port()` + `call`)
- Create: `modules/sqlite-jdbc/src/main/kotlin/org/example/sqlite/jdbc/VirtualTables.kt` — `object VirtualTables { @JvmStatic fun create(conn: Connection, name: String, module: VirtualTableModule, eponymousOnly: Boolean = false); @JvmStatic fun drop(conn: Connection, name: String) }` (`Function.create` 처럼 `SQLiteConnection` 검사·closed 검사·`SQLException`)
- Test: `modules/sqlite-jdbc/src/test/kotlin/.../VirtualTablesJdbcTest.kt` — `DriverManager.getConnection("jdbc:sqlite::memory:")` 에 SeriesModule 등록 → `executeQuery("SELECT sum(value) FROM s")` = 5050, 닫힌 커넥션이면 SQLException.

- [ ] **Step 1:** 모드·JDBC 테스트 작성 → 실패 확인.
- [ ] **Step 2:** JDBC 구현.
- [ ] **Step 3:** `./gradlew :modules:sqlite:test`, `-Dsqlol.memoryMode=PER_CONNECTION --rerun-tasks`, `-Dsqlol.memoryMode=PER_CONNECTION_NO_THREADS --rerun-tasks`, `:modules:sqlite-jdbc:test` 전부 실패 0. 벤치 1회 실행해 숫자 기록.
- [ ] **Step 4:** BUILD.md §30 작성 (스냅샷 블록의 "다음 후보"에 한 줄), 커밋 `가상 테이블 7/7: 모드·벤치·문서·JDBC`.

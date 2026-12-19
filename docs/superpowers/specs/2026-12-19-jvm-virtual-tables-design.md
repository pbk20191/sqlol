# JVM 가상 테이블 (Java/Kotlin 으로 구현하는 SQLite virtual table) — 설계

작성 2026-12-19, 브랜치 `per-conn-memory`. 대상 모듈 `modules/sqlite` (코어). 배경 지식: `modules/sqlite/BUILD.md` §14(GC 브리지)·§19(UDF user_data 디스패치)·§27(스레드 없는 전문화 빌드).

## 1. 의도

- **왜**: 특정 사용 사례가 아니라 **기능 완성도**. SQLite 가 C 확장에 허용하는 가상 테이블 기능을 이 프로젝트의 JVM 사용자도 Kotlin/Java 로 빠짐없이 쓸 수 있어야 한다. UDF/UDAF/윈도우 함수는 이미 람다로 되는데(§14, §19) 가상 테이블만 비어 있다.
- **성공 기준**: SQLite `sqlite3_module` 로 할 수 있는 것(범위 §3 참고)을 JVM 에서 할 수 있고, 그 위의 편의 API 로 흔한 경우(테이블 값 함수, 컬렉션 노출)를 몇 줄로 쓸 수 있다. 기존 테스트 전부 + 새 테스트가 두 메모리 모드·스레드 없는 빌드에서 통과.

## 2. 목표 / 비목표 / 반목표

**목표**
1. 저수준 API: `sqlite3_module` 의 1:1 대응 (생성/연결/계획/커서/쓰기/트랜잭션/세이브포인트/이름 변경).
2. 편의 API 두 개, 저수준 API 위에 구현: 테이블 값 함수, 컬렉션 테이블.
3. 커넥션별 등록 (UDF 와 같은 규칙), 세 실행 모드(SHARED, PER_CONNECTION, PER_CONNECTION_NO_THREADS) 모두 동작.

**비목표 (1차 범위 밖 — BUILD.md "남은 것"에 기록)**
- `xFindFunction` (가상 테이블이 MATCH 등 함수를 오버로드), `xShadowName`, `xIntegrity`.
- JDBC(`modules/sqlite-jdbc`) 노출 — xerial 에 대응 API 가 없다.
- DataSource 수준 자동 등록 (커넥션마다 모듈을 자동으로 거는 훅). 지금 UDF 도 그런 훅이 없다.

**반목표 (기술적으로 돌아가도 실패로 보는 것)**
- 불변식 위반: 예외가 wasm 프레임을 관통, libc malloc 과 sqlite3_malloc 혼용(함정 4), main 인스턴스 export 동시 호출.
- 누수: 테이블/커서 객체가 브리지 externref 테이블에 남음 (close·DROP·커넥션 종료 후 0 이어야).
- 기존 UDF 경로 성능 회귀, 기존 테스트 실패.

## 3. 접근 방식 (사용자 선택: A)

| | 내용 | 장단 |
|---|---|---|
| **A (선택)** | 전체 저수준 인터페이스 + 그 위에 편의 계층 | 완성도 목표 충족, 편의 API 가 저수준 API 의 실사용 검증. 가장 큼 |
| B | 편의 API 만 (테이블 값 함수 + 읽기 전용 컬렉션) | 작지만 쓰기·계획 제어·트랜잭션 훅이 빠져 "완성"과 어긋남 |
| C | 저수준만 | 완전하지만 간단한 테이블 값 함수에도 xBestIndex 를 직접 다뤄야 함 |

## 4. 제약

- SQLite 3.53.1 아말감, 가상 테이블 컴파일됨 (fts5/rtree/carray 동작). `sqlite3_create_module_v2`, `sqlite3_declare_vtab`, `sqlite3_vtab_{on_conflict,nochange,collation,in,in_first,in_next,rhs_value,distinct}`, `sqlite3_mprintf`, `sqlite3_free` 는 이미 export (생성 래퍼 `JvmVfsModule_ModuleExports`).
- `sqlite3_module` 은 함수 포인터 구조체 → wasm 함수 테이블 슬롯이 필요 → **C 트램펄린 + wasm 재빌드 필수** (두 빌드: threads `sqlite3-jvm.wasm`, 전문화 `sqlite3-jvm-st.wasm`) + AOT 재생성.
- 툴체인: wasi-sdk-34 (`~/Downloads/wasi-sdk-34.0-arm64-macos`; BUILD.md 기록은 33 — 34 로 바뀌는 것 기록), binaryen `wasm-merge` + `wasm-tools` 는 Homebrew 로 설치.
- 콜백은 그 커넥션 child 에서 caller 스레드로 재진입 (UDF 와 같음). sorter 보조 스레드는 가상 테이블을 부르지 않는다 (레코드 비교만).
- `sqlite3_vtab_config` 는 가변 인자 → JVM 에서 직접 못 부름 → C 래퍼.
- wasm32 레이아웃: 포인터 4바이트, `double`/`i64` 8바이트 정렬.

## 5. 설계

### 5.1 호출 경로 (UDF 와 같은 모양)

```
SQLite ──함수 포인터──▶ helpers.c 트램펄린 (jvm_vt_*)
        ──gc import──▶ WAT 브리지 gc_vt(op, h, a,b,c,d,e)
        ──host import─▶ host.vt(env, obj, op, a,b,c,d,e) : i32
        ──▶ Kotlin VtabDispatch → 사용자 VirtualTable / VirtualCursor
```
- **새 host import 1개** `host.vt`: `(externref env, externref obj, i32 op, i32 a, i32 b, i32 c, i32 d, i32 e) -> i32`. `obj` = 브리지 `$objs` 테이블에서 꺼낸 모듈/테이블/커서 객체, `op` = 메서드 번호, 반환 = SQLite rc (xEof 는 0/1).
- **새 브리지 export 1개** `gc_vt(op, h, a, b, c, d, e) -> i32`: `$env` 지연 초기화(UDF 와 공유) 후 `host_vt(env, obj_get(h), …)`.

### 5.2 C 쪽 (`helpers.c`)

```c
typedef struct { sqlite3_vtab base; int h; } jvm_vtab;            /* h = 브리지 핸들 (Java VirtualTable) */
typedef struct { sqlite3_vtab_cursor base; int h; } jvm_vcursor;  /* h = 브리지 핸들 (Java VirtualCursor) */
```
- 트램펄린: xCreate/xConnect(같은 함수, create 플래그만 다름), xBestIndex, xDisconnect, xDestroy, xOpen, xClose, xFilter, xNext, xEof, xColumn, xRowid, xUpdate, xBegin, xSync, xCommit, xRollback, xRename, xSavepoint, xRelease, xRollbackTo. `iVersion = 2`.
- **모듈 구조체 2개**: 일반(`xCreate = xConnect 트램펄린` — eponymous + `CREATE VIRTUAL TABLE`), eponymous 전용(`xCreate = NULL` — 테이블 값 함수용). export `jvm_vt_module(int eponymousOnly)` 이 주소를 준다.
- **메모리 소유권 (불변식 4)**: `jvm_vtab`/`jvm_vcursor` 는 C 트램펄린이 `sqlite3_malloc` 로 잡고 `sqlite3_free` 로 푼다. 오류 메시지·idxStr 은 C 헬퍼가 `sqlite3_mprintf` 로 만든다:
  - `jvm_vt_set_error(sqlite3_vtab *t, const char *msg)` — 이전 `zErrMsg` 를 `sqlite3_free` 후 교체.
  - `jvm_set_errmsg(char **pz, const char *msg)` — xCreate/xConnect 의 `*pzErr`.
  - `jvm_index_set_idxstr(sqlite3_index_info *info, const char *s)` — `needToFreeIdxStr = 1`.
  - `jvm_vtab_config(sqlite3 *db, int op, int arg)` — 가변 인자 래퍼.
- **레이아웃 고정**: `_Static_assert(offsetof(sqlite3_index_info, estimatedCost) == 40)` 등 Kotlin 이 쓰는 모든 오프셋에 정적 단언. 레이아웃이 바뀌면 C 빌드가 깨진다 (Kotlin 상수가 조용히 틀리지 않게).
  - `sqlite3_index_info`: nConstraint@0, aConstraint@4, nOrderBy@8, aOrderBy@12, aConstraintUsage@16, idxNum@20, idxStr@24, needToFreeIdxStr@28, orderByConsumed@32, estimatedCost@40(f64), estimatedRows@48(i64), idxFlags@56, colUsed@64(u64).
  - constraint 12바이트 {iColumn@0, op@4, usable@5}, orderby 8바이트 {iColumn@0, desc@4}, usage 8바이트 {argvIndex@0, omit@4}.
- 모듈 client data(pAux) = 브리지 핸들(Java 모듈), 소멸자 = 기존 `xDestroy` 트램펄린(`gc_udf_destroy` — 등록 함수 카운터 `$fnlive` 공유).
- xCreate/xConnect: C 가 `jvm_vtab` 를 할당 → `gc_vt(CONNECT, moduleH, db, argc, argv, &t->h, pzErr | create<<?)` (create 플래그는 op 로 구분: CREATE/CONNECT 두 op) → rc≠OK 면 free. Java 쪽이 `sqlite3_declare_vtab` 을 부르고 테이블 객체를 `gc_fn_put` 해 핸들을 `&t->h` 에 쓴다.
- xDisconnect/xDestroy: `gc_vt` 호출 뒤 C 가 free. 핸들 해제는 Java 쪽(브리지 `gc_udf_destroy` 와 같은 카운터).
- xOpen/xClose: 커서 핸들은 `gc_obj_put`/`gc_obj_drop` (`$live` — 일시 객체 누수 감시 대상).
- xRowid / xUpdate 의 `sqlite3_int64 *pRowid`: Java 가 linear memory 에 직접 i64 를 쓴다.
- 스레드 없는 빌드(-DSQLOL_SINGLE_THREAD)에도 그대로 들어간다 (pthread 의존 없음). 브리지 WAT 는 기존처럼 sed 로 비공유 메모리판을 만든다.

### 5.3 Kotlin 저수준 API (`org.example.sqlite.core`, 새 파일 `VirtualTables.kt`)

```kotlin
/** 모듈 = 테이블 팩토리. CREATE VIRTUAL TABLE t USING name(args) 또는 eponymous 사용 시 불린다. */
interface VirtualTableModule {
    /** CREATE VIRTUAL TABLE (외부 영속 상태 준비 — 같은 커넥션에 SQL 을 실행하지는 못한다, §5.6). 기본 = connect. */
    fun create(ctx: VtabContext, args: VtabArgs): VirtualTable = connect(ctx, args)
    /** 기존 테이블에 연결 (스키마 로드 시마다). */
    fun connect(ctx: VtabContext, args: VtabArgs): VirtualTable
}

interface VirtualTable {
    /** sqlite3_declare_vtab 에 넘길 "CREATE TABLE x(...)" (HIDDEN 컬럼, WITHOUT ROWID 가능). */
    val schema: String
    fun bestIndex(info: IndexInfo)
    fun open(): VirtualCursor
    fun disconnect() {}
    /** DROP TABLE. 기본 = disconnect. */
    fun destroy() = disconnect()
    /** 쓰기. 기본 = 읽기 전용 (SQLITE_READONLY). */
    fun update(op: VtabUpdate): Long? = throw VtabException(SQLITE_READONLY, "read-only virtual table")
    fun begin() {}; fun sync() {}; fun commit() {}; fun rollback() {}
    fun savepoint(n: Int) {}; fun release(n: Int) {}; fun rollbackTo(n: Int) {}
    /** ALTER TABLE RENAME. 기본 = 허용. */
    fun rename(newName: String) {}
}

interface VirtualCursor {
    fun filter(idxNum: Int, idxStr: String?, args: FilterArgs)
    fun next()
    val eof: Boolean
    fun column(i: Int, ctx: ColumnContext): Any?   // 반환 매핑 = UDF 결과 매핑(CallbackEnv.result)
    /** rowid 테이블에서만 불린다 (WITHOUT ROWID 면 SQLite 가 xRowid 를 부르지 않음). */
    val rowid: Long get() = throw VtabException(SQLITE_ERROR, "no rowid")
    fun close() {}
}
```
- `VtabArgs`: `moduleName`, `databaseName`, `tableName`, `arguments: List<String>` (`USING m(a, b)` 의 a, b).
- `VtabContext`: `config(VtabConfig)` (CONSTRAINT_SUPPORT / INNOCUOUS / DIRECTONLY / USES_ALL_SCHEMAS), `onConflict(): ConflictMode` (xUpdate 안에서 사용).
- `IndexInfo` (xBestIndex 동안만 유효 — 메모리 직접 읽기/쓰기):
  - 입력: `constraints: List<Constraint>` (column, op: `ConstraintOp` enum — EQ/GT/LE/LT/GE/MATCH/LIKE/GLOB/REGEXP/NE/ISNOT/ISNOTNULL/ISNULL/IS/LIMIT/OFFSET/FUNCTION, usable, `collation` = `sqlite3_vtab_collation`, `rhsValue` = `sqlite3_vtab_rhs_value` 로 얻은 값 또는 null), `orderBy: List<OrderTerm>`, `columnsUsed: Long`, `distinct: Distinct` (`sqlite3_vtab_distinct`).
  - 출력: `Constraint.use(argvIndex, omit = false)`, `Constraint.useAsInList()` (`sqlite3_vtab_in(info, i, 1)` — 처리 가능할 때만 true), `idxNum`, `idxStr` (C 헬퍼로 mprintf), `orderByConsumed`, `estimatedCost`, `estimatedRows`, `uniqueScan` (SQLITE_INDEX_SCAN_UNIQUE).
  - 이 계획을 쓸 수 없음 = `throw VtabConstraintException()` → SQLITE_CONSTRAINT (SQLite 가 다른 계획을 고른다 — 테이블 값 함수의 필수 인자 누락 처리에 필요).
- `FilterArgs`: `SqliteArgs` 와 같은 접근자 + `inValues(i): List<Any?>` (`useAsInList` 한 인자 — `sqlite3_vtab_in_first/next`).
- `ColumnContext.noChange: Boolean` (`sqlite3_vtab_nochange` — UPDATE 에서 안 바뀐 컬럼 계산 생략).
- `VtabUpdate`: sealed — `Insert(key: Any?, values)`, `Update(oldKey: Any?, newKey: Any?, values)`, `Delete(key: Any?)`.
  - rowid 테이블: key = `Long` (Insert 에서 null 이면 테이블이 정함 → `update` 가 새 rowid 반환, 필수).
  - WITHOUT ROWID 테이블: key = PRIMARY KEY 값 (임의 타입 — argv[0]/argv[1] 그대로). 반환값 무시. **WITHOUT ROWID 쓰기도 범위 안.**
  - `values` 의 "안 바뀐 컬럼"(`sqlite3_value_nochange`)은 표식 객체 `VtabUpdate.Unchanged`.
  - `update` 안에서는 `VtabContext.onConflict()` 로 충돌 모드를 읽는다 (테이블이 생성 때 받은 ctx 를 쥐고 있다).
- 예외 규약: 어떤 메서드든 예외 → C 로 rc 반환 + 메시지 (`VtabException(rc, msg)` 이면 그 rc, 그 외 SQLITE_ERROR). xCreate/xConnect 는 `*pzErr`, 나머지는 `zErrMsg`. `VirtualMachineError` 는 다시 던진다 (UDF 와 같음). **예외가 wasm 프레임을 관통하지 않는다.**
- 등록: `SqliteConnection.createModule(name, module, eponymousOnly = false)`, `dropModule(name)` (sqlite3_create_module_v2(…, NULL) → 소멸자 → 슬롯 해제). 등록한 커넥션에서만 유효 (UDF 와 같음). 스키마에 남은 `CREATE VIRTUAL TABLE` 을 모듈 없는 커넥션에서 쓰면 SQLite 의 "no such module" 오류 그대로.

### 5.4 편의 API (저수준 위에 구현, 같은 파일 또는 `VirtualTableHelpers.kt`)

**(a) 테이블 값 함수** — eponymous 전용 모듈.
```kotlin
conn.createTableFunction(
    "range",
    columns = listOf("value"),
    params = listOf(TableParam("start"), TableParam("stop"), TableParam("step", default = 1L)),
) { args -> generateSequence(...).map { arrayOf(it) } }   // Sequence<Array<Any?>> 또는 Iterable
// SELECT value FROM range(1, 10)  /  SELECT * FROM t, range(t.a, t.b)
```
- 스키마: 출력 컬럼 + 파라미터마다 `HIDDEN` 컬럼.
- bestIndex: 파라미터 컬럼의 usable EQ 제약을 파라미터 순서대로 argvIndex 1..n, omit. 기본값 없는 파라미터에 usable EQ 가 없으면 `VtabConstraintException` (조인 순서를 SQLite 가 바꿔 다시 묻는다). 모두 없으면 "missing argument" 오류로 끝난다.
- 커서: filter 에서 람다 호출 → iterator. rowid = 1부터 행 번호. 히든 컬럼 값 = 받은 인자.

**(b) 컬렉션 테이블**
```kotlin
conn.createCollectionTable("people", source: Iterable<T>, columns = listOf(
    column("name") { it.name }, column("age") { it.age }))                       // 읽기 전용, 라이브 (스캔마다 다시 읽음)
conn.createCollectionTable("kv", map: MutableMap<Long, T>, columns, toEntity = { row -> T(...) })   // 쓰기 가능
```
- 읽기 전용판: rowid = 순회 순서(1부터). 스캔 때마다 원본을 다시 순회 (라이브 뷰).
- 쓰기판: rowid = 맵 키 (안정적 — 리스트 인덱스는 DELETE 중 밀려서 쓰지 않는다). INSERT 는 rowid 없으면 `max+1`. `rowid = ?` EQ 제약은 맵 조회로 내려보낸다 (uniqueScan). UPDATE 는 `toEntity` 로 새 객체 생성.
- **쓰기판은 트랜잭션을 지킨다**: xUpdate 마다 되돌리기 로그(이전 값)를 남기고, xBegin/xSavepoint/xRelease/xRollbackTo/xCommit/xRollback 에 맞춰 로그를 확정·되감는다. SQLite 는 문장 하나가 실패할 때도 문장 단위 세이브포인트로 xRollbackTo 를 부르므로, 실패한 다중 행 문장이나 BUSY 로 재실행되는 문장(`Session.retryBusy`)이 반만 반영되거나 두 번 반영되지 않는다 — 테스트로 확인.
- 등록 방식: eponymous (스키마에 `CREATE VIRTUAL TABLE` 을 남기지 않음 → 같은 컬렉션을 여러 커넥션에 걸 수 있고 DB 파일을 더럽히지 않는다).
- 동시성: 원본 컬렉션의 스레드 안전성은 사용자 책임 (문서화). 같은 컬렉션을 여러 커넥션에 등록 가능.

### 5.6 콜백 안에서의 SQL — 1차 범위 밖

- 가상 테이블 메서드 안에서 같은 커넥션으로 SQL 을 실행하는 것(예: xCreate 에서 저장용 테이블 생성, 실제 테이블을 읽는 가상 테이블)은 **지원하지 않고 문서화**한다. 저장용 숨은 테이블은 xShadowName(범위 밖) 없이는 보호되지 않고, xBestIndex 같은 계획 단계 재진입은 안전하지 않다.
- `VtabContext` 에 SQL 실행 진입점을 두지 않는다. (나중에 xShadowName 과 함께 다룬다 — BUILD.md "남은 것".)

### 5.5 수명·누수

- 모듈 객체: `gc_fn_put` 핸들 (등록 함수 카운터 `$fnlive`). 소멸 = SQLite 가 모듈 소멸자를 부를 때 (교체·drop·close).
- 테이블 객체: `gc_fn_put` (테이블은 커넥션 수명 동안 산다 — 일시 객체 카운터 `$live` 를 오염시키지 않도록). xDisconnect/xDestroy 에서 해제.
- 커서: `gc_obj_put`/`gc_obj_drop` (`$live`). 문장이 끝나면 0 으로 돌아와야 한다 — 테스트로 확인.

## 6. 검증

- 오류 메시지: 모든 계획이 SQLITE_CONSTRAINT 면 SQLite 가 "no query solution" 을 낸다 — 테이블 값 함수는 필수 인자 누락을 알아볼 수 있는 메시지로 바꿔 보여 준다 (빌더 재량: 방법).
- 단위: 저수준 API 로 만든 테스트 모듈 (WITHOUT ROWID 쓰기 포함) — CREATE/DROP, 계획(EQ 푸시다운이 실제로 쓰였는지 `EXPLAIN QUERY PLAN`), ORDER BY consumed, IN 리스트, LIMIT/OFFSET 제약, rhs 값, nochange, INSERT/UPDATE/DELETE + onConflict, 트랜잭션·세이브포인트 훅 순서, rename, 오류 메시지 전파(각 메서드), 예외 후 커넥션이 계속 쓸 수 있는지.
- 편의 API: 테이블 값 함수(조인 인자, 기본값, 필수 인자 누락 오류), 컬렉션 읽기/쓰기, 실제 테이블과 JOIN.
- 누수: 문장·커넥션 종료 후 `liveObjects()`/`liveFunctions()` 기준선 복귀.
- 모드: SHARED / PER_CONNECTION / PER_CONNECTION_NO_THREADS 각각, 여러 커넥션에서 동시 사용.
- 회귀: `:modules:sqlite` 전체, `:modules:sqlite-jdbc` 전체 (재빌드된 wasm 으로).
- 성능 기록 (BUILD.md): 테이블 값 함수 100만 행 `sum(value)` 시간 vs 재귀 CTE — 행당 경계 비용 측정.
- 툴체인 기준선: 소스 변경 **전에** 현재 소스를 wasi-sdk-34 + brew binaryen 으로 재빌드해 전체 테스트가 통과하는지 먼저 확인 (툴체인 변화와 기능 변화를 분리).

## 7. 정해진 것 / 빌더 재량

- 사용자 결정: 접근 A, 1차 범위에서 xFindFunction/xShadowName/xIntegrity 제외(제안에 이의 없음).
- 내(Claude) 판단으로 정한 것: 코어 전용(JDBC 제외), 커넥션별 등록(자동 등록 훅 없음), host import 1개 + op 번호 디스패치, 쓰기 컬렉션은 `MutableMap<Long, T>` (rowid 안정성) + **트랜잭션 되돌리기 로그**, 컬렉션 테이블은 eponymous, **WITHOUT ROWID 쓰기 지원**(key = `Any?`), **콜백 안 SQL 미지원**(§5.6), 툴체인은 wasi-sdk-34 먼저, 기준선 재빌드가 테스트를 깨면 33 을 내려받아 사용.
- 빌더 재량: op 번호 배정, 파일 분할, `IndexInfo` 의 지연 읽기 여부, 편의 API 의 정확한 시그니처 다듬기, 테스트 파일 구성.

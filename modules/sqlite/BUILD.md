# JVM SQLite (WASM + Chicory) 빌드 노트

> **2026-12-19 현재 구성**: 산출물은 단일 합성 모듈 `chicory-aot/sqlite3-jvm.wasm`(threads SQLite + os_jvm VFS +
> helpers + WasmGC 브리지 WAT) 하나 → AOT `JvmVfsModule`. 단일 커넥션용 `sqlite3.wasm`/`Native`/`Sqlite3Module`
> 은 삭제됨. 아래 §2~§4 의 두 모듈 서술은 그 이전 기록이다 — 현재 빌드는 §16, GC 브리지는 §14, 메모리 절약은 §15·§16.

순수 JVM에서 동작하는 전체 기능 SQLite. 네이티브 코드/JNI 없음.
파이프라인: **SQLite(C) → wasm32-wasi(.wasm) → Chicory AOT(JVM 바이트코드) → Kotlin C API 래퍼**

> **상태 스냅샷 — 2026-06-12 통합 (이어서 작업 시 이 블록 → 필요 시 § 상세 순으로 읽을 것)**
>
> **한 줄 요약**: 단일 JVM 프로세스 안에서, 검증된 메모리 모델 위에, WAL 이론 그대로의 동시성을 내는
> 순수 JVM SQLite — xerial 호환 JDBC 드라이버까지. 모듈 2개: `modules/sqlite`(코어, Kotlin) +
> `modules/sqlite-jdbc`(sqlite4j 벤더링 + WorkerDB, `jdbc:sqlite:` URL).
>
> **실행 모델 = park-carrier (§9.2, 2026-06-12 — 제안: 사용자)**:
> - **wasm pthread = 잠든 정체성 캐리어, 실행 = caller 스레드 직접.** 정체성(스택/TLS/tid)은 인스턴스
>   globals 에 있지 JVM 스레드에 있지 않다 — caller 가 child exports 를 per-child 락 직렬화 하에
>   직접 부른다 (큐/future/워치독/STOP 전부 삭제, per-op ~µs → 락 ~ns; SerializeTest 28.8s→8.0s).
> - spawn 핸드셰이크 = ScopedValue(Phase1/Phase2 상태기계) + future 3개(started/shutdown/lifetime):
>   Phase1(route A, pthread_create 안 — **무예외 구간**: libc __tl_lock 보유, 실패 = 음수 반환→EAGAIN)
>   이 child 를 **eager 생성**(생성 OK/호출 금지 — started 완료 전 exports 호출 금지) 후 exports 동기
>   회신; Phase2(route B, call_indirect slot 0)는 pthread_detach(self) 후 shutdown.join 으로 잠듦
>   (CF = spurious 면역). lifetime(runAsync) = VT 수명 future = **워커 예외 전파 채널**
>   (closeChild = shutdown.complete → lifetime.get = guest exit/detached 자가 해제 완료 보장).
> - 진짜 spawn(sorter)은 스코프 미바인딩으로 구분 + start_args{stack@0,tls@4,fn@8,arg@12} 디스어셈블
>   확정 — fn==0 만 위조 spawn, arg==ARG_SENTINEL 자가검증이 ABI 회귀 감시.
> - 콜백(UDF 등)은 caller 스레드 재진입 — sqlite4j 와 같은 모니터 시맨틱.
>
> **아키텍처 (위→아래):**
> ```
> JDBC modules/sqlite-jdbc — sqlite4j 벤더링(Apache-2.0, 패키지/URL 업스트림 유지) + WorkerDB(xerial DB
>      절단면) + WorkerDBFactory. 코퍼스 437 테스트 0 실패 = xerial 표면 완전 동등 (스텁 0).
> L4   WorkerDbPort (공개 raw-op 포트: 연산 1건 = run 1회 — JDBC 다중 커서 인터리빙 요구상 의도적)
>      + WorkerDbRuntimes (파일 canonical 경로별 런타임 refcount 공유 — DbOwnerLock 양립;
>      :memory: 글로벌 런타임 1 + 워커별 사유 DB + /tmp preopen(backup 중계))
> L3   SqliteDataSource/SqliteConnection (JDBC형 온디맨드) · SqliteWal (writer 1 + reader N 풀 빌림/반납)
>      SqlitePreparedStatement (캐시 밖 사용자 stmt — Session.userStmts registry 가 수명/UAF 가드)
>      SqliteWorker (internal: ChildModule + Session + per-child 락 — run(fn) 직접 실행, stop = 락 하
>      session.close → closeChild) · Session (stmt LRU 64/바인딩 TRANSIENT 스크래치/queryRows 코어스닝/
>      BUSY(5)·PROTOCOL(15) 재시도/성장형 SQL 버퍼)
> L2   JvmVfsRuntime (생성자 = 배선) ├ spawnPthread/closeChild (park-carrier, §9.2)
>      ├ SpawnWorkerHandle (Phase1/Phase2 디스패처 + sorter lazy 위임) ├ JvmCallbacks + CallbackEnv
>      (콜백 13종 — user_data 키 디스패치: 콜레이션은 sorter VT 에서도 호출, 스레드 스코프 금지)
>      ├ WASI 공유 1 + RW-락 └ vfs imports: JvmVfsLocks + ShmArena(8MB arena)
> L1   StatelessBulkMemory — 벌크 = 단건 absolute 합성 (함정 3 근원 수술)
> L0   sqlite3-jvmvfs.wasm = sqlite 3.53(THREADSAFE=1) + os_jvm.c + helpers.c(재링크 2회: pthread_detach
>      keep-alive + 콜백 13종 env import/*Ptr() export) — **--export-all 유지 필수**, wasi-sdk-33, 자기재현 md5
> ```
>
> **동시성 (전부 실측 검증):** WAL 이론 그대로 — reader N 동시 + writer 1 상호 불간섭, JVM 레벨 락 0개
> (xShmLock=JVM synchronized HB + 체크섬 이중읽기 + xShmBarrier→atomic.fence→VarHandle.fullFence).
> 다중 커넥션 동시 writer 안전 (WAL write 락 직렬화). 전부 가상 스레드 — **전제 = JEP 491 (JDK 24+)**.
> PRAGMA threads(sorter) 동작. **단일 프로세스 한정** — wal-index 가 프로세스 사유 linear memory
> (DbOwnerLock 사이드카가 독점 강제, close 시 토큰 왕복 재검증으로 안전 삭제 — 잔재 0).
>
> **불변식 (위반 = 과거 실측 사고):**
> 1. child exports 호출은 child 당 직렬화 (__stack_pointer 전역 공유) — SqliteWorker 락이 담당.
> 2. eager 생성 OK / **eager 호출 금지** (started 전 = TLS/SP 미세팅 → main 스택 파괴).
> 3. route A(= pthread_create 안 호스트 함수)는 **무예외** — Java 예외가 wasm 관통 시 __tl_lock 고아.
> 4. **malloc 계열 혼합 금지 (함정 4)**: sqlite 에 소유권 넘기는 버퍼 = sqlite3_malloc64, sqlite 가 준
>    버퍼 = sqlite3_free. libc free/malloc 과 섞으면 힙 메타데이터 오염 → "보유자 없는 락" 지연 발화.
> 5. 콜백 디스패치 키 = user_data (스레드 무관 — sorter VT 콜레이션). 콜백 안에서 자기 워커 락/큐 재진입 금지.
> 6. main 인스턴스 export 동시 호출 금지 — mainLock (spawn/interrupt 만 잔존).
> 7. wasm 재빌드 시 --export-all + 동일 링크 플래그 (§2 build.sh 에 코드화).
>
> **함정 4종 (각 § 상세 — 전부 근원 수술 완료):**
> - 함정 1 (§7): chicory-wasi fd table thread-unsafe → 공유 WASI 1 + synchronized/RW-락.
> - 함정 2 (§8): 단일 워드 양방향 futex 신호 = wakeup 도둑질 → (현재는 모델 자체가 소멸).
> - 함정 3 (§9.1): ByteBufferMemory 벌크의 position 레이스 → StatelessBulkMemory (Chicory 이슈 후보).
> - 함정 4 (§11.3): libc/sqlite malloc 혼합 → 힙 오염 (진단법: jcmd VT 덤프 + wasm-objdump 함수명 역해석).
>
> **검증 그물:** :modules:sqlite 56 (활성 50: 크래시 복구 4종 포함 + 스킵 6 = @Disabled 스파이크 4 + 성능 벤치 2) + :modules:sqlite-jdbc **437**
> (스킵 23 = 업스트림 자체 + 저널 시맨틱 2 — 상시 WAL 에선 우리가 정답). JDBC 코퍼스 = xerial 무수정.
> 빌드: `WASI_SDK=… ./wasm-lib/build.sh` → out/*.wasm 을 chicory-aot/ 복사 → gradle 이 AOT 재생성.
>
> **성능:** 네이티브 표면 부하(1200w+3200r) 0.26s (~22배 — synchronous=NORMAL + stmt LRU).
> JDBC fine-grained 핫루프는 park-carrier 로 3.4× (마샬링 제거). 지배 비용 = wasm 실행.
> SQLITE_DEFAULT_MEMSTATUS=0 (2026-06-12): mem0 static mutex 를 malloc/free 핫패스에서 제거 —
> 단일 워커 INSERT -6%, 동시 GROUP/ORDER 읽기 -4% (작지만 무손실; 지배 비용이 wasm 실행임을 재확인).
>
> **기각/보류 (재논의 방지):** unix-excl 대체 기각(WASI 에 파일락 시스콜 없음 — os_jvm 이 그 대체물),
> poll_oneoff 락 면제 기각(이득 0), WASI p2/p3 보류(스레드 없음 — wasi-threads 는 p1 전용),
> **chicory-redline 보류 (2026-06-12, §10)**: ⓐ FFM 다운콜은 VT 를 핀 — JEP 491 은 synchronized 만 풀고
> 네이티브 프레임은 여전히 핀하므로, park-carrier 의 "블로킹 지점에서 언마운트" 전제가 깨져 캐리어
> 스타베이션 위험 (피하려 워커를 플랫폼 스레드로 빼면 park-carrier→큐 모델 회귀). ⓑ 네이티브 머신코드
> 생성 = 프로젝트의 "네이티브 코드/JNI 없음" 정체성과 충돌. CPU-바운드는 AOT-on-VT 도 #cores 로 묶여
> 순이득 빈약. → 순수-JVM 실행엔진 레버는 Chicory 바이트코드 AOT 최적화 쪽으로.
>
> **다음 후보:** ① 성능 build-flag 트랙 = **일단락** (MEMSTATUS=0 완료 ✓; redline 은 **보류** — 아래
> 기각/보류; 지배 비용 wasm 실행을 순수-JVM·VT 범위에서 더 깎을 플래그 레버 없음 확인). 순수-JVM 실행엔진
> 레버는 redline 이 아니라 **Chicory 바이트코드 AOT 자체 최적화/업스트림**(③과 묶임). ② 크래시 복구
> 테스트 **완료 ✓**(§13 — wal-index 재구성/찢어진 프레임/stale 락/진짜 kill-9 4종). 다음 리드 =
> ③ Chicory 업스트림 이슈 (함정 3) ④ sqlite4j 업스트림 기여 (THREADSAFE=1 반증 + 함정 4 — 그들도
> lib.malloc+FREEONCLOSE 패턴) ⑤ SqliteWal 빌림 API 공개 / mainLock 도메인 재검토. (2026-12-19: JVM 가상 테이블 §30 완료 — 다음: xFindFunction/xShadowName.)
>
> **역사적 § 포인터:** §9 부트스트랩 원리 / §9.1 시간순 증거 로그(클로저→바인딩→ResultSet→detached→
> ScopedValue) / **§9.2 park-carrier(현행 모델)** / §10 생태계(sqlite4j·redline·ZeroFs) / §11 JDBC 벤더링 /
> §11.1 코퍼스 이식 / §11.2 콜백 / §11.3 backup·serialize + 함정 4.


## 1. 툴체인: wasi-sdk

[wasi-sdk](https://github.com/WebAssembly/wasi-sdk/releases) 다운로드 (예: `wasi-sdk-33.0-arm64-macos`).

macOS는 다운로드 바이너리에 quarantine이 붙어 clang이 안 뜨므로 제거:
```bash
xattr -dr com.apple.quarantine /path/to/wasi-sdk-33.0-arm64-macos
```

## 2. SQLite → wasm 빌드 (아말감 — autoconf/configure 불필요)

**[2026-06-11 전환]** 소스는 공식 아말감 배포본(`sqlite-amalgamation/`: sqlite3.c/h/ext.h)만 사용한다.
빌드 전체가 `wasm-lib/build.sh` 한 스크립트:

```bash
WASI_SDK=/path/to/wasi-sdk-33+ ./wasm-lib/build.sh
# → wasm-lib/out/sqlite3.wasm (단일, THREADSAFE=0)
# → wasm-lib/out/sqlite3-jvmvfs.wasm (threads + os_jvm VFS)
# 둘을 chicory-aot/ 로 복사 → gradle 빌드가 AOT 자동 재생성 → 전체 테스트
```

레이아웃: `wasm-lib/{build.sh, os_jvm.c, extras/{conn_worker.c, thread_shim.c, kotlin/}}` +
`sqlite-amalgamation/`(아말감 원본, 갱신은 sqlite.org zip 교체). 재현성: 같은 SDK·아말감이면
비트 동일 산출(md5 검증함). 과거 autoconf 폴더(33MB)는 제거됨 — configure 는 초기 탐사(M1)에만
쓰였고 shipped 빌드는 처음부터 직접 컴파일이었다.

(이하 기능 플래그·threads 링크 레시피는 build.sh 에 코드화된 것과 동일 — 역사 기록용으로 보존)

### 기능 정책: deprecated 비활성 + 실험/디버그 제외 + 안정 기능 전부 활성
`--enable-all`(autosetup) 대신 `sqlite3.c` 를 직접 컴파일해 명시적 플래그로 제어한다.

활성(안정):
```
-DSQLITE_OMIT_DEPRECATED           # deprecated 인터페이스 제거
-DSQLITE_ENABLE_FTS3 -DSQLITE_ENABLE_FTS3_PARENTHESIS -DSQLITE_ENABLE_FTS4 -DSQLITE_ENABLE_FTS5
-DSQLITE_ENABLE_RTREE -DSQLITE_ENABLE_GEOPOLY
-DSQLITE_ENABLE_MATH_FUNCTIONS -DSQLITE_ENABLE_COLUMN_METADATA
-DSQLITE_ENABLE_DBSTAT_VTAB -DSQLITE_ENABLE_DBPAGE_VTAB -DSQLITE_ENABLE_STMTVTAB -DSQLITE_ENABLE_BYTECODE_VTAB
-DSQLITE_ENABLE_NORMALIZE -DSQLITE_ENABLE_PREUPDATE_HOOK -DSQLITE_ENABLE_SESSION
-DSQLITE_ENABLE_STAT4 -DSQLITE_ENABLE_UPDATE_DELETE_LIMIT
-DSQLITE_ENABLE_API_ARMOR -DSQLITE_ENABLE_EXPLAIN_COMMENTS -DSQLITE_ENABLE_OFFSET_SQL_FUNC
-DSQLITE_ENABLE_QPSG -DSQLITE_ENABLE_RBU -DSQLITE_ENABLE_SORTER_REFERENCES
-DSQLITE_ENABLE_NULL_TRIM -DSQLITE_ENABLE_PERCENTILE
-DSQLITE_ENABLE_COLUMN_USED_MASK -DSQLITE_ENABLE_CARRAY
# JSON / sqlite3_deserialize 는 3.53 기본 내장
```
컴파일 명령:
```bash
clang --target=wasm32-wasi -O2 -c sqlite3.c -o sqlite3-full.o -I. \
  -DSQLITE_THREADSAFE=0 -DSQLITE_OMIT_LOAD_EXTENSION=1 <위 플래그들>
clang --target=wasm32-wasi -O2 -mexec-model=reactor -o sqlite3.wasm sqlite3-full.o \
  -Wl,--export-all,--allow-undefined
```

의도적 제외:
- **실험/디버그**: SNAPSHOT, TREETRACE/WHERETRACE/SELECTTRACE, CURSOR_HINTS, IOTRACE, EXPENSIVE_ASSERT, DEBUG
- **WASI 불가/불필요**: ICU·ICU_COLLATIONS(라이브러리 없음), LOAD_EXTENSION(동적 .so), UNLOCK_NOTIFY(THREADSAFE 필요)
- **프로프라이어터리/특수**: CEROD, ZIPVFS, MEMSYS3/5, 8_3_NAMES, FTS3_TOKENIZER(2-인자 보안 위험)

> 주의: 일부 `SQLITE_OMIT_*` 는 amalgamation 과 안 맞지만 `OMIT_DEPRECATED` 는 단순 `#ifdef` 라 정상 동작(검증함).

### wasi-sdk가 강제로 끄는 것 (WASI preview1 한계)
- `THREADSAFE=0` — 내부 mutex 비활성. **인스턴스-per-커넥션 모델에선 오히려 정답** (동시성은 JVM 레이어에서).
- `OMIT_LOAD_EXTENSION` — 런타임 `.so` 동적 로딩 불가. 정적 컴파일 확장은 전부 포함됨.

## 3. AOT 컴파일 (endive)

**[2026-07 갱신]** Chicory → endive(Bytecode Alliance 이관) + Maven CLI 제거. `build.gradle.kts` 의
커스텀 태스크 `generateWasmAot`(`GenerateEndiveModules`)가 `run.endive:build-time-compiler` 의
`Config`/`Generator` 를 **인프로세스로 직접 호출** — 외부 `mvn` 서브프로세스도 `chicory-aot/pom.xml`
도 더 이상 없다 (호출 순서는 endive Maven 플러그인의 Mojo 바이트코드 역어셈블로 확정: builder 체인 →
`generateResources`(인터프리트 함수 집합 반환) → `generateMetaWasm` → `generateSources` →
`generateModuleInterface`). wasm 바이너리는 여전히 `chicory-aot/` 디렉터리에 둔다(이름은 역사적 잔재,
기능과 무관 — 이후 정리 후보).
- `.java` 소스(인터페이스 + `Sqlite3Module`)와 `.class`(AOT 머신 `Sqlite3ModuleMachine`)를 분리 생성.
- **머신 `.class`는 소스가 아니라 컴파일 classpath에 올려야 함** (build.gradle.kts의 `generatedClassDir` 참조).
- **두 모듈을 AOT 생성**: `Sqlite3Module`(non-threads, 메인 라이브러리) + `JvmVfsModule`(threads+VFS, M3 WAL).
  → 각각 `*_ModuleExports` 컴파일타임 타입드 인터페이스 제공(문자열 export 조회 불필요, 타입 안전).
  - endive AOT 가 **threads/atomics wasm 도 컴파일** 가능함을 확인(`JvmVfsModule`).

## 4. 라이브러리 API (`src/main/kotlin/org/example/sqlite/`)

> **기록용 (M2 시절 단일 인스턴스 API).** `SqliteDb`/`SqliteStmt`/`Native` 는 지금 없다 — 현재 구성은 §20.

`java-library` 모듈. 실행 진입점(main) 없음 — 사용은 테스트/외부 코드에서.

| 파일 | 역할 |
|------|------|
| `Native.kt` (internal) | WASM 인스턴스 1개 = 커넥션 1개. export 호출 + linear memory 포인터 마샬링 |
| `SqliteDb.kt` | 커넥션. `openMemory()` / `openFile(dir, name)`, `exec`/`prepare`/`query`/`update` |
| `SqliteStmt.kt` | prepared statement. 전체 타입 bind(int/long/double/text/blob/null) + column 접근 + `row()` |
| `SqliteType.kt` | 컬럼 저장 클래스 enum |

배선 핵심:
- import는 `wasi_snapshot_preview1.*` 뿐 → `chicory-wasi`의 `WasiPreview1.toHostFunctions()` 로 충족.
- reactor 모델: `withStart(false)` + 인스턴스화 후 `_initialize` 호출.
- 메모리는 wasm이 export (`memory`) → `instance.memory()`.
- f64 인자/반환은 `Double.toRawBits()` / `Double.fromBits()` 로 인코딩.
- void 반환 export의 `apply()`는 `null` 반환에 주의.

사용 예:
```kotlin
SqliteDb.openMemory().use { db ->
    db.exec("CREATE TABLE t(id INTEGER PRIMARY KEY, name TEXT)")
    db.update("INSERT INTO t(name) VALUES (?)", "alice")
    val names = db.query("SELECT name FROM t ORDER BY id") { it.getText(0) }
}
```

## 5. 테스트 실행

데모/검증은 `src/test/kotlin/org/example/sqlite/SqliteTest.kt` 에 있다.
```bash
./gradlew :modules:sqlite:test
```
커버: 버전, CRUD+바인딩, 전체 타입 바인딩/컬럼 타입, `row()` 매핑, 확장(JSON/math/FTS5/RTree/Geopoly), 파일 WAL.

## 진행 상황 / 로드맵

- [x] **M1** — 전체 기능 빌드 + AOT + 단일 커넥션. `:memory:` 및 파일 DB 동작.
- [x] **M1-WAL** — 파일 DB에서 `locking_mode=EXCLUSIVE` + `journal_mode=WAL`. shm 불필요(힙 wal-index).
- [x] **M2** — 다중 커넥션 동시 접근 (롤백 저널 모드). `DbCoordinator` + busy_timeout. 멀티스레드 안전 검증.
- [x] **M3** — 다중 커넥션 동시 WAL. `wasm32-wasi-threads` + 커스텀 JVM VFS(`xShm*`) + 인메모리 락. (상세 아래 Stage 1~3)
- [x] **M4** — WAL 커넥션 풀 `SqliteWalPool` (다중 워커 동시 접근, 12/12 안정). 상세 §7.

### M2 구현 메모 (완료)
실증 결과 두 가지가 설계를 정했다:
1. **WASI 빌드는 이미 인스턴스 간 락을 한다** — 공유 호스트 파일시스템을 통해. 경합 시 `SQLITE_BUSY`(rc=5) 반환.
2. **WAL 멀티커넥션은 불가** — `journal_mode=WAL` 이 shm 부재로 `delete` 로 조용히 폴백.

그래서 M2는 C VFS 없이 JVM 레이어만으로:
- `DbCoordinator`: 파일 경로별 `ReentrantReadWriteLock`. 쓰기=write lock, 읽기=read lock.
- 트랜잭션 경계는 `sqlite3_get_autocommit` 으로 감지 → BEGIN~COMMIT 동안 write lock 유지.
- `sqlite3_busy_timeout(5000)`: WASI 락 경합 시 즉시 실패 대신 대기·재시도 (reader/reader 경합 흡수).
- 롤백 저널의 change-counter 가 커넥션별 페이지 캐시 일관성 보장.
- 검증: `MultiConnTest` — 멀티스레드 동시 쓰기(유실 없음+integrity), 쓰기 중 동시 읽기(단조 증가),
  멀티스레드 트랜잭션 원자성(롤백 포함). 3회 반복 안정.

한계: 롤백 모드라 writer 가 reader 를 막는다(coarse). "reader 가 writer 를 안 막는" 진짜 동시성은 M3(WAL+shm).

### M3 진행 (threads 빌드 / 공유메모리) — 스파이크 결과

진짜 병렬 WAL 은 여러 인스턴스가 **같은 linear memory 를 진짜 공유**해야 한다(wal-index 가 lock-free
배리어 프로토콜이라 copy-sync 로는 불가). 그래서 wasm 을 `wasm32-wasi-threads`(공유메모리)로 재빌드:

빌드:
```bash
clang --target=wasm32-wasi-threads -pthread -O2 -c sqlite3.c -o sqlite3-ts.o \
  -DSQLITE_THREADSAFE=1 -DSQLITE_OMIT_LOAD_EXTENSION=1 <FEATURES>
clang --target=wasm32-wasi-threads -pthread -mexec-model=reactor -o sqlite3-threads.wasm sqlite3-ts.o \
  -Wl,--shared-memory,--import-memory,--export-all,--allow-undefined,--initial-memory=33554432,--max-memory=2147483648
```
→ `memory[0] ... shared <- env.memory`, import `wasi.thread-spawn`, export `__wasm_init_tls`/`__wasi_init_tp`.

스파이크 검증 (`src/test/.../*SpikeTest.kt`, 모두 인터프리터):
- [x] **ThreadsWasmSpike** — 단일 인스턴스 기동. 공유 Memory 주입 + thread-spawn stub + TLS/메모리 init OK.
- [x] **AtomicWaitSpike** — 두 인스턴스 동시 malloc/free 2000회. Chicory 의 atomic wait/notify(futex) 정상.
- [x] **SharedMemSpike** — 두 인스턴스 공유메모리 순차. 인스턴스별 스택/TLS 설정 정확.
- [~] **ConcurrentSharedMemSpike** (`@Disabled`) — 두 스레드 동시 SQLite. **메커니즘 동작하나 ~25% 플래키.**

인스턴스(=스레드)별 셋업 레시피 (메인 외 워커):
1. 공유 `ByteBufferMemory(MemoryLimits(initial, max, shared=true))` 1개를 모든 인스턴스에 `ImportMemory("env","memory",mem)` 로 주입.
2. `wasi.thread-spawn` 은 stub (SQLite 는 spawn 안 함).
3. 메인 인스턴스: `_initialize` → `sqlite3_initialize`(워커 전 1회 선행, 동시 init 경합 회피).
4. 워커 인스턴스: 자기 스택 영역 할당 후 `global[0](__stack_pointer)` 설정 → 자기 TLS 할당 후
   `__wasm_init_tls(tls)` → `__wasi_init_tp()` (고유 pthread self/tid).
5. `SQLITE_THREADSAFE=1` 필수 (공유 메모리의 SQLite 전역 상태 보호). THREADSAFE=0 은 전역 경합으로 행 유실.

**TID 부트스트랩 (구현·검증 완료, 그러나 플래키 미해소):**
- `__wasi_thread_start_C` 디스어셈블로 확인: tid 는 `pthread_self(=__tls_base+20) + 20` = **`__tls_base + 40`** 에 저장.
- 워커마다 `__wasm_init_tls` → `__wasi_init_tp` 후 `mem.writeI32(__tls_base+40, uniqueTid)` 로 고유 tid 부여(메인 포함).
- 진단 결과 tid 는 정확히 distinct(A=1,B=2), self 도 분리 확인. **그럼에도 동시 실행이 ~37% 플래키.**
- → **잔여 경합은 tid 무관.** 독립 :memory: db 에서도 insert 유실. 의심: (a) Chicory **인터프리터**의 공유
  ByteBuffer 동시 접근 thread-safety, (b) `memory.grow` 동시 호출 경합, (c) malloc/SQLite 전역의 미세 경합.
  다음 조사: AOT 머신으로 실행 시 재현되는지(인터프리터 한정 버그 여부), Chicory 공유메모리 동시성 한계 확인.

**돌파: 정석 wasi-threads 경로는 견고함 (ThreadSpawnTest, 6/6 안정)**
- 수동 인스턴스 셋업(stack/TLS/tid 직접) 대신, **wasm 안의 `pthread_create`** 가 spawn 하도록 한다.
- import `wasi.thread-spawn` 구현: 새 JVM 스레드에서 `parent.imports()`(같은 공유메모리)로 인스턴스 빌드 →
  `_initialize` 호출 안 함 → export `wasi_thread_start(tid, startArg)` 호출.
- 스택/TLS/tid 를 wasi-libc 가 startArg(=pthread_create 가 할당)로부터 정확히 세팅 → 수동 방식의 플래키 근본 제거.
- 검증: `thread_shim.c` 의 `spawn_add(5)` → `pthread_create`→thread-spawn→worker→`pthread_join` → 105. 6/6 통과.
- **함의**: 견고한 병렬 SQLite 는 "JVM 이 인스턴스를 수동 생성"이 아니라 **"wasm 안의 워커 스레드(pthread)가
  커넥션을 쥐고 JVM 명령 큐를 처리"** 하는 구조로 가야 한다(메시지패싱). 그게 다음 단계.

**커넥션-워커 메시지패싱 PoC (ConnWorkerPoCTest, 8/8 안정)**
`conn_worker.c`: wasm 안의 워커 스레드(pthread)가 sqlite3 커넥션을 소유하고 공유메모리 채널로
JVM 의 SQL 을 실행. 검증된 학습:
- **tid = `Thread.currentThread().threadId()`** 로 충분(고유 양수). 카운터 불필요. (i32 절단은 실무상 무시 가능)
- ~~JVM-API 의 notify 는 wasm 의 atomic.wait 을 못 깨운다~~ **(정정: 오진)** — 실제론 Chicory 가 둘을
  **같은 `waitStates` 큐**로 구현한다(바이트코드 확인: wasm `atomic.notify`→`Memory.atomicNotify`→`notify`,
  `atomic.wait32`→`atomicWait`→`waitOn`). 초기 hang 의 진짜 원인은 plain `writeI32` 가시성 부족 lost-wakeup.
  → wasm-only 신호 헬퍼(`ch_request`/`ch_await`/`ch_stop`) + JVM 폴링으로 회피. (브리지 상세는 §8)
- **Chicory 의 `atomic.wait32`/`notify` 는 드물게 lost-wakeup** → 무한 대기(-1) 대신 **짧은 타임아웃(5ms) 폴링**
  으로 데드락 회피(notify 놓쳐도 재확인). 이걸로 8/8 안정.
- 채널: `state@0(i32,_Atomic) rc@4 result@8(i64) sql@16`. state: 0=idle/1=request/2=done/3=stop.

**커스텀 JVM VFS — 다중 커넥션 WAL (인메모리 락 기반)**

THREADSAFE 와 무관하게, WAL 은 **VFS 의 shm(wal-index) 메서드**가 있어야 켜진다(WASI 기본엔 없어 `delete` 폴백).
`os_jvm.c`: 기본 WASI VFS 를 복사(파일 I/O 위임)하고 락/shm 만 import 로 빼낸 커스텀 VFS.
- iVersion=2 io_methods + xShmMap/xShmLock/xShmBarrier/xShmUnmap 제공.
- shm 바이트는 **공유 linear memory 의 arena**(JVM 이 malloc 1회로 확보 후 region 분배) → 모든 커넥션이 같은 포인터 = copy-sync 불필요.
- 락/shm-lock 은 **JVM import**(인메모리). `xShmLock` 은 대부분 try-lock 이라 futex 불필요 → flaky 회피.
- 등록: 1회성 export `install_jvm_vfs()` 가 `sqlite3_vfs_register(makeDefault=1)`. (VFS 는 auto_extension 이 아니라 1회 install. auto_extension 은 함수/vtab 등록용)
- import (module "vfs"): lock/unlock/check_reserved/shm_map/shm_lock/shm_unmap. 파일 키 = 파일명 문자열.

진행:
- [x] **Stage 1** (`JvmVfsStage1Test`) — 단일 커넥션이 커스텀 VFS 로 파일 DB 를 열고 `journal_mode=WAL` → **"wal" 진입 성공**(이전 "delete" 폴백 해소). 락/shm-lock 은 permissive.
  - 함정: Chicory `ByteBufferMemory.fill(value, fromIndex, toIndex)` 는 (from,to) 시맨틱 — 길이로 넘기면 음수 범위 OOB.
- [x] **Stage 2** (`JvmVfsLocks` + `JvmVfsLocksTest`) — 실제 인메모리 락 매니저.
  - VFS import 에 **conn(파일 핸들 포인터) 식별자 추가**(파일명만으론 커넥션 구분 불가): `lock(conn,name,level)` 등.
  - 파일 락: SHARED 공존 / RESERVED 단독 / EXCLUSIVE 배타 상태기계. shm 락: 8슬롯 슬롯별 shared(다중)·exclusive(단독).
  - 단위 테스트로 시맨틱 검증 + Stage 1 회귀 통과(단일 커넥션엔 BUSY 없음).
- [x] **Stage 3** (`JvmVfsStage3Test`) — **다중 워커 동시 WAL, 같은 파일.** 목표 달성.
  - 자율 워커(`conn_worker.c`의 `start_bench`/`bench_main`): 각자 파일 열고 `PRAGMA journal_mode=WAL`+busy_timeout 후 INSERT/SELECT 반복. JVM 은 spawn 후 done 플래그 폴링 + 검증.
  - 검증: writer 2(각 50) + reader 1 동시 → 최종 100행 정확, `integrity_check=ok`.
  - `ShmArena` thread-safe(동시 shm_map), `shm_unmap(deleteFlag)` 시 region 비워 다음 세션 0 재초기화.
  - **플래키 해소**: 초기 ~4% 실패(rc=10 SQLITE_IOERR)의 원인은 **워커들이 하나의 `WasiPreview1`(fd 테이블)을
    공유**한 동시 파일 I/O 경합. → **워커마다 독립 WASI** 부여(공유메모리·VFS 락은 공유)로 해결. AOT 경로 10/10 안정.

## 결론
WASM(`wasm32-wasi-threads`) SQLite + Chicory + JVM 보조 커스텀 VFS 로 **순수 JVM 위에서 다중 커넥션 WAL 동시성**을 달성. 네이티브/JNI 없음. (M1 단일 WAL, M2 롤백 다중커넥션, M3 WAL 다중커넥션)

## 6. 라이브러리 구성 (M3 WAL 런타임)

> **기록용.** `conn_worker.c`·채널 워커·`SqliteWalPool` 은 §9.2 park-carrier 모델로 대체되어 없다 — 현재 구성은 §20.

C 측 (`wasm-lib/`, threads 빌드 → `sqlite3-jvmvfs.wasm`):
- `os_jvm.c` — 커스텀 VFS(기본 VFS 복사 + 락/shm 만 import). `install_jvm_vfs()` 로 등록.
- `conn_worker.c` — pthread 워커: 채널 기반(`ch_*`) + 자율 벤치(`start_bench`).
- `thread_shim.c` — wasi-threads 동작 검증용(`spawn_add`).

JVM 측 (`src/main/kotlin/org/example/sqlite/`):
- `JvmVfsLocks.kt` — 파일/shm 인메모리 락 매니저(커넥션별).
- `ShmArena.kt` — wal-index 공유메모리 region 분배(thread-safe).
- `JvmVfsRuntime.kt` — **AOT(`JvmVfsModule`) + 타입드 exports(`JvmVfsModule_ModuleExports`)** 기반.
  공유메모리 + (워커별)WASI + thread-spawn + VFS import 배선 + install. `openDb`/`exec`/`scalar*`/`spawnBench`/`awaitAll` 제공.
- `SqliteWalPool.kt` — WAL 커넥션 풀 (M4).

## 7. WAL 커넥션 풀 (`SqliteWalPool`)

> **기록용.** 지금의 고정 풀형은 `SqliteWal`(§9.1~§9.2), 온디맨드형은 `SqliteDataSource`. 아래 `synchronized(wasi)` 는 §20 에서 `ReentrantReadWriteLock`(`wasiLock`) 으로 바뀌었다.

각 워커 = 파일+WAL 커넥션을 쥔 wasm pthread 스레드(채널 기반). JVM 은 풀에서 워커를 빌려 SQL 제출, 여러 스레드 동시 접근.
```kotlin
SqliteWalPool.open(hostDir, "app.db", size = 4).use { pool ->
    pool.exec("CREATE TABLE t(id INTEGER PRIMARY KEY, tag INTEGER)")
    // 여러 스레드에서 동시에:
    pool.exec("INSERT INTO t(tag) VALUES (1)")   // writer
    pool.queryLong("SELECT count(*) FROM t")     // reader (동시, 첫 컬럼 정수)
    pool.queryText("PRAGMA integrity_check")     // reader (동시, 첫 컬럼 텍스트, 빈 결과→"")
}
```
견고화에 필요했던 4가지 (12/12 안정):
1. **파일 선-생성**: 워커 spawn 전 1회 open+WAL+close (동시 생성 경합 방지).
2. **순차 워커 spawn+warmup**: 워커를 하나씩 띄우고 첫 쿼리로 open 완료 보장 (동시 -wal/wal-index 생성 경합 방지).
3. **writer 직렬화**(`ReentrantReadWriteLock`): WAL 은 writer 1명만 허용. 다중 writer 가 wal-index 를 동시 갱신하면
   공유메모리 가시성 경합으로 **커밋 유실**(Chicory 배리어 한계). writer 직렬화 + reader 동시 허용으로 해결.
4. **BUSY(5) 재시도**: 일시적 락 경합(특히 startup) 흡수.

> 신호 방식: 채널은 **무폴링 블로킹**(req/done 2주소, `start_worker_file_2addr`). JVM 은 `atomicWait(done)` 로
> park, 워커는 `atomicNotify(done)` 로 깨움. 폴링 안 함. (전환 경위·원인은 §8) — 이전엔 `ch_request`+JVM 폴링.

> 한계/주의: 다중 writer 의 진짜 병렬 쓰기는 Chicory 공유메모리 배리어 가시성 한계로 유실 위험 → JVM 에서 직렬화함
> (WAL 의 "writer 1명 + reader 다수" 모델과 일치). 쓰기 처리량보다 동시 읽기 + 안전성을 우선.

> **[2026-06 부하 테스트 — 동시 reader 근본 원인 = WASI fd table thread-safety, 해결됨]**
> `SqliteWalPoolLoadTest`에서 **동시 reader 다수일 때 transient rc=26(NOTADB)/11(CORRUPT)** 재현. 조사:
> - tearing 아님(`TearingProbeTest`: 정렬 int 동시 접근 1e8회 torn=0 — ByteBuffer 정렬 word 접근은 원자적).
> - 스레드 종류 무관(platform/virtual 둘 다 플래키).
> - **진짜 원인 = WASI fd table 의 thread-safety 부재.** `Descriptors`(chicory-wasi)는 `ArrayList`+`TreeSet` 을
>   무동기화로 alloc/free/get → 여러 워커가 한 WASI 를 공유하면 fd 해석이 깨짐(원래 Stage3 IOERR 의 정체).
>   워커별 독립 WASI 우회는 wasi-threads 의미(프로세스당 fd table 1개)와 어긋나고 rc=26 잔존.
> - **해결(정석) = 공유 WASI 1개 + host function 을 `synchronized(wasi)` 로 래핑**(JvmVfsRuntime: `lockedArray`).
>   fd table 을 thread-safe 화하고 wasi 호출을 직렬화(파일 I/O happens-before 도 부수 확보). 워커는 `parent.imports()`
>   로 그 공유 WASI 를 사용.
> - 검증: 동시 reader(readLock) 유지한 채 6w×200 + **8r×400, 18/18 안정**(~6s, maxSeen=1200). 직렬화 불필요.
> - 교훈: rc=26/11 은 wal-index shm 코히런스가 아니라 **fd table 자료구조 경합**이었다(직감 적중).

## 8. JVM ↔ wasm wait/notify 브리지 (조사 결론)

**연결돼 있는가? → 그렇다 (같은 큐).** Chicory 바이트코드 추적:
```
wasm memory.atomic.notify → Shaded.memoryAtomicNotify → Memory.atomicNotify(default) → notify(addr,n)
wasm memory.atomic.wait32 → Shaded.memoryAtomicWait32 → Memory.atomicWait(default)  → waitOn(addr,exp,to)
JVM  mem.notify / mem.waitOn ───────────────────────────────────────────────────────→ 동일 메서드
```
`ByteBufferMemory` 가 주소별 `waitStates`(WaitState monitor)로 구현 → wasm 명령과 JVM API 가 **물리적으로 같은 wait-queue**.
전제: 메모리가 `shared`(`notify` 는 `if(!shared) return 0`).

**[당시 관측 — 아래 추가 검증에서 원인 재진단됨. 결론은 다음 블록 참조]**
- 워커 무한대기(-1) + JVM `atomicWriteInt`+`notify`: 간헐적 hang. (당시 "lost-wakeup/미세 경합"으로 봤으나,
  실제 원인은 **단일 워드 양방향 신호의 wakeup 도둑질**. notify 큐 결함 아님 — 아래 참조.)
- 다중 JVM 스레드 + 다중 wasm 워커: 경합/데드락 관측. (동일 원인.)
- → 당시 임시 결론은 "wasm-only `ch_*` + JVM 폴링". 그러나 **req/done 주소 분리로 무폴링 블로킹이 가능**함이
  아래에서 입증되어, 핫패스도 블로킹으로 전환함.

**[2026-06 검증 — "폴링 없이 가능한가?" 결론: 가능. 단 방향별로 주소를 분리해야 함]**
Chicory 1.7.5 기준 스파이크로 못박음. (초기엔 원인을 "가시성"으로 오진했다가 인터프리터 소스 확인 후 정정)
- **인터프리터 사실확인**: wasm `atomic.load/store` 는 `InterpreterMachine` 에서 `Memory.atomicReadInt`/
  `atomicWriteInt`(= `synchronized(lock(addr))`)로 낮춰진다. **monitor 동기화되므로 가시성 문제는 없다.**
- `FutexBridgeSpikeTest`(순수 JVM, `req`/`done` **두 주소**): 핑퐁 2만 + 6워커, lost-wakeup·stale·herd 0.
- `ConnWorkerBlockingSpikeTest`(실제 브리지, 단일 `state` 워드로 양방향, `wait32(-1)`): **첫 INSERT 에서 교착**
  (@Disabled 보존). 스택: driver/worker 둘 다 `waitOn`, state=1.
  - **진짜 원인 = wakeup 도둑질**: 워커와 드라이버가 **같은 주소(state@0)** 에서 대기. `pendingWakeups` 는
    waiter 종류를 구분 못 하는 단일 카운터라, 드라이버가 워커용 wakeup 을 가로채 소비 → 워커는
    `pendingWakeups==0` 보고 재수면(`waitOn` 은 값 조건을 재검사하지 않음) → state=1 에서 둘 다 영구 대기.
    리눅스 futex 도 동일한 "한 워드 양방향 신호" 함정. **가시성/lost-wakeup 큐 결함이 아니라 채널 설계 버그.**
- **해결(검증됨) — `ConnWorker2AddrSpikeTest`**: 방향별 주소 분리. 워커는 `req@0` 에서만, 드라이버는 `done@4`
  에서만 대기 → 각 주소에 waiter 1종류뿐이라 가로채기 불가. `start_worker_2addr`(req/done/rc/result/sql).
  **-1 무한 대기, 폴링/타임아웃 백스톱 0** 으로: 단일 2001 submits 1.0s(~1940/s), 4워커 2004 submits 0.6s,
  3/3 안정. (인터프리터도 ~2000 submits/s — 느린 게 아니라 교착이었음.)
- **부수 발견 + 수정**: `ch_request`/`ch_await` 도 `state@0` 공유라 동일 취약 → ConnWorkerPoCTest 가 실은
  플래키(2/3 실패)였음. 임시로 `ch_await` 에 5ms 백스톱 적용해 5/5 안정화. **정석 수정은 주소 분리**(req/done).
- **함의(정정)**: 폴링은 필수가 아니다. 함정은 **단일 워드 양방향 신호**다. 핫패스를 무폴링 블로킹으로 가려면
  채널을 req/done 2워드로 설계하면 된다(길 2 = 블로킹을 JVM 밖으로 빼는 것은 별개 선택지로 여전히 유효).
- **적용 완료**: `SqliteWalPool` 핫패스를 폴링→**무폴링 블로킹**으로 전환. `start_worker_file_2addr`(req/done
  bchannel_t) + `submitOnce` 가 `atomicWriteInt(req)+atomicNotify(req)` 게시 후 `atomicWait(done, ...)` 로 블록
  (30s 는 데드락 watchdog, 핫패스 폴링 아님). writer 직렬화(rwl)는 유지. 풀 5/5 + 전체 스위트 그린.


## 9. 스파이크 — 순수 JVM pthread 부트스트랩 (C 워커/재링크 없이)

**질문**: child Instance 를 wasm/wasi 메서드 호출만으로(작은 C 진입점 없이) 견고하게 부트스트랩할 수 있는가?
**답**: 가능. 수동 부트스트랩(~33% 플래키)의 정체는 JVM 이 startArg 를 *위조*해야 했던 것인데, 현재 배포
wasm 은 `--export-all` 이라 그 위조를 libc 에게 시킬 수 있다. (`JvmPthreadBootstrapSpikeTest`)

경로:
1. JVM 이 main 의 **exported `pthread_create(pt, 0, START_IDX=0, key)`** 호출 → libc 가 스택/TLS/musl
   `struct pthread` 를 정석 할당·초기화 → `wasi.thread-spawn`(우리 핸들러) 트리거.
2. 핸들러: child 빌드 시 **child 의 `wasi.thread-spawn` import 슬롯에 "Java 워커 본체" host fn 바인딩**
   (모듈 import 섹션은 불변이라 기존 슬롯 재활용 — 시그니처 (i32)->(i32) 일치, child 는 spawn 안 하므로 안전)
   + **child 테이블 slot 0 에 그 함수 ref `setRef`** → `wasi_thread_start(tid, startArg)`.
3. libc 자식측 초기화 후 `call_indirect(0, key)` → **Java 본체가 정식 wasm pthread 위에서 실행**.
   본체는 child exports 로 SQL 실행, 채널/대기/직렬화는 전부 j.u.c (공유메모리 채널 불필요).
   본체 리턴 → libc thread-exit → `pthread_join` 정상.

함정 2개 (스파이크에서 실측):
- **LLD 테이블은 min=max(=768) 고정** → `grow()` 가 -1 로 조용히 실패. → slot 0(LLD 가 null 함수 포인터
  트랩용으로 예약, 정상 코드는 call_indirect(0) 안 함)을 child 테이블에서만 `setRef` 로 덮어쓴다.
- **기존 견고화 규율은 부트스트랩 방식과 무관하게 그대로 필요**: 동시 spawn(동시 open/WAL/grow)은
  OOB/BufferOverflow/rc=1 로 ~58% 깨짐 → 순차 spawn+warmup 필수. reader-during-write 도 미검증 영역
  그대로(~25% 깨짐) → rwl(write 배타) 시맨틱 유지. 둘 다 적용하면 12/12.

### §9.1 본 구현 — `SqliteWal` + `JvmVfsRuntime.spawnPthread` (main, shipped)

> 이 절의 워커 큐·STOP 센티널·워치독은 §9.2 에서 per-child 락 직접 실행으로 대체됐다. spawn 직렬화는 §20 의 런타임 spawn 락 하나.

**[2026-06-11 — 다중 행/열 (= ResultSet): 코어스닝 materialize, JDBC 선행 조건 완결]**
- 표면: `query(sql, vararg params): List<SqliteRow>` — SqliteConnection / SqliteWal(reader 풀) /
  SqlitePreparedStatement.query() 모두. 코어: Session.decodeRows (queryRows=LRU 캐시 경로 /
  runUserRows=사용자 stmt 경로 공용).
- **코어스닝이 설계의 전부** (§10 sqlite4j 분석에서 예고): 쿼리 1건 = 워커 태스크 1건 = stmt 를 끝까지
  step 하며 전 행 디코드. 효과 3종 — 행당 큐 왕복 0 / 단일 태스크라 **스냅샷 원자**(다른 문장 인터리빙
  불가) / 커서를 워커에 열어두지 않으므로 **공유 큐 워크스틸링과 호환** (lazy 커서였다면 SqliteWal 불가).
  트레이드: 결과 전체가 JVM 힙 — 대형 결과는 LIMIT (문서화). 커서 수명 문제는 발생 자체가 없음.
- `SqliteRow`: 값은 storage class 그대로 (column_type 스위치: INTEGER→Long, FLOAT→Double, TEXT→String,
  BLOB→ByteArray, NULL→null) + 컬럼명 접근(indexOf) + get* 는 sqlite 형변환 근사 (NULL→0/""/빈 배열).
  TEXT/BLOB 디코드는 column_text/blob **후** column_bytes (sqlite 규약) + readString/readBytes
  (StatelessBulkMemory 라 벌크 안전, 임베디드 NUL 도 정확).
- BUSY/PROTOCOL: decodeRows 가 null 반환 → reset 후 **통째로 재시도** (중간 행까지 갔어도 처음부터 —
  부분 결과 노출 없음).
- 검증: `SqliteQueryRowsTest` 5종 — storage class/컬럼명/NULL, 빈 결과+1000행 1태스크, 형변환,
  PS 재바인딩 query, SqliteWal reader 풀 동시 40건. 전체 스위트 그린.

**[2026-06-11 — 바인딩 (= PreparedStatement): 2-레이어, 클로저 일반화의 첫 수확]**
- **레이어 ① vararg (전 표면)**: `execute/queryLong/queryText(sql, vararg params)` (SqliteConnection +
  SqliteWal). 백엔드 = Session.query 에 bindAll 추가 — **LRU 캐시 stmt 그대로 재사용** (바인딩으로 SQL
  텍스트가 상수 → 캐시 적중 100%, "값 보간 시 무한 누적" 문제 자체가 소멸). 실행 후 reset+clear_bindings.
  **워크스틸링 안전**: 캐시 키가 SQL 문자열이라 공유 reader 큐에서 어느 워커가 집어도 자기 stmt 에 적중
  (raw stmt 공유가 아님) — SqliteWal 에 바인딩을 줄 수 있는 유일한 형태.
- **레이어 ② `SqlitePreparedStatement`** (SqliteConnection.prepare, JDBC 대응): 캐시 밖 사용자 소유 stmt.
  - **수명 = Session.userStmts registry**: prepareUser 등록 → finalizeUser(멱등) → 잔존분은 Session.close
    가 일괄 finalize (커넥션 선닫힘 시 누수 없음 + runUser 의 등록 확인이 use-after-finalize 가드 겸함).
    커넥션 close 는 열린 PS 를 markClosed 만 (제출 없음 — STOP 뒤 태스크는 실행 불가).
  - 파라미터는 JVM 쪽에 모았다가 execute 시 **한 태스크로 bind+step(+changes)** — 행당 왕복 1회,
    공유 큐 인터리빙 불가, execute() 가 sqlite3_changes 반환.
- **게스트 버퍼**: bind 는 전부 SQLITE_TRANSIENT(-1) — sqlite 가 호출 중 복사하므로 워커당 성장형 스크래치
  (2배 성장, 워커 전용) 1개 재사용. 정상 상태 malloc 0 유지. scratch(0) 도 유효 포인터 (빈 문자열 ≠ NULL).
- BUSY/PROTOCOL 재시도: runUser 는 reset 후 **전체 재바인딩** (bind 멱등) — run 과 동일 시맨틱.
- 부수 견고화: `drainAfterStop` — STOP 후 큐 잔여 태스크를 30s watchdog 대신 즉시 실패 처리 (stop/SqliteWal.close).
- 검증: `SqlitePreparedStatementTest` 5종 — 전 타입 라운드트립(+빈 문자열=text), 인젝션 차단, 100회 재바인딩
  +영향행수, 수명(이중 close/use-after-close/커넥션 선닫힘), SqliteWal 동시 워크스틸링 바인딩. 전체 스위트 그린.

**[2026-06-11 — SpawnWorkerHandle 무상태화: "위조 spawn vs 진짜 spawn" 을 start_args 에서 직접 판별]**
- 기존: 디스패처가 main 빌드 후 주입받는 `var mainInstance` 로 `instance !== mainInstance` 비교 —
  mutable 주입 + "main 인스턴스 위 guest spawn" 케이스를 위임에서 누락하는 시맨틱 구멍.
- 해소: else 분기(진짜 thread-spawn)에서 받는 v = wasi-libc `start_args*` 를 직접 읽는다.
  **레이아웃 디스어셈블 확정** (`wasi_thread_start`: @0→__stack_pointer, @4→__tls_base;
  `__wasi_thread_start_C`: call_indirect(table[@8], @12) — 즉 {stack@0, tls_base@4, start_func@8, start_arg@12};
  부수 확인: tid 가 (__tls_base+20)+20 atomic.store — 기존 §M3 tid=+40 발견과 일치).
- 판별: **start_func==0 ⟺ spawnPthread 의 위조** — slot 0 은 LLD null-trap 예약석이라 정상 guest 코드는
  null 함수 포인터로 pthread_create 불가 (키/포인터 구분과 같은 값 공간 논증, 휴리스틱 아님).
  fn≠0 만 delegatedSpawns 로 카운트 = "guest 발 진짜 spawn" (main 인스턴스 발이어도 정확).
- ABI 자가 감시: 위조 spawn 의 start_arg@12 는 방금 등록된 worker key (mainLock 직렬화 + 소비는 route B)
  → 매 spawnPthread 가 `containsKey(arg)` hard-check 로 레이아웃 회귀 검증을 겸함. wasi-sdk 업그레이드로
  레이아웃이 틀어지면: fn 오독 → 위임 0 회귀(SqliteWorkerClosureTest) 또는 containsKey 즉발.
- 디스패처는 이제 호출 내용만으로 모든 판별 (불변 객체, 외부 상태 주입 0). 죽은 코드 WorkerPSpawn 제거.
- 검증: 전체 스위트 그린 — 위임 0 방향(SqliteWorkerClosureTest 3종) + sorter 위임 ≥1 방향(SqliteWalTest) 동시 통과.

**[2026-06-11 — SqliteWorker 클로저 일반화 (바인딩/ResultSet/WorkerDB 의 선행 조건)]**
- `SqlTask(sql, isQuery)` 고정형 → **`WorkerTask<T>(fn: (Session) -> T)`** — 워커 본체가 큐에서 꺼내
  자기 Session 에 대해 클로저를 실행하고 결과(타입드 T)/예외를 CompletableFuture 로 회신.
  기존 `submit(sql, isQuery)` 는 `{ s -> s.run(sql, isQuery) }` 편의 오버로드로 유지 — 호출부 무변경.
- `Conn` → **`Session`** (internal 노출): db 를 생성 시 바인딩(open 실패 = 생성 예외), 클로저 표면 =
  고수준 `run`/`exec`/`query` + 저수준 `x`(child exports)/`mem`/`db`/`sqlPtr`/`errmsg`.
  stmt LRU 캐시는 비공개 유지 (외부 stmt 수명은 다음 단계 — sqlite4j SafeStmtPtr 패턴 예정).
- 시맨틱: **한 클로저 = 큐 항목 1개** → 다단계(BEGIN~COMMIT)가 인터리빙 없이 원자적 (공유 reader 큐에서도).
  BUSY/PROTOCOL 재시도는 클로저 전체가 아니라 `s.run` 단위 — 클로저는 비멱등일 수 있어 통재시도 금지.
- 불변식 (기존 그대로): 클로저는 워커 스레드 위 = **자기 child exports 만** (main export 호출 금지 — mainLock 도메인).
- 검증: `SqliteWorkerClosureTest` 3종 — 트랜잭션 커밋/롤백 원자성, raw export 조립(prepare→step 루프→finalize,
  List<String> 반환 = ResultSet 전구체), 클로저 예외 전파 + 워커 생존. 전체 스위트 그린.

**[2026-06-11 — `sqlite3_interrupt` 쿼리 취소 (sqlite4j 분석의 1순위 수확)]**
- 기존 결함: submit watchdog 이 30s 후 예외만 던지고 **실행 중 문장은 워커에서 계속 돌았음**.
- `SqliteConnection.cancel()` → `JvmVfsRuntime.interruptDb(dbPtr)` — sqlite3_interrupt 는 "타 스레드 호출
  안전"이 문서화된 API(db 플래그 쓰기). 실행 중 문장이 rc=9(SQLITE_INTERRUPT)로 즉시 풀리고 커넥션은 재사용 가능.
- 동반 불변식 정리: **main 인스턴스 export 동시 호출 금지**(단일 __stack_pointer) → `mainLock` 으로
  spawn/join/interrupt 직렬화. **pthread_join 은 main 위에서 블로킹**하므로 워커 본체 종료를 JVM 래치
  (`SpawnedWorker.done`)로 먼저 기다린 뒤 join 은 순간 호출 (join 중 cancel 불가 데드락 제거).
  공유 reader 큐의 종료는 "STOP 전부 게시 → done 전부 대기 → join 전부" (STOP 을 누가 집을지 모름).
- 검증: 무한 재귀 CTE 를 cancel 로 ~50ms 내 중단 + rc=9 + 커넥션 재사용, 전체 스위트 그린.

### §10. 생태계 분석 (2026-06-11) — sqlite4j / chicory-redline / ZeroFs

**sqlite4j (roastedroot, xerial 포크)** — 같은 파이프라인(SQLite→wasm→Chicory AOT), 정반대 선택:
THREADSAFE=0·WAL 없음·풀=1·ZeroFs 인메모리(내구성 수동). 대신 **xerial 완전 JDBC 표면 + 테스트 코퍼스** 보유.
상호보완 정확히 합치 — 그들의 한계 3종이 우리의 해결 3종, 우리의 로드맵 3종이 그들의 보유 3종.
- **절단면**: xerial 의 추상 `DB` 클래스 (NativeDB=JNI / WasmDB=단일스레드 Chicory / **WorkerDB=우리** 가능).
  선행: SqliteWorker 태스크의 클로저 일반화 + 행 페치 배치(코어스닝).
- **가져올 것**: ① sqlite3_helpers.c 패턴 — `extern env import 선언 + &취하는 *Ptr() export` 3줄로 콜백마다
  타입드 테이블 슬롯(LLD 가 등재) → UDF/xBusy/xProgress/콜레이션/훅 13종. 우리 slot-0 약탈의 링크타임 정석
  (다음 재링크 1순위). ② sqlite3_interrupt (적용 완료, 위). ③ Online Backup API 사용 패턴(backup_init/step/
  remaining/finish + ProgressObserver). ④ SafeStmtPtr(volatile closed + DB 모니터로 raw ptr 호출 직렬화 +
  이중 close rc 캐시) — ResultSet 작업 동반자. ⑤ userData→Store 레지스트리(우리 workerBodies 와 동형).
  ⑥ WasmDBExports 메서드 집합 = 바인딩/ResultSet 체크리스트. ⑦ 빌드 플래그 후보: --stack-first,
  SQLITE_DEFAULT_MEMSTATUS=0(멀티스레드에서 mem0 뮤텍스 제거 — **적용 완료 2026-06-12**, §성능), -Oz+strip.
- 그들 build.sh 주석에 "THREADSAFE=1 은 wasm 에서 불가" — 우리가 반증 보유 = 업스트림 기여 포인트.

**chicory-redline (실험)** — Chicory AOT 의 드롭인 대체: Cranelift(wasm 으로 컴파일되어 Chicory 위에서
빌드타임 실행)로 **네이티브 머신코드** 생성, FFM(25+)/jffi 로딩, 미지원 플랫폼은 바이트코드 폴백.
- 절단면 동일(Machine/Memory/Table — withMachineFactory 한 줄 스왑 구조). NativeMemory=MemorySegment
  (벌크가 구조적으로 stateless → 함정 3 자연 소멸, StatelessBulkMemory 불요). NativeTable.setRef 존재.
- **단 "Threads 지원" = atomics 인트린식 + shared 플래그 수준** — thread-spawn 없음(원래 임베더 몫 — 우리
  소유물이라 이식 대상), **공유 메모리 다중 인스턴스 실증 없음**.
- **[2026-06-12 보류 — park-carrier 와 구조적 충돌]**: redline export 호출 = FFM 다운콜인데 **JEP 491 은
  synchronized/Object.wait 만 언피닝하고 네이티브 프레임은 여전히 캐리어에 핀**(근본 제약). park-carrier 는
  "caller VT 가 직접 실행하고 블로킹 지점(wasi 락/shm 락/futex)에서 언마운트"가 전제인데, redline 에선 그
  블로킹이 네이티브 프레임 안에서 일어나 언마운트 불가 → 동시 caller > 캐리어(JDBC 풀) 시 **스타베이션/
  스루풋 붕괴** (우리가 JEP 491 채택으로 없앤 실패 클래스의 부활). 피닝 회피로 워커를 플랫폼 스레드에
  돌리면 park-carrier→큐/마샬링 모델 회귀(3.4× 손실). + 네이티브 머신코드 = "네이티브 코드/JNI 없음"
  정체성 충돌. CPU-바운드는 AOT-on-VT 도 #cores 묶임이라 순이득 빈약. **→ 성능 실행엔진 레버는 redline 이
  아니라 Chicory 바이트코드 AOT 자체 최적화/업스트림.** (NativeMemory 의 stateless 벌크는 함정 3 의 독립
  참고점으로만 유효.)

**ZeroFs** — 인메모리 NIO FS (Jimfs 계열 무의존 포트). 우리에겐 "ephemeral 모드" 옵션 후보:
preopen 을 ZeroFs 로 → **공유 :memory: + 완전 WAL 동시성, 디스크 0 접촉** (sqlite4j 의 ":memory: 는
커넥션별 분리" 한계와 우리의 "공유엔 디스크 필요" 한계를 동시 해소). 테스트/캐시 용도. 확인 필요:
chicory-wasi 의 ZeroFs Path 수용(sqlite4j 가 동작 증거), DbOwnerLock 의 tryLock 미지원 시 스킵.

**[2026-06-11 — `DbOwnerLock`: 다중 프로세스 단독 소유 강제]**
- 락 도메인의 정직한 정리: os_jvm 의 xLock 은 **도메인 안(런타임 내) 조율자** (WAL 수명주기 — SHARED 상시
  보유/마지막 close 의 EXCLUSIVE-wal정리/저널모드 전환에 여전히 필수). 도메인 밖(타 프로세스·같은 JVM 의
  중복 런타임)은 무방비였음 — "런타임이 파일을 독점한다"는 운영 전제를 강제할 수단이 없었다 (사실상 우리는
  unix-excl 의 JVM 판인데 독점 강제만 빠진 상태).
- 해소: `DbOwnerLock` — 호스트 JVM 은 진짜 OS 프로세스이므로 `FileChannel.tryLock()` 으로 강제.
  **사이드카(`<db>.jvmlock`)에 거는 이유**: POSIX fcntl 은 "프로세스가 그 파일의 아무 fd 나 닫으면 락이
  풀림" — guest 가 워커 close 마다 DB fd 를 닫으므로 DB 파일 자체의 호스트 락은 증발한다. openRuntime 선획득
  (실패 시 즉시 거부 + 명확한 예외), close finally 해제. 같은 JVM 중복은 OverlappingFileLockException 변환.
- 한계(명시): 비협조적 네이티브 도구(sqlite3 CLI)는 사이드카를 안 보므로 못 막음. 또한 진짜 fcntl 을
  aSyscall[7] 수술(테이블 host fn + pCurrent 덮어쓰기)로 구현해도 **다중 프로세스 공유는 불가** —
  wal-index 가 프로세스 사유(linear memory) 라서 네이티브 측 -shm 파일과 분단됨. 공유가 아니라 배제가 상한.
  (wasi-libc fcntl 소스 확인: F_SETLK/GETLK 는 default→EINVAL, guest 안에서 즉사 — import 로 못 가로챔.
  wasip2/p3 분기에도 락 없음)

**[기각 — unix-excl 로 os_jvm.c/JvmVfsLocks/ShmArena 대체 가설]** (2026-06-11, `UnixExclSpikeTest` @Disabled)
unix-excl(힙 wal-index, 프로세스 내 공유)은 단일 JVM 에 이상적으로 들리지만, **WASI 엔 파일 락 시스콜이
없어** osFcntl(F_SETLK) 경로가 죽어 있음 — unix-excl 은 첫 쓰기의 프로세스 배타 락부터 rc=10. 같은 이유로
커스텀 VFS 의 존재 이유가 재확인됨: os_jvm.c = WASI 에 없는 락/shm 의 호스트(JVM) 대체물.

**[2026-06-11 — JDBC 형 온디맨드 커넥션 + 워커 코어 추출]**
- `SqliteWorker`(internal): 워커 본체(stmt LRU 캐시/PRAGMA/BUSY·PROTOCOL 재시도) 공통 코어 —
  큐를 공유하면 워크스틸링 풀(SqliteWal reader), 전용으로 주면 1:1 커넥션.
- `SqliteDataSource.getConnection()`: **필요할 때마다 워커 spawn** (JDBC DataSource/Connection 형태) —
  spawn 은 DataSource 내부 락으로 직렬화(§9 규율 캡슐화). `SqliteConnection.close()` = STOP+join. 멱등,
  DataSource.close 가 잔여 커넥션 정리.
- **다중 커넥션 동시 writer 재판정: 안전.** 과거 "다중 writer 커밋 유실" 경고는 함정 3(position 레이스) 진단
  전의 측정 — StatelessBulkMemory 이후 4 커넥션 × 50 동시 INSERT, 10/10 유실 0 + integrity ok.
  writer 간 직렬화는 WAL write 락(JvmVfsLocks=JVM 락) + busy 재시도가 담당.
- JDBC 매핑 경로: DataSource→javax.sql.DataSource, SqliteConnection→Connection, execute→Statement.execute.
  다음 단계 = 다중 행/열 ResultSet + 바인딩(PreparedStatement).

**[2026-06-10 후속 — WAL 이론 동시성 달성: reader-during-write 허용, rwl 제거]**
- 재검토 동기: "reader-during-write ~25% 실패" 측정은 **함정 3(벌크 position 레이스) 진단 전**의 것 — 오염된 증거.
- 이론 확인: wal-index 조정 쓰기는 전부 xShmLock(=JvmVfsLocks, JVM synchronized → HB) 아래. 락 없는 헤더 읽기는
  SQLite 체크섬 이중-읽기 + xShmBarrier 가 보호하며, 펜스 체인이 실재함을 바이트코드로 확인:
  `__atomic_thread_fence(SEQ_CST)` → wasm `atomic.fence` → Chicory → **`VarHandle.fullFence()`**.
  stale 읽기는 "조금 오래된 스냅샷" = WAL 정상 동작.
- 변경: SqliteWal 의 RRWL 제거 — writer 직렬화는 "writer 워커 1 + 전용 큐"가 구조적으로 보장, read 는 write 와 겹침.
- 실측: 부하 테스트(6w×200 + 8r×400, 진짜 겹침) 추가. 1차 19/20 — 실패 1회는 **rc=15(SQLITE_PROTOCOL)** =
  wal-index 가동 중 WAL 락 프로토콜 내부 재시도(~100회) 고갈. 손상 아님(트랜잭션 시작 전 실패, 재시도 안전).
  증폭 요인: 내부 재시도 sleep(poll_oneoff)이 synchronized(wasi) 를 잡고 자서 타 워커 I/O 까지 직렬화(콘보이).
  → rc=15 를 BUSY 와 같은 재시도 집합에 추가 후 **20/20 + 전체 스위트 그린**.
- ~~남은 개선 후보: poll_oneoff 를 wasi 락에서 면제~~ → **실측 후 기각** (2026-06-10): 이득 0 (sleep 은 정상상태
  희귀 경로라 평균에 안 보임). 당시 rc=26 1/5 도 관측됐으나 **이후 전역 락에서도 1회 발생** — 면제 탓이 아닐
  가능성 높음(아래 유령 항목). 어쨌든 이득이 없어 전체 직렬화 유지.

**[해소 — rc=26(NOTADB) 유령: 함정 3 의 마지막 두 서식지]** RW-락 실험이 증폭기가 되어 원인 확정 (2026-06-10):
- **(b) 우리 쪽**: vfs import 의 `cstr`(=readCString, 벌크) + `ShmArena.map` 의 `fill`(벌크) — **wasi 락 밖**에서
  매 lock/shm_lock 마다 실행되어, chicory-wasi fd I/O 의 벌크 마샬링과 같은 64KB 페이지에서 position 레이스.
  ← 전역 락에서도 ≤2% 발생했던 이유. **단건 absolute 루프로 수정 완료.**
- **(a) chicory-wasi 내부**: fd_read/fd_write 가 결과를 **벌크 Memory.write(position 기반)** 로 마샬링 —
  RW-락으로 데이터플레인을 동시화하면 커넥션들의 버퍼가 페이지 충돌 (RW-락 + (b)수정 후에도 rc=26 즉시 재현
  으로 확정). 외부에서 수정 불가 → **전역 배타(wasiLock.write) 원복.** random_get/environ_get 도 벌크 결과
  쓰기라 무락 금지(일괄 배타).
- 검증: 전역 배타 + (b) 수정으로 6/6 + 전체 스위트 그린. `Rc26ReproTest`(@Disabled) 보존.

**[해소 — `StatelessBulkMemory` 로 함정 3 근원 수술 + WASI RW-락 복원]** (2026-06-10)
- `StatelessBulkMemory`: ByteBufferMemory 위임 래퍼. 벌크 write/readBytes/fill + 벌크 경유 default
  (2-인자 write, read/writeString, read/writeCString)를 **단건 absolute(writeLong/readLong/writeByte) 합성**으로
  오버라이드 — 페이지 position 불변. 단건/atomic/wait-notify/grow/copy(arraycopy)/init 은 inner 위임.
  주의: Kotlin 위임은 default 메서드도 inner 로 포워딩 — 벌크 경유 default 전부 가로채야 함.
- 효과: chicory-wasi fd I/O 벌크 마샬링이 동시 실행돼도 안전 → **RW-락 복원** (path_open/fd_close/fd_renumber 만
  배타, 데이터플레인 readLock, clock/random 등 무락). 이전 A/B 에서 즉시 깨지던 조합이 **15/15 + 전체 그린.**
  AOT 머신도 Memory 인터페이스 경유 확인(캐스팅 CCE 없음).
- **정직한 수치**: IO-헤비 1.76~1.87s — 전역 배타(1.73~1.86s) 대비 **이득 ~0.** 이 워크로드에선 OS 파일 캐시
  덕에 pread 가 ~µs 라 wasi 락이 병목이 아니었음(지배 비용 = wasm 실행). RW-락의 가치는 처리량이 아니라
  (1) 콘보이 제거(sleep 이 readLock — I/O 비차단), (2) 진짜 I/O-바운드(콜드캐시/대형 DB) 헤드룸,
  (3) 함정 3 클래스의 근원 제거(SqliteWal 의 byte-loop 우회도 이제 선택사항).
- Chicory 업스트림 이슈 후보 통합: shared memory 에서 bulk accessor 의 position 사용 (함정 3 = rc=1/26 의 공통 근원).

**[2026-06-10 성능 — 진짜 병목 2개 제거: 부하 테스트 5.7s → ~0.3s (~19×, ~14.6k ops/s)]**
- **`PRAGMA synchronous=NORMAL`** (워커 open 시): WAL 공식 권장 조합. FULL 은 커밋마다 fsync —
  1200 INSERT × fsync(수 ms, synchronized(wasi) 통과) ≈ 베이스라인 5.7s 의 대부분. NORMAL 은 checkpoint 에서만
  sync. 정합성 동일, 정전 시 마지막 커밋 유실 가능성만 트레이드.
- **prepared statement LRU 캐시** (워커당, sql→stmt, 상한 64): 반복 SQL 의 파싱/플래닝 제거. prepare 1회 후
  reset+step 재사용(finalize 대신 reset). 스키마 변경은 prepare_v2 내부 재컴파일이 흡수. 다중 문장(';')은
  sqlite3_exec 폴백. **상한 필수** — 바인딩 API 가 없어 값 보간 시 SQL 이 전부 고유 → 무제한이면 stmt 가
  wasm 메모리에 무한 누적. 초과 시 LRU finalize.
- 검증: 부하(6w×200+8r×400, reader-during-write) 0.26~0.37s × 12/12 + 전체 스위트 그린.

- `JvmVfsRuntime.spawnPthread(body: (JvmVfsModule_ModuleExports) -> Unit): Int` — 위 메커니즘을 런타임에 내장.
  thread-spawn 핸들러가 child 빌드 시 (a) child 의 thread-spawn import 슬롯에 본체 디스패처 바인딩,
  (b) `w.table(0).setRef(0, spawnFuncIdx, w)`. `pthreadCreate(pt, 0, 0, key)` 호출 → 본체 리턴 시
  libc thread-exit → `joinPthread(t)`. **하이브리드 디스패처**: 인자가 등록된 워커 키(작은 정수, 소비 즉시 제거)면
  Java 본체, 미등록 값(= child 내부 pthread_create 의 start_args 힙 포인터)이면 **진짜 spawn 위임** —
  `PRAGMA threads>0` sorter 보조 스레드도 동작(값 공간 분리라 휴리스틱 아님, `delegatedSpawns` 로 관측 가능).
  단 sorter 는 PMA 를 임시 파일로 스필하므로 게스트에 temp 경로 필요 → `SqliteWal.open` 이 `/tmp` preopen
  (hostDir/.tmp) 제공 (없으면 SQLITE_IOERR=10). 검증: 20만 행 + threads=4 + cache_size 축소 + CREATE INDEX →
  위임 ≥1 + integrity ok, 10/10.
- `SqliteWal.open(hostDir, file, readers)` — writer 워커 1(전용 큐) + reader 워커 N(**공유 BlockingQueue**
  — 유휴 워커가 집어가므로 borrow/return 불필요). caller: exec=writeLock / query*=readLock (검증 시맨틱),
  완료는 CompletableFuture(30s watchdog). 종료: STOP 센티널 + pthread_join (검증된 정상 종료).
- **함정 3 (실측, 원인 확정): Chicory 1.7.5 `ByteBufferMemory` 벌크 read/write 는 공유메모리에서 thread-unsafe.**
  증상: 부하 중 간헐 rc=1 "near \"���\": syntax error" (3/12) — cstr 버퍼의 첫 바이트들이 깨짐.
  - **무죄 판명**: dlmalloc — 디스어셈블로 확인한 스핀락(`i32.atomic.rmw.xchg`+`atomic.store`+sched_yield)이
    Chicory 주소별 모니터(`lock(addr)` → `synchronized`) 위에서 상호배제·HB 모두 성립. malloc/free 자체는 건전.
  - **진범**: JVM API 의 벌크 `write(addr, byte[])`/`readBytes`(=`readCString`) 가 공유 64KB 페이지
    ByteBuffer 의 **`position()` 상태를 변경 후 relative put/get**. 두 스레드가 같은 페이지에 동시 벌크 접근
    → position 을 서로 덮어 바이트가 상대 오프셋에 쓰임. (벌크 read 의 position 변경도 동시 write 를 오염)
  - **malloc churn 의 역할 = 배치 증폭기**: 4 워커의 소형 cstr 가 같은 smallbin → **같은 64KB 페이지**에 모여
    동시 벌크 접근 확률을 끌어올림. 고정 버퍼가 효과 있던 1차 이유도 락이 아니라 sqlite warmup 할당이 사이에
    끼며 버퍼들이 다른 페이지로 흩어진 것 — 즉 **레이아웃 운이지 구조 보장이 아니었음**.
  - **안전/위험 구분 (바이트코드 확인)**: 안전 = 단건 writeByte/read(absolute put/get), wasm load/store,
    `memory.copy`/`fill`(System.arraycopy), atomic 연산. 위험 = JVM 벌크 write/readBytes/readCString.
  - **구조적 해소**: 부하 중 JVM 쪽 접근을 **단건 absolute 만** 사용 (sqlPtr=writeByte 루프, cstring=read 루프)
    + 워커당 고정 SQL 버퍼(부하 중 JVM 발 malloc 0). 15/15 + 전체 스위트 그린.
  - 비고: wasm 내부 SQLite(memcpy 629곳 = memory.copy)가 멀쩡했던 이유 = arraycopy 기반 stateless.
    C 채널 풀(§7)이 안정였던 이유도 동일 — 채널 벌크 write 는 페이지가 분리돼 있었고 단건 atomic 위주.
    Chicory 업스트림 이슈 후보 (shared memory 에서 bulk accessor 의 position 사용).

함의: conn_worker.c 재링크 없이도 다중 WAL 워커 가능 — 워커 본체가 Java 라 BUSY 재시도/래치/풀까지 JVM
코드로 표현된다. 단 wasm 재빌드 시 `--export-all` 유지(pthread_create/테이블 export)가 전제. C 채널 워커
(§7)와 동등 성능인지는 미측정(채널 마샬링 vs export 재진입 오버헤드 트레이드오프).

## §11. JDBC 어댑터 — `modules/sqlite-jdbc` (sqlite4j 벤더링 + WorkerDB) [2026-06-11]

§10 절단면 분석의 실행: xerial 포크인 sqlite4j(Apache-2.0, 라이선스 보존 `LICENSE.sqlite4j`)의 main 소스
53파일을 벤더링하고, 그들의 wasm 구현(core/wasm/ 7파일 + WasmDB/WasmDBFactory + ZeroFs 의존)을 우리
워커 아키텍처로 **통째 교체**. 패치는 3파일뿐: SQLiteConnection(팩토리 참조 2곳), SQLiteJDBCLoader
(version()), + 신규 WorkerDB/WorkerDBFactory. 패키지는 업스트림 그대로(org.example.sqlite.jdbc) —
테스트 코퍼스 무수정 이식 + 업스트림 diff 추적용. URL prefix 도 그들 그대로 `jdbc:sqlite:`.

**3층 구조:**
```
modules/sqlite-jdbc  WorkerDB (xerial DB 절단면, Java — package-private abstract 구현 제약)
                     └ 벤더링 jdbc3/jdbc4/core (CoreStatement/ResultSet 가 step/column 단위 호출)
modules/sqlite       WorkerDbPort (공개 포트: raw op 1건 = 워커 태스크 1건)
                     └ WorkerDbRuntimes (파일 canonical 경로별 런타임 refcount 공유 — DbOwnerLock
                       "파일당 런타임 1개" 강제와 양립. :memory: = 글로벌 런타임 1 + 워커별 사유 DB)
                     └ SqliteWorker.Session (기존 코어 그대로: userStmts registry/bindOne/스크래치)
```

**설계 결정 — 포트는 의도적으로 잘다 (step 1회 = 태스크 1건):** JDBC 는 한 커넥션 위에 열린 ResultSet
여러 개가 **교차로 step** 할 수 있어 (스모크의 twoOpenCursors 테스트), 코어스닝을 포트에 넣으면 이
시맨틱이 깨진다. 코어스닝은 우리 네이티브 표면(query→List<SqliteRow>)이 이미 보유 — JDBC 쪽 성능이
필요해지면 벤더링된 CoreResultSet 내부 최적화로(우리가 소스를 소유하므로 가능). rc=15(PROTOCOL)는
포트 step 이 흡수(xerial 이 모르는 코드), BUSY(5)는 busy_timeout 내부 sleep 의 몫이라 그대로 통과.

**같은 파일 = 자동 다중 커넥션 WAL**: JDBC 커넥션들이 같은 파일을 열면 WorkerDbRuntimes 가 런타임을
공유 → 각 커넥션이 그 위의 워커가 됨 (reader 동시 + writer WAL 락 직렬화 — 기존 검증 그대로 적용).

**미지원 (SQLFeatureNotSupported 스텁)**: UDF(create_function/result_*/value_*)/콜레이션/busy_handler/
progress/커밋·업데이트 훅 — 전부 wasm→JVM 함수 포인터가 필요 = **helpers.c 패턴 재링크** (§10 ①,
다음 재링크 1순위). backup/restore/serialize/deserialize 도 보류 (Online Backup API 자체는 export 존재).

**검증**: `JdbcSmokeTest` 5종 — 파일 CRUD+PS+RS(+NULL/wasNull/비ASCII), :memory: 커넥션별 분리,
같은 파일 2커넥션(공유 런타임)+재오픈, 트랜잭션 commit/rollback, **한 커넥션 커서 2개 인터리빙**.
기존 :modules:sqlite 스위트 50개 회귀 그린. 다음: xerial 테스트 코퍼스 38파일 이식.

### §11.1 xerial 테스트 코퍼스 이식 — 그린 (2026-06-11)

29파일(콜백 테스트 8파일 + WasmDBHelper 제외) 무수정 이식 → **386 테스트 0 실패** (skip 19 = 업스트림
자체 skip + 우리 @Disabled 3). 첫 실행 13 실패의 해소 내역:

- **open-flags 구현** (6건): `sqlite3_open_v2` 경로 신설 — Session(openFlags) + spawn/port/Runtimes
  전달. WorkerDB._open 이 SQLiteOpenMode 비트 처리: READONLY → open_v2(1) (워커 PRAGMA 의 WAL 거부는
  무해), CREATE 없음+파일 없음 → "Database file doesn't exists", CREATE+부모 없음 → createDirectories
  (실패 시 "Failed to create db file").
- **rc 보존 예외** (1건): `SqliteNativeException(rc)` 신설 — openDb/Session open 실패가 rc 를 갖고
  전파, WorkerDB.call() 이 cause 체인에서 찾아 `DB.newSQLException(rc)` 로 → "[SQLITE_CANTOPEN]...".
- **spawn 즉시 실패**: 워커 open/warmup 예외를 failure 홀더로 — 30s 워치독 대기 없이 원인 그대로 전파
  (+ 실패 pthread join 정리).
- **SQL 버퍼 성장형** (1건): Session 고정 4096 → 2배 성장 (pp 슬롯 분리). DBMetaData 류 5KB+ SQL 수용.
- **extended result code** (2건): 전역 활성화 대신 WasmDB 와 같은 방식 — port.step/exec 이 오류 시
  **같은 태스크 안에서** sqlite3_extended_errcode 조회 (19 CONSTRAINT → 2067 CONSTRAINT_UNIQUE).
  modules/sqlite 네이티브 표면의 rc 시맨틱은 불변.
- **@Disabled 3건 (의미적 불일치 — 우리가 옳은 케이스)**: TransactionTest.locking/secondConnMustTimeout
  은 rollback journal 전제(open reader 가 writer 를 막음/begin immediate 가 reader 를 막음) — 상시 WAL
  에선 불간섭이 정답. SQLiteJDBCLoaderTest.function 은 UDF (helpers.c 재링크 후).
- **32-동시-DB OOM** (1건): 런타임당 공유 메모리 초기 32MB × 32 — 테스트 힙 4g 로.
- **부수 — DbOwnerLock 사이드카 삭제**: close 시 "락 보유 중 삭제→해제" + acquire 의 **토큰 왕복
  재검증**(락 획득 후 자기 fd 에 난수 기록 → 경로 재오픈 재독 — 불일치/ENOENT = 고아 inode → 재시도)
  으로 삭제/재생성 레이스를 닫음. 사용자 디렉터리에 .jvmlock 잔재 없음 (Windows 는 잔존 가능, 무해).

남은 갭(전부 콜백 = helpers.c 재링크 1건으로 수렴): UDF/콜레이션/busy_handler/progress/커밋·업데이트
훅 + backup/serialize. 코퍼스 중 제외한 8파일이 그대로 재링크 후의 수용 테스트가 된다.

**[2026-06-11 저녁 — 워커 detached 전환: pthread_join 을 JVM Thread.join 으로 대체]**
- 동기: pthread_join 이 main 인스턴스 위에서 블로킹하는 것이 §9.1 불변식 3종("done 래치 후 순간 호출" /
  mainLock 의 join 직렬화 / cancel-중-join 데드락 회피)의 공통 근원이었다.
- 관찰 (제안: 사용자): **워커 VT 의 `Thread.join` 이 pthread_join 과 동등한 보장을 공짜로 준다** —
  VT 는 wasi_thread_start 가 디스패처를 거쳐 완전히 리턴한 뒤에야 죽으므로, "guest exit 경로(dtor 루프/
  detached 자원 해제/tid clear) 완료"가 VT 종료에 포함된다. done 래치(본체 finally)보다도 강한 순서.
- 전제 확인: joinable 에서 join 의 실질 역할 = 스택/TLS 해제뿐 → detached 면 libc 자가 정리.
  wasi-libc detached exit 경로의 `free` 호출(__wasi_thread_start_C 1b1149, detach_state cmpxchg 분기)
  디스어셈블로 확인. 마지막 notify 는 wasi_thread_start asm 이 값 스택만으로 수행(스택 해제 후 안전).
- 장애물: pthread_detach 가 wasm 에 없었음 — sqlite 가 안 써서 링커 GC 로 제거(--export-all 은 살아있는
  심볼만). musl pthread_attr_t 위조(detach@12)는 또 하나의 ABI 의존이라 기각 → **재링크 1호**:
  `wasm-lib/helpers.c` 신설, `__attribute__((used)) void *keepalive[] = { &pthread_detach }` 로 부활.
  (이 파일이 §10 ① 콜백 테이블의 grow 지점 — extern import + ptr-export 패턴 주석으로 명시)
- 구현: spawnPthread(detached=true) → 생성 직후 pthread_detach (mainLock 안). SpawnedWorker.pthread →
  **SpawnedWorker.thread**(VT, 본체가 self 캡처). stop/SqliteWal.close/spawn 실패 경로의 joinPthread →
  thread.join. joinPthread API 는 보존 (스파이크 + 게스트 내부 sorter join 은 원래 무관).
- 부수 효과: 본체 예외가 wasm 프레임을 뚫고 나가도(이론상) joinable 처럼 join 영구 블록으로 안 이어짐 —
  detached 는 자원 누수로 강등 (더 안전한 실패 모드).
- 빌드 출처 정리: shipped wasm 이 구 SDK 산출물이었음이 재빌드에서 드러남(비변경 sqlite3.wasm 도 해시
  상이) → wasi-sdk-33 산출물로 양쪽 통일, 자기 재현성(동일 입력 → 동일 md5) 재검증.
- 검증: :modules:sqlite 50 + :modules:sqlite-jdbc 386 전부 그린 — 코퍼스가 커넥션 수백 회 open/close 라
  detached exit(자가 스택 해제) 처닝 검증을 겸함.

**[2026-06-11 저녁 — 부트스트랩 body 전달을 ScopedValue 2단으로 (workerBodies 키 프로토콜 제거)]**
- 동기 (제안: 사용자 — "VT 당 child 인스턴스가 고정이면 스레드 스코프 상태가 맞지 않나"):
  body 전달의 "맵 + 증가 키 + start_arg 키 왕복 + 값 공간 분리 논증"이 전부 스레드/스코프 구조로 대체 가능.
- 성립 근거: route A(thread-spawn 호스트 호출)는 `pthread_create` export 호출 **안에서 caller 스레드에
  동기로** 발생 → spawnPthread 의 ScopedValue 바인딩이 정확히 route A 까지만 보인다.
- 프로토콜: PENDING_BODY(spawnPthread→route A, caller 스레드) → 평범한 클로저 캡처(route A→runnable)
  → WORKER_BODY(워커 VT, **one-shot** AtomicReference) → route B 가 getAndSet(null) 소비.
  **one-shot 이 핵심**: sorter 의 pthread_create 는 본체 실행 중 = WORKER_BODY 스코프 안에서 디스패처로
  들어오므로 "바인딩됨"만으론 route B 와 구분 불가 — "이 VT 의 첫 진입만 본체"가 정확한 시맨틱.
- 효과: workerBodies/nextWorkerKey 삭제, start_arg 는 ARG_SENTINEL 상수(레이아웃 자가 검증은 유지 —
  arg@12==SENTINEL). "본체는 반드시 그 스레드에서 동기 실행" 불변식이 ScopedValue 의 스레드·스코프
  한정성으로 구조화. 콜백(다음 단계) 디스패치는 이것과 무관하게 **user_data 레지스트리**로 간다 —
  콜레이션이 sorter(손자 VT, 스코프 밖)에서 호출될 수 있어 스레드 스코프는 그쪽엔 틀린 도구 (대화 기록).
- 검증: 전 스위트 50+386 그린 — 위임 0(위조 spawn 의 one-shot 소비)과 sorter 위임 ≥1(스코프 안 진짜
  spawn 의 route A 낙하) 양방향 회귀 포함.

### §11.2 콜백 13종 (UDF/콜레이션/훅) — 코퍼스 422 그린 (2026-06-11 저녁)

§10 ① 의 실행 — **재링크 2호**: helpers.c 에 sqlite4j sqlite3_helpers.c 와 같은 이름의 env import 13종
(xFunc/xStep/xFinal/xValue/xInverse/xDestroy/xCompare/xDestroyCollation/xBusy/xProgress/xCommit/
xRollback/xUpdate) + 주소 취하는 *Ptr() export. LLD 가 import 에 타입드 테이블 슬롯을 등재한다.

**배선 (modules/sqlite):**
- `JvmCallbacks` (런타임당 1): kind 별 레지스트리, 키 = AtomicInteger(1부터 — NULL 회피). 디스패치
  키가 **user_data** 인 이유: 콜레이션은 sorter VT(워커 ScopedValue 스코프 밖)에서도 호출 — 스레드
  무관 통로는 sqlite 가 끼워 주는 user_data 뿐 (대화 분석 그대로).
- `CallbackEnv`: **호출 인스턴스**의 exports/mem 파사드 (value_*/result_*/문자열 디코드, chicory 비노출).
  콜백 안의 value/result 는 wasm step 한가운데서의 **재진입 export 호출** — C 호출 규약상
  __stack_pointer 유효(중첩 C 호출과 동일), sqlite4j 가 같은 방식으로 실증. **큐 제출 금지** (자기
  큐 = 데드락). 인스턴스→Env 는 WeakHashMap 캐시 (워커 churn).
- 등록은 port 워커 태스크 (create_function_v2/window/collation_v2/busy/progress/hook — cbPtrs 슬롯 전달).
  xDestroy/xDestroyCollation 가 sqlite 의 destructor 채널 → 교체/close 시 레지스트리 자동 해제.

**WorkerDB**: UdfAdapter(xerial Function 에 context/value/args 주입 — WasmDB 디스패치 미러), value_* 는
activeEnv.deref(argv+4i) 경유, destroy 는 같은 name+nArgs 로 NULL 재등록(저장한 nArgs 사용 — sqlite4j 의
nArgs=0 고정보다 정확). 훅 키는 _close 가 해제+0 (WasmDBHelper 가시성 계약).

**잡은 함정 2개:**
1. **DB 모니터 데드락** (ListenerTest 4건 hang): caller 가 `DB.execute`(synchronized) 안에서 step 결과를
   기다리는 동안, 워커의 xUpdate/xCommit 콜백이 `onUpdate/onCommit` 의 synchronized(this) 복사에서 대기.
   sqlite4j 는 단일 스레드(콜백 = 호출 스레드, 재진입 모니터)라 안전했던 코드 — 우리는 모니터 보유자 ≠
   콜백 스레드. → 벤더링 패치: 리스너 집합 CopyOnWriteArraySet + 무모니터 순회. **"caller 가 DB 모니터를
   쥔 채 워커를 기다리는 동안 콜백이 그 모니터를 원하면 죽는다"** — 콜백 경로에 DB synchronized 금지가
   우리 아키텍처의 신규 불변식.
2. 훅 키 수명: conn.close 후 키 0 계약(코퍼스 helper 검증) + setHandler(null) = 해제 처리.

**검증**: 코퍼스 8파일 복원(UDF/UDFCustomError/Collation/BusyHandler/Progress/Listener + WasmDBHelper
캐스트 패치) + SQLiteJDBCLoaderTest.function @Disabled 해제 → **422 테스트 0 실패** (skip 21 = 업스트림
자체 + 저널 시맨틱 2). :modules:sqlite 50 그린 (스파이크 자체 배선에 env 스텁 13종 추가).

남은 미지원: backup/restore/serialize/deserialize — **콜백 불필요** (sqlite3_backup_*/serialize 직접
API + JVM 쪽 관찰자), BackupTest/SerializeTest 2파일이 수용 테스트. 그 외 xerial 표면 전부 동작.

### §11.3 backup/restore/serialize — 코퍼스 437 그린, xerial 표면 완전 동등 (2026-06-12)

콜백 불필요 그룹의 구현 + 디버깅 기록. BackupTest 4 + SerializeTest 11 복원 → **코퍼스 437 테스트 0 실패**.

**구현 (포트, 전부 직접 API):**
- backup/restore: 게스트는 preopen 밖을 못 보므로 **guest "/tmp" 중계 + 호스트 복사** (sqlite4j 가
  ZeroFs↔호스트로 하던 것과 동형). :memory: 글로벌 런타임에 "/tmp" preopen 신설 (xerial 시맨틱:
  메모리 커넥션도 파일로 backup 가능해야 함). 루프는 WasmDB 미러 (step(pagesPerStep) → observer →
  BUSY/LOCKED 재시도 nTimeout → finish → 최종 rc = extended errcode).
- **backup dest 는 DELETE 저널로 변환**: 우리 워커가 소스를 WAL 강제 → backup 이 헤더까지 복사해
  dest 도 WAL 플래그 → WAL 이미지는 sqlite3_deserialize 불가. finish 후 PRAGMA journal_mode=DELETE.
- open 시맨틱 정합: backup dest 부모 미존재 = CANTOPEN (mkdir 안 함 — sqlite3_open 동일),
  restore 소스 미존재 = CANTOPEN (생성 금지). prepare 실패도 SqliteNativeException(extended rc)로
  — 손상 DB 의 [SQLITE_NOTADB] 매핑 (testErrorCorrupt).

**함정 4 (신규 — 힙 오염 디버깅): malloc 계열 혼합 금지.**
- 증상: SerializeTest 가 통째로 행 — caller 는 dlmalloc 안에서 RUNNABLE 무한 스핀, 워커는
  sqlite3_finalize→sqlite3Realloc→mem0 뮤텍스 futex 대기. 보유자 없는 유령 락처럼 보임.
- 진단 경로: jcmd Thread.dump_to_file (가상 스레드 포함) → wasm 프레임 func 인덱스를
  wasm-objdump 이름으로 역해석 (func_2761=dlmalloc, func_124=sqlite3Realloc, func_94=pthreadMutexEnter).
- **근원**: deserialize 의 FREEONCLOSE 버퍼를 libc malloc 으로 할당 — sqlite 는 sqlite3_free 로
  해제하는데, 이 빌드의 sqlite3_malloc 은 8바이트 크기 헤더를 앞에 두므로 sqlite3_free(p) 가
  **p-8 을 해제** → dlmalloc 청크 메타데이터 오염 → 이후 free-list 포인터가 정적 데이터(락 워드)까지
  scribble → "보유자 없는 락" + malloc 무한 스핀. serialize(flags=0) 역방향(sqlite3_malloc 버퍼를
  dlfree)도 동일 버그의 거울상. 첫 오염은 testErrorCorrupt 의 {1,2,3} deserialize — 폭발은 한참 뒤
  (전형적 힙 오염 지연 발화).
- **수정 = 경계 규율**: sqlite 에 소유권을 넘기는 버퍼는 sqlite3_malloc64, sqlite 가 준 버퍼는
  sqlite3_free. **불변식: wasm 힙에서 libc malloc/free 와 sqlite3_malloc/free 를 절대 섞지 않는다.**
- 비고: sqlite4j 도 lib.malloc 으로 같은 패턴인데 무사한 이유는 빌드 플래그 차이로 추정
  (HAVE_MALLOC_USABLE_SIZE 면 헤더 없음) — 업스트림 확인 가치. 우리는 export 가 양쪽 다 있으므로
  올바른 짝을 쓰는 것으로 종결.

**검증**: SerializeTest 11(행 → 29s 그린)/BackupTest 4 + 전체 코퍼스 437 + :modules:sqlite 50 그린.
**이로써 xerial DB 추상 표면의 전 메서드가 동작** — 남은 스텁 0.

## §9.2 park-carrier 실행 모델 — 큐 마샬링 제거 (2026-06-12, 제안·1차 구현: 사용자)

워커 실행 모델 교체. **wasm pthread 는 잠든 정체성 캐리어이고, export 호출은 caller 스레드가 직접 한다.**

**핵심 통찰**: wasm pthread 의 정체성(스택/TLS/tid)은 **인스턴스의 globals**(__stack_pointer/__tls_base)
에 있지 JVM 스레드에 있지 않다. park 된 wasi_thread_start 프레임은 정지 상태라, caller 가 push 하는
프레임은 그 아래에 쌓였다 정확히 복원된다 — child 당 직렬화(per-child ReentrantLock)만 지키면
어느 JVM 스레드든 child exports 를 직접 부를 수 있다.

**프로토콜 (SpawnWorkerHandle 상태기계):**
- Phase1 (route A — caller 스레드, pthread_create 안): child **eager 생성** + 트램펄린 패치 + exports
  를 caller 에 회신, VT 예약. **무예외 구간** — libc 가 __tl_lock 보유 중이라 Java 예외가 wasm 을
  관통하면 락 고아 (실패 = 음수 반환 → pthread_create 가 EAGAIN). eager 생성이 안전한 이유:
  인스턴스 생성 = 자기 전용 globals/table 초기화뿐 (공유메모리 passive segment 는 1회 가드).
- Phase2 (route B — 워커 VT, call_indirect slot 0): pthread_detach(self) → childStarted 회신 →
  **shutdown 까지 park 루프** (spurious wakeup 안전 — park 1회는 가짜 기상 = 워커 무작위 사망).
- 진짜 spawn(sorter): 스코프 미바인딩 → lazy 생성 (Phase2 VT 는 park 중이라 spawn 불가,
  caller 실행 중 sqlite 발 spawn 은 바인딩 없음 — 상태기계가 구분 종결).
- **불변식: eager 생성 OK / eager 호출 금지** — wasi_thread_start 전엔 child 의 SP/TLS 가 모듈
  기본값이라 exports 호출이 main 스택을 짓밟는다. 종료 = shutdown set → unpark → **VT join**
  (= libc detached exit 완료 — closeChild).

**SqliteWorker** = ChildModule + Session + per-child 락: `run(fn)` 이 caller 스레드에서 직접 실행.
큐/WorkerTask/future/30s 워치독/STOP 센티널/drainAfterStop 전부 삭제 — spawn 실패도 동기 전파
(래치 워치독 불필요). SqliteWal 은 reader 풀(LinkedBlockingQueue<Worker> 빌림/반납 = 워크스틸링 동치),
JDBC 포트는 submit=run. 콜백은 caller 스레드 재진입 — sqlite4j 와 같은 모니터 시맨틱이 되어
§11.2 의 "콜백 경로 DB synchronized 금지" 제약이 구조적으로 완화 (COW 패치는 그대로 둠).

**전환이 드러낸 숨은 버그 2개** (구 큐 모델에선 워커 VT uncaughtHandler 가 조용히 삼킴):
1. WorkerDB._close 가 훅 키를 sqlite3_close **전에** 해제 — close 의 정당한 롤백 훅(열린 tx)이
   "미등록 key". → 순서 교정: guest close 후 키 해제.
2. close 유발 롤백이 리스너에 전달되고 있었음 — 업스트림 WasmDB._close 는 close 전에 리스너
   집합을 비운다 (close-rollback 은 무전달 시맨틱). → 미러.

**성능 (자연 벤치, 코퍼스)**: SerializeTest(100k INSERT 루프 — fine-grained 핫케이스) 28.8s → **8.4s
(3.4×)**. per-op 마샬링(~µs park/unpark+future)이 락 1회(~ns)로.

**후속 (같은 날, 제안: 사용자) — 핸드셰이크를 future 3개로**: latch/Consumer/Thread/unpark 배관을
`Phase1{exports(@Volatile, route A 동기 회신), started(CF), shutdown(CF), lifetime(CF=runAsync)}` 로 대체.
- Phase2 의 잠들기 = `shutdown.join()` — **CF 는 가짜 완료가 없어 spurious wakeup 면역이 구조화**
  (park 루프/AtomicBoolean/Thread 참조 소멸).
- `lifetime`(VT 수명 future) 이 **워커 VT 예외의 전파 채널**: closeChild 의 get 으로 표면화 +
  whenComplete 로 started 대기자에게도 실패 전달 (이전엔 uncaughtExceptionHandler 옆길).
- closeChild = shutdown.complete → lifetime.get(10s) (= guest exit 완료 보장 동일).

검증: :modules:sqlite 50 + :modules:sqlite-jdbc 437 전부 그린 (SerializeTest 8.4s 유지).
UnixExclSpike 는 park-carrier 표현으로 이식 (@Disabled 보존). 다음 후보: SqliteWal 풀의 차주(빌림)
API 공개 / mainLock 도메인 재검토 (spawn/interrupt 만 잔존).

## §12. 성능 트랙 — SQLITE_DEFAULT_MEMSTATUS=0 (2026-06-12, 후보 ① 첫 항목)

§10 ⑦ 빌드 플래그 후보의 실행. THREADSAFE=1 빌드는 sqlite3_malloc/free 마다 **전 인스턴스 공유
static mem0 mutex**(SQLITE_MUTEX_STATIC_MEM)를 잡아 메모리 통계(used/highwater/soft heap limit)를
갱신한다. park-carrier 에서 reader 워커들은 서로 다른 caller 스레드 위에서 공유 linear memory 로
동시 진입하므로(per-child 락은 child 별), 이 mem0 mutex 가 **진짜 cross-worker 경합점** — §11.3 함정 4
의 행(hang) 스택에도 `sqlite3Realloc → pthreadMutexEnter(mem0)`가 있었다.

- **변경**: build.sh FEATURES 에 `-DSQLITE_DEFAULT_MEMSTATUS=0` 1줄. 양 빌드(non-threads/threads)에
  공통 적용 — non-threads 엔 뮤텍스가 없지만 통계 갱신 산술도 사라져 무손실. 바이너리 검증:
  `strings sqlite3-jvmvfs.wasm | grep MEMSTATUS` → `DEFAULT_MEMSTATUS=0` (sqlite 가 기본값 1 일 때만
  compile_options 에 안 찍는 규약 — 0 이면 노출).
- **무손실 근거**: 우리 코드/JDBC 코퍼스가 memory_used/soft_heap_limit/sqlite3_status/release_memory 를
  전혀 안 씀(grep 0). 통계가 필요하면 init 전에 sqlite3_config(SQLITE_CONFIG_MEMSTATUS,1)로 되살릴 수 있음.
- **실측 (MemstatusBenchTest, @Disabled 보존 — best-of-3, JEP491 JVM)**:
  - bench A (단일 워커 50k INSERT, uncontended mem0 enter/leave): 371ms → **348ms (-6.2%)**.
  - bench B (8 reader 동시 GROUP BY/ORDER BY = sorter/ephemeral malloc 경합): 15861ms → **15243ms (-3.9%)**.
  - 작지만 두 방향 일관. **결론: mem0 mutex 는 핫패스 비용의 작은 일부 — 지배 비용은 여전히 wasm 실행**
    (BUILD.md 성능 가설 재확인). 다음 성능 레버는 실행 엔진 자체 = chicory-redline 트랙(네이티브 코드).
- **회귀**: :modules:sqlite 활성 46 (52−벤치2−스파이크4) + :modules:sqlite-jdbc 437, 실패 0.

## §13. 크래시 복구 테스트 (2026-06-12, 후보 ②)

**크래시-임계 불변식**: wal-index 는 프로세스 사유 linear memory(ShmArena)라 크래시 시 **소멸**하고
-wal 파일만 디스크에 영속(-shm 디스크 파일 없음 — os_jvm 의 xShmMap 은 인메모리 arena). 따라서 비정상
종료 후 새 프로세스가 DB 를 열면 **빈 wal-index 를 디스크 -wal 프레임에서 재구성(표준 walIndexRecover)**
해야 하고, 이 경로가 우리 VFS(파일 I/O = WASI 실파일 위임) 위에서 도는지가 핵심.

`CrashRecoveryTest` 4종 (+ `CrashSubprocessMain` 자식 진입점) — 전부 활성·그린:
- **wal-index 소멸 후 -wal 복구**: autocheckpoint=0 + 500 커밋 → db+wal 디스크 스냅샷(크래시 순간 모사)
  → 새 런타임 오픈 → integrity ok + 500행 + 재쓰기 가능. 스냅샷에 -wal 존재를 assert 해 "체크포인트로
  사라져 복구가 무의미해지는" 거짓 통과를 차단.
- **찢어진 마지막 프레임(파워로스 모사)**: -wal 꼬리 13B 절단 → 체크섬이 불완전 프레임 거부, 직전 유효
  커밋까지 복구 → integrity ok(코럽션 아님) + 첫 커밋 생존 + 재쓰기 가능.
- **stale 소유락 사이드카**: 크래시한 프로세스가 못 지운 `.jvmlock` 잔재 → 재오픈 시 DbOwnerLock 의
  tryLock(죽은 프로세스라 OS 가 락 해제) + 토큰 왕복이 통과해 안 막힘.
- **진짜 kill-9 (end-to-end)**: 자식 JVM(`CrashSubprocessMain`)이 DB 열고(=OS 파일락 보유) 커밋 후
  "READY" → 부모가 `destroyForcibly()`(SIGKILL, shutdown hook/정리 없이 즉사) → 부모가 같은 디렉터리
  재오픈 → **OS 가 자식 파일락을 해제했음 + -wal 복구**를 한 번에 검증 (integrity ok + 300행).
  자식 classpath = `java.class.path`, JVM = `java.home`(JEP491 동일 JDK). 스냅샷이 못 잡는
  "살아있다 죽은 프로세스의 락 해제 + 진짜 프로세스 사유 메모리 소멸"을 커버.

**미커버(의도적)**: 같은 JVM 내 런타임 abandon 은 DbOwnerLock 의 FileChannel 락이
OverlappingFileLockException 으로 잡혀 in-JVM 재오픈 불가 — 진짜 "프로세스 사망"은 파일 스냅샷/자식
프로세스로만 충실히 모사된다(그래서 위 두 경로로 분리). 체크포인트-중-크래시는 별도 미작성(checkpoint
는 멱등 — 재오픈이 -wal 전체로 다시 복구하므로 같은 경로로 수렴, 저위험).

## §14. WasmGC 브리지 — GC 객체 결과 경로 + 자바 람다 UDF/UDAF (2026-12-18, 브랜치 `wasmgc-bridge`)

목표: SQLite 본체(wasi-sdk C, linear memory)는 그대로 두고, **JVM 과 맞닿는 면**을 WasmGC 로 옮겨
결과/인자/누적기가 처음부터 JVM 객체(GC 관리)로 오가게 한다.

### 구성
- `wasm-lib/gc-bridge/sqlite_gc_bridge.wat` — 손으로 쓴 WAT (clang/wasi-sdk 는 WasmGC 를 못 낸다).
  `build.sh` = `wasm-tools parse` + `validate --features all` → `chicory-aot/sqlite-gc-bridge.wasm`
  → `GenerateEndiveModules` 가 `com.example.wasm.GcBridgeModule` 로 AOT (인터프리터 폴백 없음).
- 쓰는 제안: **GC**(struct/array/i31), **typed function references**(`call_ref`, `ref.func`),
  **reference types**(`externref` 테이블), **multi-memory**(memory 0 = 공유 sqlite 힙 import,
  memory 1 = 브리지 전용 — externref 슬롯 free-list).
- 연결: 모듈 링크가 아니라 **인스턴스 링크** — 브리지 인스턴스가 공유 메모리와 그 커넥션 child 의
  sqlite3_* exports 를 import 한다. child 마다 1개 (child 의 `__stack_pointer` 위에서 돌아야 함).
  `Session.gc`(결과 경로)와 `CallbackEnv.gc`(UDF 콜백)가 각각 지연 생성.

### GC 타입 (rec 그룹, 인덱스 고정 — `GcBridge` companion 상수와 짝)
`$words`=(array (mut i64)) · `$text`=(struct i32 len, (ref $words)) · `$blob`=(struct (ref $words), i32 len)
· `$int`=(struct i64) · `$real`=(struct f64) · `$row`=(array (mut anyref)) · `$rowvec`=(array (mut (ref null $row)))
· `$sink`=(func (param anyref) (result i32)).
- 정수: [-2^30, 2^30) 은 `i31ref` (박싱 없음 — endive 는 31비트로 마스킹하므로 호스트에서 부호 확장),
  밖은 `$int`. 텍스트/BLOB 바이트는 **i64 단위로 8바이트씩** 패킹 — endive 의 GC 배열이 원소당 long
  슬롯이라 i8 배열은 8배 메모리를 쓰기 때문.
- `collect(stmt)` — step/column 루프 전체를 wasm 안에서 돌려 `$rowvec` 하나로 반환 (컬럼당 export
  왕복·linear memory 스테이징·malloc 없음). `stream(stmt)` — 같은 루프에 호스트 싱크를 typed func ref 로 꽂음.
- 람다 UDAF 누적기: `sqlite3_aggregate_context` 4바이트엔 externref 테이블 핸들만. 실제 Java 객체는
  테이블이 쥐고, xFinal 에서 슬롯을 비우면 JVM GC 가 회수 (테스트가 WeakReference 로 확인).

### API (`SqliteConnection`)
`queryGc(sql, …)`, `forEachRow(sql, …) { row -> Boolean }`, `createFunction(name, n) { args -> … }`,
`createAggregate(name, n, SqlAggregate(init, step, finish[, inverse, value]))` (inverse 가 있으면 윈도우),
`dropFunction`. 람다 예외 → `sqlite3_result_error` (SQL 오류), 슬롯은 회수.

### 함정 (발견·수정)
- **공유 메모리의 data segment 표 덮어쓰기**: endive 는 인스턴스 생성 시 `Memory.initialize(inst, segments)`
  로 메모리 객체의 passive segment 표를 그 모듈 것으로 바꾼다. 브리지는 segment 가 0개라 공유 메모리를
  그대로 넘기면 sqlite 본체의 표가 비고, 다음 `pthread_create` 의 TLS `memory.init` 이 AIOOBE 로 터진다
  (동시 커넥션 생성 + 람다 UDAF 테스트에서 재현). → `initialize` 만 무시하는 위임 `Memory` 뷰를 import.

### 남은 것
- sqlite 본체 재빌드(wasi-sdk) 없이 한 일이라, 두 모듈은 인스턴스 링크다. binaryen `wasm-merge` 로 한
  모듈로 합치면 import 왕복도 AOT 안에서 인라인 가능.
- JDBC 어댑터(`sqlite-jdbc`)의 `Function.Aggregate` 는 아직 기존 경로 — externref 누적기로 옮길 수 있다.
- `forEachRow` 는 BUSY 재시도를 하지 않는다 (이미 넘긴 행을 되돌릴 수 없어서) — 호출측 재시도 필요.

## §15. 메모리 절약 — 임시 스필을 JVM 힙으로 (`TempStore.JVM_HEAP`) (2026-12-18)

wasm 선형 메모리는 **한 번 커지면 줄지 않는다** (memory.grow 만 있고 shrink 없음). 이 런타임은 모든 커넥션이
공유 메모리 하나를 쓰므로, 큰 정렬 하나가 키운 메모리가 프로세스 수명 내내 남는다.

- `SqliteDataSource(dir, file, SqliteOptions(tempStore = TempStore.JVM_HEAP, cacheSizeKiB = 1024))`
  - WASI `"/tmp"` preopen 을 인메모리 NIO FS(Jimfs, 64KiB 블록, 해제 블록 캐시 0)로. sorter PMA 스필·임시
    테이블/인덱스·statement 저널·VACUUM 임시 파일이 **JVM 힙**에 생기고, SQLite 가 지우고 닫으면 GC 가 회수.
  - `cacheSizeKiB` = 커넥션별 `PRAGMA cache_size=-N`. sorter 의 메모리 내 버퍼도 이 값을 따르므로 작게 잡을수록
    일찍 스필한다 → 선형 메모리 상한을 예측 가능하게 묶는다.
- 측정 (`HeapTempStoreTest`, 25만 행 × 200B 키 ORDER BY + 임시 테이블/인덱스):
  `temp_store=MEMORY` **32 → 161 MiB**, `JVM_HEAP` **32 → 32 MiB** (선형 메모리 증가 0).
- 함정: endive WASI `path_filestat_get` 은 `unix:*` 속성을 읽는다 → Jimfs 에 unix 뷰를 켜야 함. 안 켜면
  NPE 가 wasm 을 관통해 **SQLite 뮤텍스를 쥔 채 스택이 풀리고 다른 커넥션이 전부 교착**했다.
  → 일반 방어로 WASI 파일 함수(fd_/path_/sock_/poll)의 Java 예외를 errno EIO 로 바꾸는 가드 추가
  (`JvmVfsRuntime.wasiHostErrors` / `lastWasiHostError` 로 진단).

### 다음 단계
- 페이지 캐시 → §16 에서 VFS 계층 JVM 힙 캐시로 해결.
- `SQLITE_CONFIG_HEAP`(memsys5) + 고정 힙으로 dlmalloc 대체, `MEMSTATUS=1` + soft heap limit → §17 에서 완료.

## §16. 단일 합성 모듈 + JVM 힙 페이지 캐시 (2026-12-19, C 재빌드: wasi-sdk-33 / clang 22, binaryen 130)

### 단일 모듈 `chicory-aot/sqlite3-jvm.wasm` (→ AOT `JvmVfsModule`)
- 기존 3개(`sqlite3.wasm` 단일 커넥션 non-threads, `sqlite3-jvmvfs.wasm`, `sqlite-gc-bridge.wasm`)를 하나로.
  단일 커넥션용 `Native`/`Sqlite3Module` 과 그것만 쓰던 M1/M2 테스트(SqliteDb·SqliteTest·MultiConnTest 등) 삭제.
- `wasm-lib/build.sh`: threads SQLite(+os_jvm+helpers) 링크 → WAT 브리지 어셈블 → `wasm-merge sqlite … gc`
  로 합성. 브리지 import `"sqlite" "sqlite3_*"` / `"sqlite" "memory"` 가 본체 export 에 연결된다
  (본체는 `--export-memory` 로 import 한 공유 메모리를 다시 export — 안 하면 env.memory import 가 2개가 되어
  endive 생성 인터페이스가 `memory()` 중복으로 컴파일 실패).
- 효과: 브리지 함수가 각 pthread child 인스턴스 **안에서** 돈다 → 별도 브리지 인스턴스·import 왕복·
  §14 의 data segment 표 덮어쓰기 우회(위임 Memory 뷰)가 모두 사라짐. 브리지 전역/externref 테이블/전용 메모리
  (memory 1)는 child 별.
- 합성 후 GC type 인덱스가 재번호되므로 `gc_probe` export 가 만든 샘플 값의 typeIdx 로 디코드 표를 만든다.
- `host.sink`(스트리밍 콜백)는 런타임 import — 같은 스레드에서 동기 호출되므로 ThreadLocal 로 라우팅.

### JVM 힙 페이지 캐시 (`JvmPageCache`, os_jvm.c `vfs.pc_*`)
PCACHE2 를 쓰지 않은 이유: pcache 는 재-fetch 시 같은 버퍼 주소를 전제한다 (pExtra 안의 PgHdr.pData/pPage,
MemPage.aData). 페이지를 다른 슬롯으로 되살리면 PgHdr 를 무효화해야 하고, 그러면 pager 가 어차피 파일에서 다시
읽는다. → **파일 읽기 계층**에 캐시를 두는 게 같은 효과를 내면서 SQLite 내부 불변식을 건드리지 않는다.
- 메인 DB / WAL 의 `xRead` 를 런타임 공유 JVM 힙 캐시에서 먼저 찾고(memcpy), 미스면 실제 읽기 후 채운다.
  값은 SoftReference → 힙 압박 시 GC 가 비운다. 키 = (파일, 오프셋, 길이).
- 일관성: 같은 런타임의 모든 쓰기/절단/삭제가 이 VFS 를 거친다(단독 소유 락). 쓰기 **후** 겹치는 구간 무효화
  + 파일 세대 증가, 읽기 미스는 실제 읽기 **전** 세대를 토큰으로 받아 채울 때 세대가 같을 때만 저장.
- 이제 `cache_size`(선형 메모리 pcache)를 작게 잡아도 미스가 파일 I/O 대신 JVM 힙 적중으로 처리된다.
- 측정 (`JvmPageCacheTest`, 32MB DB 를 커넥션 20개가 동시에 2회 스캔): 기본 pcache 선형 메모리 **32 → 51 MiB**,
  `cacheSizeKiB=128` + JVM 캐시 **32 → 32 MiB**, 적중 313k / 미스 8k (97%), 캐시 31MiB 는 JVM 힙.
  (40MB × 24개로 돌렸을 때는 32 → 59 MiB 대 32 → 32 MiB, 적중 98%.)
- 일관성 테스트: 이체 불변식(합계 일정) + 반복 `wal_checkpoint(RESTART)` + 동시 읽기 4개, integrity_check ok.
- `SqliteOptions(jvmPageCache = true)` 가 기본. 진단: `SqliteDataSource.pageCache` (hits/misses/fills/invalidations/liveBytes).

### 툴체인
- wasi-sdk-33 (`WASI_SDK`), binaryen version_130+ `wasm-merge` (`WASM_MERGE`), wasm-tools (`WASM_TOOLS`).

## §17. 고정 C 힙 (memsys5) + JDBC 집계 함수 GC 경로 (2026-12-19)

### 고정 C 힙 — `SqliteOptions(fixedHeapMiB = N)`
- C 힙은 포인터로 접근되므로 JVM 힙으로 옮길 수 없다. 대신 **크기를 고정**하고, 넘치는 압박을 이미 JVM 힙에 있는
  경로(§15 임시 저장소, §16 페이지 캐시)로 보낸다 — 선형 메모리는 한 번 커지면 줄지 않으므로 "안 커지게" 하는 것이 목표.
- 빌드: `-DSQLITE_ENABLE_MEMSYS5` (컴파일만, 기본 동작은 그대로 dlmalloc). `helpers.c` 의 `jvm_config_fixed_heap(nByte, mnReq)`
  가 dlmalloc 에서 풀을 한 번 잡고 `SQLITE_CONFIG_MEMSTATUS=1` + `SQLITE_CONFIG_HEAP` 를 건다 (sqlite3_config 는 가변 인자라 래퍼).
  `JvmVfsRuntime(preopens, fixedHeapBytes)` 가 `install_jvm_vfs`(= sqlite3_initialize) **전에** 호출하고, 직후 soft heap limit = 풀의 3/4.
- 압박 시 동작: soft limit 에 닿으면 `mem0.nearlyFull` → 페이지 캐시(§54)가 새 페이지 대신 **자기 캐시의** LRU 페이지를 재활용
  (미스는 JVM 힙 캐시 적중), sorter 는 `sqlite3HeapNearlyFull()` 로 조기 PMA 스필 (→ `TempStore.JVM_HEAP` 면 JVM 힙).
  그리고 할당기 래퍼가 **다른 커넥션의** 놀고 있는 캐시 페이지를 tryLock 으로 풀어 준다 (§54 — §52 에서 MM 을 빼며 잃었던 것을
  통합 캐시 뮤텍스 없이 되살림). 풀이 진짜로 차면 그 문장만 SQLITE_NOMEM.
- **풀 크기**: 다른 커넥션의 캐시가 풀리므로 SHARED 에서도 커넥션 수만큼 키울 필요는 없다 — 동시에 도는 작업 메모리(정렬 등)
  만큼이면 된다. 아래 측정의 24 커넥션·기본 cache_size 부하는 **8MiB** 로 통과 (§52~§53 사이 잠시 16MiB 규칙이었다).
- MEMSTATUS: 이 모드에서만 런타임에 켠다. memsys5 는 MEMSTATUS 가 켜져 있으면 mem0 뮤텍스만 쓰고 자기 뮤텍스를 안 잡으므로
  이중 잠금 없음 (§12 의 MEMSTATUS=0 기본값은 dlmalloc 모드에 그대로).
- 진단: `SqliteDataSource.cHeapUsedBytes()` / `cHeapHighwaterBytes()` (고정 힙 모드에서만 집계).
- 측정 (`FixedHeapTest`, 32MB DB, 커넥션 24개가 기본 cache_size(커넥션당 2MiB)로 동시에 전체 스캔 + ORDER BY 2회,
  `TempStore.JVM_HEAP`, JVM 페이지 캐시 켬): dlmalloc **32 → 94 MiB**, memsys5 8MiB **32 → 32 MiB** (C 힙 최고 6MiB = soft limit),
  JVM 캐시 미스 48 으로 동일. 풀 8MiB 는 초기 메모리 32MiB 안에서 잡혀 시작 크기도 그대로.
- 비용: 같은 부하가 dlmalloc 89~117초, memsys5 149~160초 (~1.5배). 풀 64MiB(압박 없음)도 152초라 압박이 아니라 할당 경로 비용 — 기본값은 dlmalloc 유지, 옵트인.
- 한계: memsys5 는 2의 거듭제곱 버디 할당이라 한 번에 풀의 약 절반을 넘는 할당(큰 BLOB/TEXT 값 하나 등)은 NOMEM.
  큰 값을 다루면 풀을 키우거나 기본(dlmalloc)을 쓴다. 테스트: 4MiB 풀에서 3MiB randomblob 은 NOMEM, 커넥션은 계속 사용 가능.

### JDBC `Function.Aggregate`/`Window` → GC 경로
- 이전: 등록 인스턴스 **하나**를 모든 그룹·모든 실행이 공유 — `GROUP BY` 의 두 그룹, 같은 SELECT 의 두 호출,
  같은 쿼리의 재실행이 누적값을 이어받았다 (새 `AggregateGcTest` 7개 중 6개가 변경 전 코드에서 실패).
- 지금: 그룹(aggregate context)마다 등록 인스턴스를 `clone()` (xerial 네이티브 드라이버와 같은 의미) 해서 WasmGC 브리지
  externref 테이블에 두고, `sqlite3_aggregate_context` 4바이트엔 핸들만. xFinal 에서 슬롯을 비우면 JVM GC 가 회수
  (테스트가 WeakReference 60개 전부 회수 확인). 행이 0개인 그룹은 새 clone 으로 xFinal.
- `CallbackEnv.aggregateState/setAggregateState/takeAggregateState` 가 sqlite-jdbc 에 브리지 슬롯을 노출 (GcBridge 는 internal).
- JDBC UDF 콜백 예외는 이제 `sqlite3_result_error` 로 바뀐다 (람다 UDF 와 동일). 전에는 예외가 wasm 프레임을 관통해
  sqlite3_step 이 db 뮤텍스를 쥔 채 풀리고, 할당된 aggregate context 의 xFinal 이 불리지 않아 슬롯이 샜다.
  SQL 쪽에서 보이는 결과(그 문장이 SQLException)는 같다.
- 인자 읽기(`value_*`)는 SQLite C API 그대로 — 형 변환 규칙(예: '12abc' → 12)을 정확히 유지하려고 GC 배열 디코드로 바꾸지 않았다.

### core 테스트 수 66 → 59 (§16 커밋)
의도된 변화: 단일 커넥션 모듈과 함께 SqliteTest(6)·MultiConnTest(3) 삭제, JvmPageCacheTest(2) 추가 = 66 − 9 + 2.
대체 테스트가 없던 "라이브러리 버전 / 컴파일된 확장(JSON·math·FTS5·RTree·Geopoly)" 검사는 `SqliteBuildFeaturesTest` 로 되살림.

## §18. String ↔ C 문자열 경로, 컨텍스트 전달 (ThreadLocal 제거), endive 1.0.1 실측 (2026-12-19)

### endive 1.0.1 에서 확인한 사실 (javap 로 검증)
- `ByteArrayMemory` = `private final byte[][] pages` (64KiB wasm 페이지마다 `byte[]`) + `volatile nPages`. 연속 뷰/`asByteBuffer` 없음.
- 문자열 메서드는 전부 `Memory` 인터페이스 default: `readCString` 은 NUL 을 찾으려고 **바이트마다 `read(int)`**,
  `readString` 은 `readBytes`(임시 배열) → `String` 디코드(복사 2회), `writeCString` 은 `s + "\0"` 연결 → `getBytes` → `write`.
- `WasmArray` = `long[] elements` (원소당 long) — `(array i8)` 도 `byte[]` 가 아니다. `elements()` 가 그 배열을 그대로 준다.
- 참조 인자 호스트 함수는 `WasmFunctionHandle.applyWithRefs(instance, long[] args, Object[] refArgs)` — `refArgs` 는 **전체 인자와 같은 위치**
  (비참조 칸은 null). 생성 exports 도 같은 규약(`gcAggSet(int, Object)` → `new Object[]{ null, arg1 }`).
- 큰 함수: endive AOT 는 함수를 쪼개지 않는다. 너무 크면 인터프리터 폴백 또는 빌드 실패 — 이 레포는 `InterpreterFallback.FAIL` +
  인터프리트 집합 0 으로 `-O2` 빌드가 통과하므로 `sqlite3VdbeExec` 는 JVM 64KB 메서드 한계 안에 들어온다.
  (§59 에서 바뀜: 64KB 안이라도 8000바이트를 넘으면 JIT 되지 않는다 — endive 1.3.1 의 `withMethodSplitting` 으로 쪼갠다.)

### C 문자열 경로 — `CStrings.kt` (core, §20 에서 `LinearStrings` 를 대체)
- 처음엔 `LinearStrings` 가 `ByteArrayMemory` 의 페이지 배열을 리플렉션(`privateLookupIn`)으로 직접 읽었다. 내부 필드에 기대는 방식이라
  §20 에서 걷어 내고, endive **공개 API 만 쓰는 `Memory` 확장 함수**로 바꿨다: `cstrlen`(8바이트 정렬 뒤 `readLong` SWAR 로 NUL 탐색),
  `cstr`, `utf8`, `packedText(lenPtr)`, `bytesAt`, `putBytes(p, b, nulTerminate)`.
- 검토하고 버린 대안: Kotlin `Memory by` 위임 래퍼 (모든 wasm load/store 에 간접 호출 1단 추가 — AOT 코드가 이 Memory 를 직접 부른다),
  `(array i8)` GC 배열로 C 문자열 전달 (endive 가 원소당 long 8바이트로 들고, SQLite 는 어차피 선형 메모리 포인터가 필요).
- 적용: Session(SQL 버퍼·바인딩·컬럼 이름·errmsg·결과 텍스트/BLOB), WorkerDbPort(JDBC columnText/Blob/errmsg), CallbackEnv(UDF 인자/결과),
  런타임 VFS·update hook 문자열.
- helpers.c `jvm_column_text` / `jvm_value_text`: 텍스트 포인터와 길이를 export 1회로 (`(len << 32) | ptr`).
- os_jvm.c: 메인 DB/WAL 은 열 때 `vfs.name_id` 로 파일명을 1회 intern → 락/shm 호출(WAL 읽기 트랜잭션마다 여러 번)이 이름 문자열 대신 id.
- 측정 (`StringCodecBenchTest`, `-Dsqlol.bench=true`, endive 기본 대비): readCString 16B 39→33ns, 100B 100→41ns, 1KiB 753→266ns,
  한글 60자 293→208ns; writeCString 1.2~2배. (리플렉션판은 1KiB 155ns 로 더 빨랐지만 내부 구조 의존을 없애는 쪽을 택했다.)
  **끝단 쿼리 시간은 그대로**: `TextQueryBenchTest` (2만 행 × 텍스트 3열) INSERT ~630ms, SELECT ~350ms — 행당 비용은 변환이 아니라
  export 호출·VDBE 실행이 지배한다.
- 채택하지 않은 것: CharsetEncoder 로 페이지에 직접 인코딩(`CharBuffer.wrap(String)` 이 배열 기반이 아니라 `getBytes` 인트린식보다 느림),
  페이지 반납/decommit (ByteArrayMemory 가 페이지 null 을 전제 — §17 고정 힙으로 대신).

### 스트리밍 싱크: ThreadLocal → wasm 컨텍스트 인자
- WAT `$sink` = `(func (param externref) (param anyref) (result i32))`, `gc_stream(st, ctx externref)` 가 ctx 를 행마다 싱크 첫 인자로 돌려준다
  (C 콜백의 `void *pArg` 패턴). `GcBridge.forEach` 는 소비자(`RowSink`)를 그대로 넘기고 호스트 `host.sink` 가 refArgs[0] 에서 꺼낸다 →
  ThreadLocal·전역 레지스트리 없음, 재진입도 호출마다 자기 컨텍스트. `collect` 의 내부 싱크는 ref.null 을 받는다.

### 남은 개선 후보
- ~~UDF 디스패치의 런타임 공유 맵~~ → §19 에서 user_data 로 해결.
- 큰 TEXT/BLOB 바인딩을 `SQLITE_STATIC` + 파라미터별 스크래치로 (SQLite 내부 복사 1회 절약, memsys5 단일 할당 한계 완화) — 수명 관리 필요, 측정 먼저.
- memsys5 모드가 24 커넥션 스캔에서 ~1.5배 느림 (풀 64MiB 로 압박이 없어도 같음 → 압박이 아니라 할당 경로/뮤텍스 비용). 원인 분석 미착수.


## §19. UDF 디스패치 = SQLite user_data 컨텍스트 (2026-12-19)

- 이전: `sqlite3_create_function` 의 user_data = 런타임 `JvmCallbacks` 레지스트리 정수 키. 호출마다 host `env.xFunc` →
  `envOf(instance)`(런타임 공유 `synchronizedMap(WeakHashMap)`) → `sqlite3_user_data` export 왕복 → ConcurrentHashMap 조회.
- 지금: user_data = **그 커넥션 child 의 WasmGC 브리지 `$objs` 핸들** (`GcBridge.fnPut`). helpers.c 의 xFunc/xStep/xFinal/xValue/
  xInverse 는 같은 합성 모듈의 브리지 함수 `gc_udf_call(kind, ctx, argc, argv)` 로 바로 넘기는 C 트램펄린이고, 브리지가
  `sqlite3_user_data(ctx)` 로 Udf 객체를 꺼내 child 의 CallbackEnv(브리지 전역, 첫 호출 때 `host.env` 로 1회)와 함께
  `host.udf(env, udf, kind, ctx, argc, argv)` 로 넘긴다 — 런타임 맵·락·export 왕복 없음.
- 수명: xDestroy 트램펄린 → `gc_udf_destroy(handle)` 가 슬롯을 비운다 (교체·`dropFunction`·close·등록 실패 — 등록 실패 때도
  sqlite 가 xDestroy 를 부르므로 호출측은 따로 해제하지 않는다). 등록 함수 수는 `$fnlive` 로 따로 세어 `$live`(일시 객체 누수 감시)와 섞지 않는다.
- UDF 는 등록한 커넥션의 child 에서만 실행되므로 child 별 테이블로 충분하다. 콜레이션은 sorter 보조 스레드(별도 child)에서도
  불려 기존 런타임 레지스트리 경로 그대로.
- 덤: `envCache`(WeakHashMap<Instance, CallbackEnv>) 제거 — 값(env → exports → instance)이 키를 강하게 쥐어 child 가 닫혀도
  엔트리가 풀리지 않던 누수.
- 측정 (`UdfCallBenchTest`, `-Dsqlol.bench=true`): 스칼라 UDF 1회 ≈ 0.5µs (30만 행 재귀 CTE 7.0s 중 UDF 몫 0.16s) — 쿼리 시간은
  SQLite 실행이 지배. 테스트: `UdfUserDataTest` (슬롯 회수, 커넥션별 분리).


## §20. 구조 정리 — 스레딩·수명·타입 (2026-12-19)

### 락 지도 (모니터 0개)
`synchronized`/`@Synchronized`/`wait`/`notify` 는 core·JDBC 모두에서 없앴다 — 전부 `java.util.concurrent` 락이나 아토믹.

| 락 | 지키는 것 |
|----|-----------|
| `JvmVfsRuntime.mainLock` | main 인스턴스 export 호출 (단일 `__stack_pointer`): open/exec/close/malloc/free/interrupt/spawn·join |
| `JvmVfsRuntime.spawnLock` | 워커 spawn 직렬화 (§9 경합 방지) — **유일한 spawn 경로 `newWorker`**. 예전엔 DataSource·RuntimeHandle·JDBC 전역 모니터 셋이 따로 있었다 |
| `JvmVfsRuntime.wasiLock` (RW) | 공유 WASI fd table (§7) |
| 워커 per-child 락 | 한 커넥션 = 한 실행 스트림 (§9.2) |
| `JvmVfsLocks` / `ShmArena` | VFS 파일 락·wal-index |
| `JvmPageCache.CachedFile.lock` | 파일별 캐시 맵·세대 |
| `FileNameTable` 락 | VFS 이름 intern |
| JDBC `DB.lock` | 예전 `synchronized(db)`·`@Synchronized`(DB/WorkerDB/SafeStmtPtr/CoreResultSet/JDBC3Statement) — 같은 객체라 하나로 |
| JDBC `SQLiteConnection.connLock` | 예전 `synchronized(conn)` (문장 prepare+exec+생성 키, typeMap) |
| JDBC `Function.lock`, `CoreDatabaseMetaData.metaLock` | 각자의 예전 `@Synchronized` |
| JDBC `WorkerDbRuntimes.lock` | 파일별 런타임 표·refcount 만. spawn 은 락 밖 (서로 다른 파일은 동시에 열림), 마지막 release 의 close 는 락 안 (같은 파일 재오픈이 소유 락과 부딪히지 않게) |
| `FastDateParser.caches` | `AtomicReferenceArray` CAS |

close 플래그는 전부 `AtomicBoolean.compareAndSet` (SqliteWorker/WorkerDbPort/SqliteConnection/SqlitePreparedStatement/SqliteDataSource/SqliteWal/RuntimeHandle) — 두 번 닫혀도 정리는 한 번.

### 수명: `RuntimeHandle` 이 유일한 주인
- `SqliteDataSource`·`SqliteWal`·JDBC(`WorkerDbRuntimes`) 모두 `openRuntimeHandle` 로 열고 `RuntimeHandle.close()` 로 닫는다 —
  런타임(WASI → spawn 실행기 종료) → 단독 소유 락 → 임시 저장소(디스크 `:memory:` 디렉터리 / `TempStore.JVM_HEAP` 의 Jimfs).
- 고친 누수: DataSource·SqliteWal 경로가 Jimfs 를 닫지 않았고, spawn 실행기를 내리지 않았다. 열기 도중 실패하면 런타임도 닫는다.
- sealed `IRuntimeHandle` 다운캐스트 없앰 (core 안은 `openRuntimeHandle` 이 구체 타입을 준다).

### 함수 등록·호출 경로 하나
- `SqliteWorker.Session.createFunction/dropFunction` 하나를 `SqliteConnection`(람다)·`WorkerDbPort`(JDBC) 가 같이 쓴다.
- `JvmVfsRuntime.open()` 컴패니언 제거 (생성자로), `submitTask` 의 안 쓰던 label 인자 제거, 중복 query/retry 로직 정리 (`RetryPolicy`).
- main export 가 전부 `mainLock` 아래로 (malloc/free/scalar 도). 임시 C 문자열은 `withCString` 이 해제 (예전엔 일부 누수).

### 타입 있는 상수
- `OpenFlags`(internal value class), `FunctionFlags`(value class, `or` 결합), `FunctionKind`(enum SCALAR/AGGREGATE/WINDOW),
  `CarrayType`(enum), `RetryPolicy`(object). 공개 Java 표면(`createFunction(name, nArgs, deterministic, fn)` 등)은 그대로 —
  value class 인자는 내부/코틀린 경로에만 쓴다.

### endive `Store`
- 런타임마다 `Store` 하나(`JvmVfsRuntime.store`)에 WASI·thread-spawn·VFS·페이지 캐시·GC 브리지 호스트 함수와 공유 메모리를 등록하고,
  main 과 모든 child 가 그 `toImportValues()` 한 벌로 인스턴스화된다. child 마다 parent 의 `imports().functions()` 를 다시 모으던 코드 제거.
- Store 는 import 레지스트리일 뿐 인스턴스 풀링·스레드 안전은 없다 (javap 확인). 커넥션별 메모리 같은 변형은 이 Store 를 복사해 메모리만 바꾸는 식으로 붙인다.


## §21. 시제품 — 커넥션별 선형 메모리 + 다중 커넥션 WAL (브랜치 `per-conn-memory`, 2026-12-19)

기본 경로(공유 memory 0 하나)는 그대로 두고, 옵션으로 **커넥션마다 자기 `JvmVfsRuntime`(= 자기 memory 0)** 을 쓰는 모드를 붙였다.
SQLite 전역 상태·C 힙·WASI fd 표가 커넥션마다 따로라 여러 프로세스가 한 파일을 여는 것과 같고, 공유하는 건 `SharedVfs` 하나:
파일·shm 락(`JvmVfsLocks`, conn 키 = 런타임 번호 << 32 | 파일 핸들), wal-index 원본(`ShmHub`), JVM 힙 페이지 캐시.
진입점: `IsolatedWalGroup(dir, file).connect()` (internal, 시제품).

### wal-index 공유 방식 — 원래 안에서 바꾼 것
- 처음 안(Binaryen/WAT 로 wal.c 의 load/store 를 주소 범위 검사 후 memory 1 로 돌리기)은 쓰지 않았다. wal.c 는 amalgamation 안에서
  인라인되어 함수 경계로 잡히지 않고, 헤더 복사가 memcpy/`memory.copy` 를 거치며, 범위 검사는 모듈 전체 접근에 비용을 붙인다.
- 대신 **사본 + 원본 동기화(release consistency)**: xShmMap 은 자기 메모리의 작은 arena(512KiB)에 사본을 주고, JVM 힙의 원본과
  shm 락을 잡은 직후(당기기)·풀기 직전(밀기)·`xShmBarrier`(os_jvm.c 가 이 모드에서만 `vfs.shm_barrier` 호출) 때 맞춘다.
  wal.c 의 wal-index 쓰기는 전부 배타 shm 슬롯 아래이고(헤더·해시 = WRITE, read mark = 그 READ 슬롯, nBackfill = CKPT),
  락 없이 읽는 헤더는 두 벌 비교 + 락 잡은 뒤 재확인이라 이 규율로 실제 공유 메모리와 같은 결과가 난다. `-Dsqlol.shmcheck=true` 로
  "배타 슬롯 없이 사본이 바뀐 적" 을 검사 — 4w+4r 부하에서 0건.
- 3-way 병합: twin(마지막 동기화 내용) 대비 사본이 다른 바이트 = 내가 쓴 것 → 원본, 원본이 다른 바이트 = 남이 쓴 것 → 사본.
  배타 슬롯을 쥔 적이 있을 때만 사본을 훑고, 원본 버전이 그대로면 아무것도 안 한다 (sync 의 60~99% 가 이 빠른 길).
- C 쪽: `jvm_set_shm_sync` export + `vfs.shm_barrier` import. 모듈 최소 메모리 32MiB → 4MiB (커넥션마다 32MiB 를 미리 잡지 않게,
  기본 모드는 여전히 512 페이지로 만든다).

### 측정 (`IsolatedWalBenchTest`, `-Dsqlol.bench=true`, 4코어, 플랫폼 스레드, 둘 다 같은 워커 경로·busy_timeout=5000)
| 부하 | 공유 메모리 | 커넥션별 |
|------|------------|---------|
| 1 writer × 2000 tx | 3798 tx/s | 3603 tx/s (-5%) |
| 4 writer × 500 + 4 reader | 쓰기 381~449 tx/s, 읽기 402~483 q/s | 쓰기 946~1136 tx/s, 읽기 2005~2530 q/s |
| 1 writer × 1000 + 8 reader | 쓰기 530~753, 읽기 302~332 | 쓰기 832~835, 읽기 2243~2248 |
| 단일 커넥션 점 조회 | 474 µs/건 | 468 µs/건 (둘 다 매번 다른 SQL 이라 prepare 가 지배) |
- 동기화 비용: 실제로 비교·복사한 sync 1회 = 락 안 7~15µs (대기 포함 10~18µs). writer tx 당 약 3회 → tx 당 30~45µs.
  읽기는 대부분 건너뜀. 4w+4r 전체에서 sync 락 안 합계 143~172ms / 벽시계 1.8~2.1s. 밀기 ~84KiB, 당기기 ~250KiB.
- 동시 부하에서 커넥션별이 2.5~7배 빠른 이유는 **추정**: 공유 모드는 한 프로세스라 libc malloc·SQLite 전역 뮤텍스(memsys/pcache)와
  endive 의 atomic wait(1.0.1 의 늦은 notify 유실 #107 — dummy_wip 기록)를 같이 탄다. 미확인.
- 메모리: 커넥션당 선형 메모리 4MiB(정렬 등으로 커지면 그만큼) + 인스턴스·WASI 약 0.7MiB. 8 커넥션 32MiB vs 공유 40MiB.

### 메모리 회수 (선형 메모리는 줄지 않는다)
- 커넥션별 모드는 **커넥션을 닫으면 그 메모리가 통째로 GC** 된다: 큰 정렬(cache_size 64MiB) 뒤 선형 4→68→4MiB, 힙 124→57MiB.
  공유 모드는 40→102→102MiB, 힙 156→156MiB (런타임이 살아 있는 한 최고 수위 유지). → 회수 = 커넥션 재활용 정책
  (예: 풀이 메모리가 큰 커넥션을 닫고 새로 연다). 추가 비용 0.
- 검토만 한 것:
  - `memory.discard` 제안: endive `Memory` 인터페이스·opcode 에 없음 (1.0.1 jar 확인), wasi-sdk 도 안 낸다.
  - madvise 류 해제 import: AOT 코드가 `Memory` **인터페이스**로 메모리를 부른다(`invokeinterface Memory.readInt` 등, 생성 클래스 javap)
    → 직접 만든 `Memory` 구현을 import 메모리로 넘길 수 있다. 64KiB 페이지를 공유 0-페이지로 바꾸고 쓰기 때 CAS 로 새로 만드는 방식이면
    읽기 비용 0, 쓰기마다 참조 비교 1회. 해제 시점은 SQLite 할당기 래퍼(SQLITE_CONFIG_MALLOC)의 xFree 에서 **free 전에**(재사용 경합 방지)
    청크 안쪽 페이지만. 단점: `ByteArrayMemory` 가 final 이라 atomics·wait/notify·grow·초기화까지 약 400~500줄을 새로 써야 하고
    (wait/notify 도 모니터 없이), 공유 모드에서 이 이득을 노리는 경우에만 의미가 있다. 이번엔 만들지 않음.
  - 인스턴스 재생성: 커넥션별 모드에선 위의 "닫고 새로 열기" 가 곧 이것.

### 함정 (발견·수정)
- **가상 스레드 캐리어 굶주림**: JDK 25 는 가상 스레드를 시간으로 선점하지 않는다. 테스트의 reader 가상 스레드 4개가 SQL 을 쉬지 않고
  연달아 돌리면(wasm 실행은 순수 계산이라 블로킹이 없다) 4코어 캐리어를 다 차지하고, JVM 락이나 busy handler 에서 잠깐 park 한 writer
  가상 스레드가 다시 올라갈 캐리어가 없어 30초 BUSY·무한 대기. 진단: 멈춘 동안 reader 조회 수는 계속 늘고 writer 만 멈춘다
  (스레드 덤프의 "atomic read" 는 VDBE 가 매 단계 읽는 interrupt 플래그였다 — 락 스핀이 아님). 모니터 고정 문제도 아니다
  (JEP 491, 우리 코드엔 모니터 없음). 처음엔 사본이 오래돼서라고 의심했지만 "건너뛰기 끔"(늘 당기기)에서도 똑같이 재현 → 사본 문제가 아님.
  테스트를 플랫폼 스레드로 바꿔 해결. 기본 모드도 같은 성질 (계산이 긴 작업 > 캐리어 수일 때) — 처방은 플랫폼 스레드,
  캐리어 수 늘리기, 문장 사이 `Thread.yield()`.
- `ShmArena` 에 용량 검사 추가 (넘으면 0 = SQLITE_IOERR_SHMMAP).
## §22. 워커 커넥션에 전용 스레드 없음 (2026-12-19)

- 이전(§9.2): 워커마다 가상 스레드 1개가 child 의 `wasi_thread_start` 안에서 종료 신호를 기다리며 잠들어 있었다. 실제 호출은
  이미 caller 스레드가 했으므로 이 스레드는 pthread 정체성(스택·TLS·tid)을 붙잡아 두는 역할뿐이었다.
- 지금: endive 에서 wasm 스레드의 정체성은 child 인스턴스의 전역(`__stack_pointer`, TLS base)과 공유 메모리의 pthread 구조체에
  있고 JVM 스레드와 무관하다. 그래서
  1. route A: main 의 `pthread_create(fn=0)` 안에서 child 인스턴스만 만든다 (`__tl_lock` 구간이라 여기서는 아무것도 실행하지 않음).
  2. route B: pthread_create 가 리턴한 뒤 **같은 caller 스레드**가 child 의 `wasi_thread_start(tid, args)` 를 부른다. slot 0 → 호스트
     `Start` 단계가 detach 후 `Suspend` 예외로 wasm 스택을 접는다. 그 시점 wasm 스택은 wasi_thread_start → __wasi_thread_start_C
     → call_indirect 뿐이고 libc 락을 쥐지 않는다 (생성 wasm 확인: __wasi_thread_start_C 는 tid atomic store 후 바로 start 호출,
     shadow stack 을 쓰지 않음 → SP 전역 = start_args 주소로 남는다).
  3. 종료: 같은 start_args 로 `wasi_thread_start` 를 다시 부르면 `Exit` 단계가 그냥 리턴 → __wasi_thread_start_C 의 detached exit
     (스택/TLS 해제, thread list 정리)과 wasi_thread_start 의 락 해제·notify 가 이 스레드에서 돈다 — 예전 워커 VT 가 깨어나 타던 경로와 같다.
     start_args 는 새 스레드 스택 맨 위(SP 시작점)에 있어 그 아래로 자라는 스택이 덮지 않는다.
- 남는 pthread_create: SQLite 가 스스로 부르는 경우(정렬 보조 스레드, `PRAGMA threads`) — 단명 스레드. 이건 **호출측 실행기를 받을 수 있다**
  (bring your own thread): `SqliteOptions(executor = …)` (§45 에서 guestThreads → executor: ExecutorService) / `JvmVfsRuntime(..., executor)`. null 이면 런타임 소유 가상 스레드
  실행기(이름 `sqlite-guest-N`, close 때 닫음), 넘긴 실행기는 닫지 않는다. SQLite 가 pthread_join 으로 기다리므로 작업이 끝까지 동시에
  돌 수 있어야 한다 (caller-runs·꽉 찬 고정 풀은 교착). 실행기가 거절하면 그 spawn 은 EAGAIN 으로 실패하고 SQLite 는 보조 스레드 없이
  계속한다 (`GuestThreadsTest`). guest pthread_create 안(__tl_lock 구간)이라 실행기 예외는 wasm 으로 흘리지 않고 음수 반환.
- pthread_self/TLS: 인스턴스에 묶인다 (어느 JVM 스레드가 부르든 같은 값) — SQLite 재귀 뮤텍스 소유자 판정도 그대로.
  busy handler sleep 은 WASI 를 거쳐 caller 스레드를 재운다 (변화 없음).
- 측정 (`WorkerThreadBenchTest`, `-Dsqlol.bench=true`): 커넥션 64개 → 워커 스레드 64 → 0, 커넥션당 힙 약 310 → 280KiB,
  64개 여는 시간 474 → 305ms, 동시 처리량(8 스레드 × 조회 3000 + 갱신 100)은 같음 (21.4k vs 22.6k q/s, 오차 범위).

### 가상 스레드에서 쓸 때 주의 (커넥션별 메모리 시제품에서 발견, 모드와 무관)
- JDK 25 는 가상 스레드를 시간으로 선점하지 않는다. SQL 을 쉬지 않고 연달아 돌리는 가상 스레드(wasm 실행 = 순수 계산, 블로킹 없음)가
  캐리어 수만큼 있으면, JVM 락이나 busy handler 에서 잠깐 park 한 다른 가상 스레드(예: writer)가 다시 올라갈 캐리어가 없다.
  모니터 고정(pinning) 문제가 아니다 (JEP 491 로 JDK 24+ 는 synchronized 도 고정하지 않고, 우리 코드엔 모니터가 없다).
  처방: 계산이 긴 작업은 플랫폼 스레드, 또는 캐리어 수(`jdk.virtualThreadScheduler.parallelism`)를 늘리거나 문장 사이 `Thread.yield()`.


## §23. 가상 스레드 양보 — progress handler 로 `Thread.yield()` (2026-12-19)

- 문제(§21·§22 끝): JDK 25 는 가상 스레드를 선점하지 않아, 쿼리를 쉬지 않고 도는 가상 스레드가 캐리어를 독점하면 잠깐 park 한
  다른 가상 스레드(락을 기다리던 writer 등)가 다시 올라가지 못한다.
- 처방: `SqliteOptions(yieldEveryOps = N)` / `JvmVfsRuntime(..., yieldEveryOps = N)`. 워커 커넥션마다 `sqlite3_progress_handler(db, N, xProgress, -1)`
  를 걸고, 호스트 `xProgress` 가 **호출 스레드가 가상 스레드일 때만** `Thread.yield()`. endive 는 순수 Java 라 wasm 실행 중에도 네이티브
  프레임이 없어 그 지점에서 unmount 된다. 플랫폼 스레드에선 콜백만 불리고 양보하지 않는다. 기본 0 = 끔 (§56 에서 10000 으로).
  사용자 progress handler(JDBC)가 걸려 있는 동안엔 그 간격으로 같은 양보를 하고, 해제하면 양보 전용으로 되돌린다.
- 측정 (4코어, 캐리어 4, 가상 스레드 4 reader(쉬지 않고 `count(DISTINCT)`) + 4 writer × 300):
  | N | 커넥션별 메모리 모드 (§21) | 공유 메모리 기본 모드 |
  |---|---|---|
  | 0 (끔) | **writer 30초 안에 561/1200 — 멈춤** | 1070ms (멈추지 않음) |
  | 10000 | 1186ms, 양보 61회 | 1009ms |
  | 1000 | 990ms, 양보 586회, 읽기 290q/s | 898ms |
  | 100 | 952ms, 읽기 165q/s (양보 5288회 — 읽기가 느려짐) | 797ms |
  - 공유 모드가 N=0 에서도 안 멈춘 건 writer 가 JVM 쪽에서 park 할 일이 적어서로 보인다 (커넥션별 모드는 wal-index 동기화 락에서 park). 추정.
- 비용 (10만 행 스캔 쿼리 1건, 단일 스레드): 플랫폼 스레드는 N 과 무관 (870ms 안팎 — 콜백 비용이 잡음 수준). 가상 스레드는 경합이 없어도
  yield 자체 비용이 있어 N=1000 약 +7%, N=100 약 +35%. → 가상 스레드로 동시 부하를 돌린다면 N=1000 전후를 권장.


## §24. ATTACH 안전 — JVM 전역 파일 소유권, 허용 디렉터리, 재진입 오류 (2026-12-19)

- 문제: 런타임(= 공유 메모리 1개)마다 wal-index 와 잠금 테이블이 따로라, 다른 런타임이 연 파일을 ATTACH 하면 두 런타임이 서로의
  잠금을 못 본다. 재현(이전 코드): a.db·b.db 같은 디렉터리, dsB 를 연 채 A 가 `ATTACH '/db/b.db'`, 양쪽이 각각 300행 쓰기 →
  오류 없이 끝났는데 최종 count 300, integrity ok. **300행이 조용히 사라짐.**
- 선택: 런타임 사이 wal-index 공유는 공유 메모리 모드에선 불가(§21 의 복제 동기화가 있어야 함). 대신 "한 JVM 안에서 한 파일은 한 런타임만"
  을 ATTACH 까지 강제한다.
  - `HostFileOwners`(JVM 전역, 키 = 호스트 절대 경로 normalize): 런타임은 자기 메인 파일을 pin. VFS `jOpen` 이 메인 DB 를 열 때
    `vfs.open_main` import → 다른 런타임 소유면 `SQLITE_CANTOPEN` (즉시 "unable to open database"; BUSY 면 busy_timeout 동안 헛재시도),
    처음 보는 파일이면 그 파일의 `DbOwnerLock`(다른 프로세스 배제)까지 잡고 이 런타임 소유로 등록. 같은 런타임 안 여러 커넥션은 refcount.
    `jClose` → `vfs.close_main` 에서 0 이 되면 해제. DELETEONCLOSE(임시) 파일은 제외.
  - 결과: 다른 DataSource 가 연 파일은 ATTACH 실패, ATTACH 해 둔 동안엔 그 파일로 `SqliteDataSource` 를 만들 수 없음(DbOwnerLock).
- `SqliteOptions(attachDirs = listOf(dir))`: 그 디렉터리를 guest 경로 = 호스트 절대 경로로 preopen → `ATTACH '/abs/dir/x.db' AS x`.
  기본은 DB 파일 디렉터리(`/db`)만.
- 같은 커넥션 재진입(UDF·콜백 안에서 같은 커넥션으로 SQL): 오류로 막으려 했으나 JDBC 회귀 테스트(P0)가 이 패턴을 합법으로 쓰고 SQLite 도 허용한다.
  대신 안전하게 만들었다. 이전 코드는 문장 캐시를 그대로 공유해 같은 SQL 재귀에서 바깥 stmt 를 안쪽이 reset → `bind rc=21 (MISUSE)`,
  또 안쪽이 LRU(64) 를 밀어내면 step 중인 바깥 stmt 를 finalize (use-after-free) 할 수 있었다.
  지금은 `Session.lease/release`: step 중인 stmt 는 빌린 표시, 같은 SQL 재진입은 캐시 밖 임시 stmt, 빌린 동안 밀려난 stmt 는 반납 때 finalize.
- 테스트 `AttachSafetyTest` 4건: 같은 디렉터리 거절 + B 정상 / attachDirs 로 4 커넥션 ATTACH + 그동안 B 단독 열기 거절 + 4 스레드 × 200 동시 쓰기
  → 다시 연 B 에 800행·distinct 800·integrity ok / 허용 안 한 디렉터리 거절 / 재진입(같은 SQL 재귀 fact(10), 바깥 행 순회 중 고유 SQL 150개로 캐시 밀어내기) 결과 정확.
- 한계: 같은 프로세스의 다른 클래스로더·다른 JVM 은 `DbOwnerLock` 파일 잠금으로만 막는다. 런타임 사이 실제 공유가 필요하면 §21 의 SharedVfs 를 전역화해야 한다.


## §25. linear memory 구현 — DirectBufferMemory 기본 (2026-12-19)

- 발견 1 (endive `ByteBufferMemory`): 벌크 `write`/`readBytes` 가 `position(off); put/get(...)` 상대 연산. position 이 페이지 (버퍼)마다
  하나라 두 스레드가 같은 페이지에 벌크 접근하면 서로의 위치로 쓴다. 8 스레드가 페이지 0 의 서로 다른 64바이트 구간에 쓰기·읽기 2만 회 →
  **800회 엇갈림** (`NioBufferMemoryTest`). 원자 연산도 구현이 없어 `Memory` 기본값 (`synchronized (lock(addr))`).
- 발견 2 (endive `ByteArrayMemory`, 지금까지의 기본): JDK 22+ 에서 `MethodHandles.byteArrayViewVarHandle(int[]/long[]/short[])` 은
  원자 접근 모드(getVolatile, CAS, getAndAdd …)를 **지원하지 않는다** (JDK 25 실측: isAccessModeSupported=false, 호출 시 UnsupportedOperationException).
  그래서 ByteArrayMemory 의 int/long 원자 연산은 전부 `synchronized (waitStates.computeIfAbsent(addr, …))` — 주소 박싱 + CHM 조회 + 모니터,
  그리고 원자 연산을 한 번이라도 한 주소마다 WaitState 가 영구히 남는다. SQLite 는 스레드 모드라 malloc·pcache·뮤텍스마다 원자 연산을 한다.
  힙 `ByteBuffer` 도 원자 접근이 안 된다 ("Atomic access not supported for heap buffer"). direct ByteBuffer 는 된다 (정렬 필요).
- `NioBufferMemory` (Java, `org.example.sqlite.core`): 64KiB direct ByteBuffer 페이지. 모든 접근 절대 인덱스
  (`put/get(int, byte[], int, int)`, `put(int, ByteBuffer, int, int)` = memmove, `getInt(off)`). 원자 = `byteBufferViewVarHandle` int/long,
  byte/short = 감싸는 정렬 int 에 CAS 루프. wait/notify = 주소별 ReentrantLock+Condition (wait 하는 주소만). grow 는 페이지 추가 (복사 없음).
  `SqliteOptions(linearMemory = DIRECT_BUFFER | BYTE_ARRAY)`, **기본 DIRECT_BUFFER**.
- 측정 (4코어, JDK 25, 힙 2g, `MemoryBackendBenchTest`, `-Dsqlol.bench=true -Dsqlol.benchHeap=2g`):
  | 부하 | BYTE_ARRAY | DIRECT_BUFFER |
  |---|---|---|
  | 10만 행, 8 커넥션 동시 (스캔 LIKE + ORDER BY + GROUP BY, 쿼리 48) | 32.6s, GC 499ms/143회, 힙 217MiB | **12.9s**, GC 100ms/19회, 힙 57MiB (+direct 20MiB) |
  | 24 커넥션 (쿼리 216) | 168.5s, GC 2307ms/665회 | **63.6s**, GC 394ms/48회 (+direct 105MiB) |
  | 64 커넥션 (쿼리 576) | 499.3s, GC 4876ms/2477회, 힙 500MiB | **173.2s**, GC 1093ms/91회, 힙 60MiB (+direct 333MiB) |
  | 30만 행 큰 인메모리 정렬 (linear 32→79MiB grow) | 24.8s / 25.4s, GC 192·244회 | **9.2s / 8.8s**, GC 3회 |
  | 마이크로: 순차 int 쓰기+읽기 16MiB×8 | **74ms** | 114ms |
  | 마이크로: 4KiB 벌크 쓰기+읽기 256MiB×2 | **54ms** | 86ms |
  | 마이크로: 원자 증가 8M (8 스레드 경합) | 720ms | **171ms** |
  | 마이크로: grow 1페이지 × 4096 | 81ms | 83ms |
  - 순수 메모리 접근은 byte[] 가 1.5배쯤 빠르지만, 실제 부하는 원자 연산(모니터)이 지배해 DIRECT_BUFFER 가 2.6~2.9배 빠르다.
  - grow 비용: 둘 다 페이지 배열이라 큰 배열 복사가 없다 (같음).
  - 앞 절(§21~§23)의 처리량 숫자는 BYTE_ARRAY 기준이었다.
- 주의: direct 메모리는 `-XX:MaxDirectMemorySize`(기본 = 최대 힙) 한도 안. 런타임을 닫아도 GC 가 Cleaner 를 돌려야 반환된다.

### §25 추가: 커넥션별 메모리 모드(§21)에서의 비교 (per-conn-memory 브랜치, `IsolatedWalBenchTest`, `-Dsqlol.mem=…`)
같은 벤치, 각 2회 중 두 번째(워밍업 뒤). 플랫폼 스레드.
| 부하 | 공유 BYTE_ARRAY | 커넥션별 BYTE_ARRAY | 공유 DIRECT | 커넥션별 DIRECT |
|---|---|---|---|---|
| 단일 커넥션 점 조회 | 482µs/건 | 464µs/건 | **83µs/건** | **78µs/건** |
| 1w×2000 | 4025 tx/s | 3705 | **7035** | 6515 |
| 4w×500 + 4r | 쓰기 420, 읽기 569 q/s | 796 / 1667 | **2985** / 19436 | 1884 / **32864** |
| 1w×1000 + 8r | 692 / 283 | 994 / 2491 | **1367** / 27258 | 396 / **45103** |
- 결론: §21 에서 본 커넥션별 모드의 이득(쓰기 2.5배, 읽기 5배)은 대부분 **공유 메모리의 원자 연산 모니터 경합**을 피한 효과였다.
  DIRECT_BUFFER 에선 공유 모드가 쓰기에서 더 낫고, 커넥션별 모드는 읽기만 1.2~1.7배 높다. 대신 reader 가 많으면 wal-index 허브 락
  대기(평균 86~498µs)에 writer 가 밀린다 (1w+8r 에서 쓰기 396 vs 1367 tx/s).

## §26. HeapMemory — 힙 byte[] + 원자 연산만 줄무늬 j.u.c 락 (2026-12-19)

- 동기: 커넥션별 메모리 모드(§21, per-conn-memory 브랜치)는 한 메모리를 사실상 한 스레드가 쓴다. 그러면 원자 연산이 경합할 일이 없으니
  메모리를 힙에 둬 GC 가 보이게 하자 (스레드 없는 wasm 을 따로 빌드하는 대신 — 그건 AOT 클래스·export 래퍼가 하나 더 필요).
- 힙 쪽 제약: JDK 25 에서 byte[] 뷰 VarHandle 도, 힙 ByteBuffer VarHandle 도 int/long 원자 접근이 안 된다(§25).
  그래서 `HeapMemory`: byte[] 페이지, 일반 접근은 byte[] 뷰 VarHandle(락 없음), **원자 연산만** 64개 ReentrantLock 줄무늬
  (8바이트 블록 단위 → 같은 블록의 byte/short/int/long 원자 연산이 서로 원자적). endive ByteArrayMemory 와 달리 주소마다 객체를 만들지 않는다.
- 같이 고친 것: HEAP·DIRECT 둘 다 핫패스에서 volatile 페이지 수를 읽지 않는다 (할당 안 된 페이지 칸은 null → 예외를 out of bounds 로 변환).
- `SqliteOptions(linearMemory = HEAP)`. 기본은 그대로 DIRECT_BUFFER.
- 측정 (`IsolatedWalBenchTest`, 각 2회 중 두 번째):
  | 부하 | 공유 DIRECT | 공유 HEAP | 커넥션별 DIRECT | 커넥션별 HEAP |
  |---|---|---|---|---|
  | 점 조회 | 83.8µs | 77.7µs | 75.5µs | **72.5µs** |
  | 1w×2000 | 7501 tx/s | 7425 | 6623 | 6762 |
  | 4w×500 + 4r | 2506 / 15809 q/s | 2422 / **6647** | 1784 / 28653 | **1969 / 30023** |
  | 1w×1000 + 8r | 1404 / 24075 | 947 / **851** | 384 / 43734 | 443 / 38940 |
  | 회수 (큰 정렬 커넥션을 닫은 뒤) | — | — | 선형 68→4MiB, direct 4MiB | 선형 68→4MiB, 힙 123→57MiB |
  - 커넥션별 모드: HEAP 이 DIRECT 와 같거나 조금 빠르고, 메모리가 힙에 있어 GC 가 압박을 그대로 본다
    (direct 는 작은 힙 객체 뒤에 숨어 있어 GC 가 늦게 돌면 Cleaner 도 늦다 — 측정에선 System.gc 로 강제).
  - 공유 모드: reader 가 많으면 SQLite 뮤텍스 주소에 락이 몰려 HEAP 읽기가 무너진다 (8r: 24k → 0.85k q/s). 공유 모드는 DIRECT.
- 마이크로 (`MemoryBackendBenchTest`): 순차 int — BYTE_ARRAY 83ms, DIRECT 104, HEAP 88 / 원자 증가 8M 경합 — 1282, 388, 313ms.

### §26 커넥션별 메모리 모드 기본값 = HEAP (per-conn-memory 브랜치)
`IsolatedWalGroup(linearMemory = HEAP)` 이 기본. 커넥션마다 메모리가 따로라 원자 연산 락이 경합하지 않고(위 표에서 DIRECT 와 같거나 조금 빠름),
커넥션을 닫으면 그 메모리가 힙 쓰레기가 되어 GC 가 압박을 보고 가져간다. 스레드 없는 wasm 빌드(원자 연산 없이 컴파일)는 이 결과로 보아 불필요.


## §27. 커넥션별 메모리 모드를 정식 옵션으로 + 스레드 없는 전문화 모듈 (2026-12-19, per-conn-memory)

- `SqliteOptions(memoryMode = SHARED | PER_CONNECTION | PER_CONNECTION_NO_THREADS)`. 기본값은 `-Dsqlol.memoryMode` (테스트 전체를 한 모드로), 없으면 SHARED.
  `RuntimeHandle.connectionRuntime()` 이 커넥션(DataSource 커넥션·JDBC 포트·SqliteWal 워커)마다 런타임을 만들고, 그 커넥션이 닫힐 때 같이 닫힌다.
  모든 런타임이 SharedVfs(락·wal-index 원본·페이지 캐시·파일 소유자)를 나눈다. linear memory 기본값은 모드별 (공유 DIRECT_BUFFER, 커넥션별 HEAP).
- 기능 검증 (커넥션별 모드 강제):
  - core 전부 통과 — 공유 메모리 성장을 대조군으로 재는 3건은 해당 없음으로 건너뜀, 보조 스레드 수는 DataSource 의 모든 런타임 합으로.
  - JDBC 471 중 기존 root 권한 1건만 실패 (공유 모드와 같음).
  - `PerConnectionModeTest`: 쓰기 4·읽기 4·체크포인트(PASSIVE 약 100회) 동시 — 유실 0, 읽기 단조, writer 별 k 빈틈 없음, integrity ok /
    체크포인트 안 한 WAL 을 커밋 전 순간에 복사해 열기 — 커밋된 500행만 보임 / ATTACH 한 DB 에 4 커넥션 동시 쓰기 / 커넥션마다 UDF·UDAF + FTS5·RTree.
  - 공유 모드 대비 차이: 커넥션 열기 2~3ms → 5~6ms, 커넥션당 힙 약 4.5MiB (최소 linear 4MiB) — 대신 닫으면 0 으로 돌아온다.
- 전문화 모듈 `chicory-aot/sqlite3-jvm-st.wasm` (build.sh ④): wasm32-wasip1, `SQLITE_THREADSAFE=0`, `SQLITE_MAX_WORKER_THREADS=0`, 비공유 메모리 →
  원자 연산·뮤텍스·thread-spawn 없음. 스레드 빌드에만 있는 export(pthread_*, TLS 전역 76개)는 이름만 같은 stub 을 합성해
  같은 export 래퍼(`JvmVfsModule_ModuleExports`, 이름으로 찾음)를 쓴다. AOT 머신은 별도 `JvmVfsModuleSt` (클래스 약 3.2MB).
  - `JvmVfsRuntime(singleThreaded)`: 커넥션을 child 없이 main 인스턴스에서 직접 실행, 커넥션 락 = main 락 → main/child 가 겹칠 수 없다.
  - 취소: `sqlite3_interrupt` export 도 스택 포인터를 쓴다(진입 시 48바이트 프레임). 실행 중인 문장과 같은 인스턴스라 다른 스레드에서 부를 수 없어서,
    `sqlite3_unit.c` 의 `jvm_db_interrupt_offset()` 으로 얻은 `u1.isInterrupted` 에 JVM 이 직접 1 을 쓴다 (+ full fence).
  - 전문화 모드로 core·JDBC 전부 통과 (보조 스레드 테스트 2건은 해당 없음, 빌드 옵션 테스트는 THREADSAFE=0 확인).
- 측정 (`MemoryModeBenchTest`, 4코어, 20만 행 + 쓰기 테이블, 플랫폼 스레드, 두 번 돌린 값):
  | | SHARED (DIRECT) | PER_CONNECTION (HEAP) | PER_CONNECTION_NO_THREADS |
  |---|---|---|---|
  | 커넥션 열기 | 2.3~3.0ms | 5.2~6.1ms | 5.1~6.1ms |
  | 커넥션 20개 힙 / 닫은 뒤 | +5MiB / 0 | +95MiB / 0 | +89MiB / 0 |
  | 점 조회 | 17.7~18.2µs | 16.8~17.8µs | **16.5~16.6µs** |
  | 20만 행 정렬 | 853~880ms | 807~811ms | **770~774ms** |
  | 4w+4r 쓰기 / 읽기 | 1849~2419 tx/s / 63~66k q/s | 3482~3784 / 66~72k | 3228~4520 / 66~68k |
  | 1w+8r 쓰기 / 읽기 | 695~1151 / 66~75k | 1740~1971 / 83~88k | 1705~2482 / **89~104k** |
  - 전문화의 이득은 작다: 점 조회·정렬 2~5%, 읽기 많은 부하의 읽기 5~18%. 쓰기는 두 번의 측정이 서로 엇갈려 잡음 범위.
    이유: HEAP 메모리에서 원자 연산 비용이 이미 경합 없는 락 한 번이라, 남은 건 SQLite 뮤텍스 호출 자체뿐.
  - 커넥션별 두 모드 모두 이 부하에선 공유 모드보다 쓰기 1.4~2.8배 (§26 의 IsolatedWalBench 와 부하 모양이 달라 비율이 다르다).
- 같이 고친 것: 닫힌 커넥션 런타임을 DataSource 의 진단 목록이 다음 커넥션을 열 때까지 쥐고 있던 것 (close 때 바로 뺀다).


## §28. SQLite 확장 로더 — 조사와 방향 (2026-12-19)

### SQLite 쪽 구조
- `sqlite3_load_extension(db, file, proc)` / SQL `load_extension()`: `SQLITE_LoadExtension` 플래그가 꺼져 있으면 "not authorized" (기본 꺼짐).
  켜는 법은 `sqlite3_enable_load_extension` 또는 `sqlite3_db_config(SQLITE_DBCONFIG_ENABLE_LOAD_EXTENSION)` — 후자는 **C API 만** 켜고 SQL 함수는 계속 막는다.
  파일은 VFS 의 `xDlOpen/xDlSym/xDlClose` 로 연다. 진입점은 `proc` → `sqlite3_extension_init` → 파일명에서 만든 `sqlite3_<이름>_init` 순.
- 진입점 `int init(sqlite3*, char **pzErrMsg, const sqlite3_api_routines *pApi)`. 로드형 확장(SQLITE_CORE 아님)은 sqlite3 API 를
  전부 `pApi->xxx` 함수 포인터(약 280개 필드)로 부른다 → 호스트 함수 테이블 인덱스로 `call_indirect`.
- `sqlite3_auto_extension(init)`: 이후 모든 `sqlite3_open` 이 그 커넥션에 init 을 부른다. **`SQLITE_OMIT_LOAD_EXTENSION` 이어도 남는다** (우리 빌드).
  정적 링크 확장은 `-DSQLITE_CORE` 로 컴파일하면 `pApi` 를 안 쓰고 직접 호출한다.

### 우리 구조에서의 제약 (실측·코드 확인)
- 우리 빌드는 `SQLITE_OMIT_LOAD_EXTENSION=1` — `sqlite3Apis` 표와 load_extension 경로가 없다. 런타임 로드를 하려면 켜야 한다.
- 함수 테이블은 모듈 정의 `790 790` (고정) — 확장 함수 자리가 없다. `-Wl,--growable-table` 필요 (dummy_wip §14 에서 실측).
  → **1.1.0 이후 해결**: build.sh 에 `--growable-table` 추가, 지금은 `(table 790 funcref)` 최대값 없음.
- **테이블과 `__stack_pointer` 는 인스턴스마다 따로**다 (child = 커넥션마다 하나, 모듈 정의 테이블이라 import 가 아님). PIC side module 은
  호출자의 SP 를 import 하고 sqlite 가 그 함수 포인터를 공유 메모리에 저장하므로, 공유 모드에선 **확장 인스턴스를 child 마다 하나씩** 만들어
  각 child 의 테이블·SP 에 묶어야 한다 (dummy_wip 불변식 8: SP 를 공유하면 20만 회 중 20만 회 스택 오염).
- endive AOT 의 `call_indirect` 는 다른 인스턴스 항목을 `Instance.getMachine().call(long[])` 범용 경로로 부른다 (같은 인스턴스는 직접 호출) —
  확장 함수 호출마다 배열 박싱·인터페이스 호출이 붙는다. endive 1.0.1 은 모듈 간 call_indirect 를 타입 인덱스 숫자로 비교해 거부했다
  → **1.1.0 으로 올려서 해결** (아래 시제품이 실제로 교차 인스턴스로 부른다).
- 런타임에 받은 wasm 은 빌드 타임 AOT 가 안 된다: endive 인터프리터(느림) 또는 런타임 컴파일러(로드 때 바이트코드 생성 — 시간·메타스페이스).
  컴파일 결과는 모듈 단위로 재사용 가능하니 JVM 당 1회, 인스턴스화는 커넥션마다.
- 툴체인: threads 타깃 PIC 확장은 wasi-sdk 34 부터 링크되지만, **배포 `libc.a` 가 PIC 가 아니라** `strtod`·`bsearch` 같은 libc 를 쓰는
  실물 확장(sqlite-vec)이 링크되지 않는다 → main 이 그 심볼들을 export(`-Wl,-u,...`)하거나 wasi-libc 를 PIC threads 로 직접 빌드. dummy_wip 는
  이 이유로 로더를 **동결**했다 (명세 구현·end-to-end 그린, 재개 조건 = PIC threads libc).

### 선택지
| | (a) 정적 링크 | (b) 런타임 wasm 로드 | (c) Java 확장 (GC 브리지) |
|---|---|---|---|
| 형태 | 확장 C 를 sqlite3_unit.c 와 같이 `-DSQLITE_CORE` 로 빌드, `install_jvm_vfs` 에서 `sqlite3_auto_extension` 등록 (켜고 끄기는 옵션) | dylink side module 을 `--growable-table` 테이블·공유 메모리에 붙임 (dummy_wip 로더) | `createFunction`/`createAggregate`/윈도/콜레이션 (있음), vtab·VFS 는 C 트램펄린 + 호스트 콜백 (없음) |
| 성능 | 최상: AOT, 같은 인스턴스 직접 호출 | 확장 호출마다 교차 인스턴스 범용 호출 + 인터프리터/런타임 컴파일 | 호출마다 wasm↔JVM 크로싱 (UDF 수준) |
| 공유 모드 | 그대로 | child 마다 확장 인스턴스 + 데이터 1회 배치 (팬아웃) | 그대로 |
| 커넥션별 모드 (§27) | 그대로 (모듈에 들어 있음) | 커넥션(런타임)마다 데이터 배치·ctor·인스턴스화 → 커넥션 열기 비용 증가 | 그대로 |
| 전문화 모드 (스레드 없음) | 그대로 (st 빌드에도 같이 링크) | 오히려 단순: 인스턴스 하나, SP 바인딩·팬아웃 없음. 대신 non-threads PIC 확장 별도 빌드 | 그대로 |
| 비용 | 확장마다 wasm·AOT 크기, 재빌드 필요 | 로더 유지 + endive 1.1.0 + 툴체인 문제 | vtab/VFS 트램펄린 작성 |

### 보안
- wasm 확장은 JVM 밖으로 나가진 못하지만, **같은 linear memory 전체**(DB 페이지 캐시, 공유 모드면 다른 커넥션의 상태)와 main 의 모든 export,
  WASI preopen 범위의 파일을 만질 수 있다 → "샌드박스"가 아니라 "네이티브 확장과 같은 신뢰 수준, 프로세스 탈출만 없음".
- 그래서 (b) 를 하더라도 SQL `load_extension()` 은 계속 막는다 (`SQLITE_LoadExtFunc` 끔). 로드는 Java API 로만 — 바이트 배열/리소스를 받아
  런타임 생성 시 등록, 파일 경로를 SQL 에서 받지 않는다. 우리 VFS 의 `xDlOpen` 은 "등록된 이름만" 돌려주게.
- 커넥션별 모드는 확장의 메모리 오염이 그 커넥션에 갇힌다는 장점이 있다 (락·wal-index 원본·페이지 캐시는 JVM 쪽이라 오염 불가).

### 결론 (권장)
1. **지금은 (a) 정적 링크**. 쓸 확장을 빌드 타임에 고정 링크하고 `SqliteOptions` 로 켜고 끈다. 후보: shell.c 에 들어 있는 ext/misc
   (regexp, decimal, ieee754, sha3/shathree, uint, base64·base85) — SQLite 에 REGEXP 가 내장되어 있지 않아 regexp 가 가장 쓸모 있다.
   sqlite-vec 같은 서드파티도 소스를 받아 같이 링크하는 게 런타임 로드보다 빠르고 단순하다 (libc 심볼은 main 에서 해소).
2. **앱 전용 로직은 (c)**. UDF/UDAF/윈도/콜레이션은 이미 GC 브리지로 된다. 수요가 생기면 다음은 vtab (Java 컬렉션을 테이블로).
3. **(b) 런타임 로드는 dummy_wip 처럼 동결 유지**. 재개 조건: endive 1.1.0 이상, PIC threads libc(또는 main 의 libc export),
   그리고 "빌드 타임에 모를 확장을 사용자가 넣어야 한다"는 실제 요구. 재개한다면 전문화(스레드 없음) 커넥션별 모드가 가장 단순한 첫 대상이다.

### endive 1.1.0 이후 다시 본 결과 — 런타임 로드 시제품 (2026-12-19)
endive 를 1.1.0 으로 올렸다 (코드 변경 없음, 전체 테스트·주요 벤치 회귀 없음). 그 위에서 (b) 의 가장 작은 형태를 만들어 돌려 봤다.

**만든 것**
- `WasmExtension.load(name, wasm, entry, compile)` — dylink side module 을 파싱하고 `dylink.0` MemInfo(메모리 크기·정렬, 테이블 크기)를 읽는다.
  `compile=true` 이고 `run.endive:compiler` 가 클래스패스에 있으면 JVM 당 1회 런타임 컴파일, 없으면 인터프리터.
- `SqliteConnection.loadExtension(ext)` — 그 커넥션의 child 에 붙인다: child 테이블을 `tableSize` 만큼 grow, 정적 데이터를 공유 메모리에
  malloc(0 채움), `Store.register("env", child)` 로 child 의 sqlite3 export·테이블·메모리를 import, `__memory_base/__table_base` 를 덮어쓴 뒤
  인스턴스화 → `__wasm_apply_data_relocs`/`__wasm_call_ctors` → 진입점 `sqlite3_<name>_init(db, 0, 0)`. 정적 데이터는 커넥션을 닫을 때 free.
- 확장은 `SQLITE_CORE` 방식(pApi 없이 sqlite3 함수를 직접 import), libc 없음(`-nostdlib`). 우리 빌드는 계속 `SQLITE_OMIT_LOAD_EXTENSION` —
  SQL `load_extension()` 경로를 안 쓰고 Java API 로만 붙인다 (보안 절의 방침 그대로).
- 테스트 확장 `src/test/resources/ext/half.c` (`half(x)`, 호출 수를 세는 정적 변수 `ext_calls()`), `WasmExtensionTest`.

**새로 찾은 함정 — endive Memory 의 세그먼트 표**
- endive `Memory` 는 data 세그먼트 표를 메모리 객체 하나에 들고 있고, 인스턴스화 때마다 `initialize` 가 그 표를 덮어쓴다.
  확장 모듈을 main 과 같은 메모리 객체로 인스턴스화하자 main 의 표(TLS 세그먼트 포함)가 확장의 1개짜리 표로 바뀌어,
  **다음 커넥션의 pthread spawn(`__wasm_init_tls` 의 memory.init)이 out of bounds** 로 죽었다.
- 해결: `SegmentLocalMemory` — 세그먼트 표만 자기 것으로 갖고 바이트·원자 연산은 전부 공유 메모리로 넘기는 뷰를 확장에 import 시킨다.
  (Kotlin `by` 위임은 Java 인터페이스의 default 메서드를 위임하지 않아, 원자 연산 30여 개를 직접 넘겨야 했다 — 안 하면 default 구현이
  `lock()` 을 불러 UnsupportedOperationException.)

**검증**
- 인터프리터·런타임 컴파일 둘 다: `half(10)=5`, 1만 행 합계, 정적 데이터가 **커넥션마다 따로** 누적, 붙이지 않은 커넥션엔 함수 없음,
  두 커넥션을 두 스레드에서 동시에 20회씩 — 통과. 전체 테스트 core 통과, JDBC 470/471 (기존 root 권한 환경 1건).

**측정** (20만 행 `SELECT sum(f(x))`, 5회 평균)
| | 시간 |
|---|---|
| 내장 `x/2` | 264ms |
| Java UDF (GC 브리지) | 275ms |
| 런타임 로드 확장, 런타임 컴파일 | 252ms |
| 런타임 로드 확장, 인터프리터 | 354ms |
- 런타임 컴파일 1회 119ms (확장 하나, 작은 모듈), 커넥션당 붙이기 중앙값 520µs.
- 교차 인스턴스 범용 호출(`getMachine().call(long[])`) 비용은 이 크기 함수에선 행당 처리에 묻힌다 — 컴파일하면 내장과 차이가 없다.

**남은 장벽**
1. **libc**: 배포 `libc.a` 가 PIC 가 아니라 libc 를 쓰는 실물 확장은 여전히 링크가 안 된다 (`-nostdlib` 시제품만 됨).
   main 이 필요한 libc 심볼을 export 하거나 PIC threads wasi-libc 를 직접 빌드해야 한다.
2. **pApi**: 서드파티 로드형 확장(`SQLITE_EXTENSION_INIT1`)은 `sqlite3_api_routines` 표를 기대한다. 지금 빌드엔 그 표가 없다 →
   `SQLITE_CORE` 로 다시 빌드하거나, OMIT 을 풀고 표만 살려(`load_extension` SQL 은 계속 막고) 진입점에 넘겨야 한다.
3. **정적 데이터 의미**: 커넥션마다 따로다 (네이티브는 프로세스 전체 공유). 전역 캐시를 기대하는 확장은 동작이 다르다.
4. **커넥션별·전문화 모드** (per-conn-memory 브랜치에서 확인): `PER_CONNECTION` 은 그대로 붙고 통과한다 (컴파일 90ms, 붙이기 456µs,
   20만 행 248ms 로 공유 모드와 같다). `PER_CONNECTION_NO_THREADS` 는 메모리가 non-shared 라 threads 타깃 확장이 못 붙는다 —
   지금은 `loadExtension` 이 IllegalStateException. **non-threads 타깃으로 확장을 따로 빌드**해 붙이는 건 다음 일.
5. 테이블은 붙일 때마다 grow 하고 줄지 않는다 (child 와 함께 버려지므로 누수는 아님, 한 커넥션에 같은 확장을 반복해 붙이면 커진다).

**결론 수정**
- (b) 는 이제 "동결"이 아니라 **실험 API 로 쓸 만한 수준**이다: libc 없이 짠 확장, 또는 SQLITE_CORE 방식으로 다시 빌드한 확장은
  런타임 컴파일로 내장 함수와 같은 속도가 나온다.
- 서드파티 실물 확장(sqlite-vec 등)은 여전히 (a) 정적 링크가 맞다 — 장벽 1·2 가 그대로라서.
- 앱 전용 로직은 계속 (c) Java 확장.

## §29. linear memory 정리 — NioBufferMemory(direct) + SegmentMemory(heap) 둘만 (2026-12-19, per-conn-memory)

**왜 힙 원자 연산이 막혔나** — JDK 22+ (JDK-8318966) 에서 heap `ByteBuffer`/`byte[]` 뷰 VarHandle 의 원자 접근이 제거됐다
(배열 원소 정렬 보장이 1 이라서). JDK 21 에선 정렬만 맞으면 된다 (Corretto 21 실측: getAndAdd/CAS OK, 23 은 "Atomic access not supported for heap buffer").
`MemorySegment.ofArray(byte[])` 도 정렬 1 이라 `JAVA_INT` 원자 접근이 alignment 오류. **`ofArray(long[])` 는 8바이트 정렬이라 int/long 원자 접근이 된다.**
`ofArray(long[]).asByteBuffer()` 는 UnsupportedOperationException ("Not an address to an heap-allocated byte array") — ByteBuffer 로 되돌릴 수 없다.
세그먼트 VarHandle 은 byte/short 원자 RMW, `*_UNALIGNED` 레이아웃의 RMW 를 지원하지 않는다 → 좁은 원자 연산은 감싸는 int 에 CAS.

**구현 (LinearMemory 5개 → 2개)**
| 옵션 | 클래스 | 페이지 | 최저 JVM |
|---|---|---|---|
| `DIRECT_BUFFER` (공유 모드 기본) | `NioBufferMemory` (구 DirectBufferMemory) | direct ByteBuffer | **11** |
| `HEAP` (커넥션별 모드 기본) | `SegmentMemory` (신규) | `long[]` MemorySegment | 22 |
- 제거: `BYTE_ARRAY`(endive ByteArrayMemory), §26 `HeapMemory`(줄무늬 락), `HEAP_BUFFER`, off-heap SegmentMemory (direct ByteBuffer 와 같은 일).
- `NioBufferMemory` 는 `src/compat/java` 소스셋에서 `--release 11` 로 따로 컴파일 (모듈 나머지는 25). 생성자 옵션 `Pages.DIRECT | HEAP`.
  - 절대 벌크 `get/put(int, byte[], …)` (13+), `put(int, ByteBuffer, …)` (16+) 는 `MethodHandles.publicLookup()` 으로 클래스 초기화 때 찾아
    `static final` (invokeExact). 없으면 호출마다 `duplicate()` 뷰 — 공유 position 없음. JDK 25 마이크로벤치에서 직접 호출 대비 손해 없음.
  - `Pages.HEAP` + 공유 메모리는 heap 원자 접근이 되는 JVM(11~21)에서만, 22+ 면 생성 시 UnsupportedOperationException.
    비공유면 원자 연산 = 일반 접근 (스레드 하나). `capabilities()` 로 고른 경로 확인.
  - JDK 11/17/21/23/27 독립 하네스 (8스레드 벌크 경합, 좁은/넓은 원자 경합, 페이지 걸친 겹침 copy·fill·LE, trap) 전부 통과.
- 두 구현 모두 어긋난 원자 연산은 `WasmRuntimeException("unaligned atomic")`, `lock(int)` 은 도달 불가 (Memory 기본 원자 연산만 부르는데 전부 덮음).

**측정** (`MemoryBackendBenchTest`, 동시 커넥션 스캔+정렬+GROUP BY, JDK 25, 1회)
| | DIRECT_BUFFER | 구 HEAP(줄무늬) | SegmentMemory | off-heap Segment |
|---|---|---|---|---|
| C=8 | 5.95s | 6.51s | 5.97s | 5.82s |
| C=24 | 25.3s | 26.7s | 24.9s | 25.4s |
| C=64 | 64.8s, GC 1053ms/133회 | 129.7s, GC 1705ms/734회 | 67.1s, **GC 435ms/55회** | 68.1s |
- 마이크로: 경합 원자 증가 8M 은 줄무늬 락(72ms)이 CAS(347~446ms)보다 빠르지만, 실부하(C=64)에선 SegmentMemory 가 2배 빠르다.

**C 문자열 특화 (SegmentMemory)** — `readCString`/`writeCString` 을 페이지 세그먼트의 `getString`/`setString` 으로.
- 길이를 아는 `readString` 은 특화하지 않는다: JDK 25 `getString` 도 내부가 `byte[]` 복사 + `new String` (javap 확인), 길이 받는 판은 없음.
- 읽기: NUL 이 페이지 안이면 `getString` (JDK SWAR strlen), 페이지를 넘으면 IOOBE → 정렬 워드 SWAR `strlen` + readBytes.
  `CStrings.cstr` 는 `SegmentMemory` 면 이 경로 (NioBufferMemory 는 기존 readLong SWAR).
- 쓰기: 최악 길이(UTF-8 char 당 3) + NUL 이 페이지 안에 확실히 들어가면 `setString` — ASCII 호환 String 은 내부 바이트를 바로 복사 (할당 없음).
  endive 기본은 `writeString(addr, s + "\0")` (연결 + getBytes).
- 종단자 의미는 endive 와 같게 항상 0 바이트 하나: getString/setString 은 charset 따라 폭이 바뀌므로 UTF-8/ASCII/Latin-1 만 세그먼트 경로.

| NUL 종단 읽기 (JDK 25, ns) | 7B | 24B | 100B | 1000B |
|---|---|---|---|---|
| endive 기본 (바이트마다 read) | 41.5 | 59.5 | 206 | 1227 |
| CStrings cstrlen(readLong) + readString | 62.9 | 49.3 | 58.6 | 262 |
| SegmentMemory.readCString | **12.6** | **15.1** | **23.0** | **128** |

## §30. JVM 가상 테이블 (2026-12-19, per-conn-memory)

설계: `docs/superpowers/specs/2026-12-19-jvm-virtual-tables-design.md`, 계획: `docs/superpowers/plans/2026-12-19-jvm-virtual-tables.md`.

**경로** (UDF §19 와 같은 모양): SQLite → `helpers.c` 트램펄린 21개 (`sqlite3_module` 3개: 일반 `xCreate==xConnect` (eponymous +
CREATE) / eponymous 전용 `xCreate=0` / `create()` 를 덮은 모듈용 `xCreate` 따로 — **SQLite 는 xCreate==xConnect 일 때만 eponymous 를 허용**.
덮었는지는 리플렉션으로 보되 Kotlin 이 구현 클래스에 내보내는 ACC_BRIDGE 스텁은 덮은 것으로 치지 않는다)
→ 브리지 `gc_vt(op, h, a..e)` → host import `host.vt(env, obj, op, a..e) : rc` → `VtabDispatch` → 사용자 객체.
- 슬롯: 모듈·테이블 = 등록 슬롯(`gc_fn_put` / `gc_udf_destroy`, `$fnlive`), 커서 = 일시 슬롯(`gc_obj_put` / `gc_obj_drop`, `$live`).
- 메모리 (불변식 4): `jvm_vtab{base, h@12}`/`jvm_vcursor{base, h@4}` 는 C 가 sqlite3_malloc/free. zErrMsg·*pzErr·idxStr 은
  C 헬퍼(`jvm_vt_set_error`, `jvm_set_errmsg`, `jvm_index_set_idxstr`)가 sqlite3_mprintf. `sqlite3_vtab_config` 는 가변 인자라 `jvm_vtab_config` 래퍼.
- `sqlite3_index_info` 오프셋은 helpers.c `_Static_assert` 로 고정 (Kotlin `IndexInfo` 와 짝).
- 예외는 wasm 을 관통하지 않는다: rc + 메시지. **xEof 는 오류를 못 돌려주므로** eof 는 xFilter/xNext 끝에서 바로 평가해 캐시
  (던지면 그 호출의 rc), xEof 는 캐시만 반환. (처음엔 "다음 호출에서 던지기"였는데 `SELECT 1 … LIMIT 1` 처럼 컬럼을 안 읽는 쿼리에서
  예외가 삼켜지고 가짜 행이 나왔다 — 최종 리뷰에서 발견.)
- 가상 테이블은 rowid 유일성을 스스로 지켜야 한다 (SQLite 가 검사하지 않음) — 쓰기 컬렉션 테이블은 충돌 시 `UNIQUE constraint failed: rowid`.
- **SQLite 는 CREATE VIRTUAL TABLE 에서도 xBegin/xSync/xCommit 을 부른다** (새 테이블을 트랜잭션에 넣음) — 읽기 전용 모듈도 훅이 있어야 한다 (기본 no-op).
- **실패한 문장은 문장 단위 세이브포인트(xSavepoint/xRollbackTo)로 되돌린다** — 쓰기 컬렉션 테이블이 이걸로 명시적 트랜잭션 안의 실패 문장만 되감는다 (테스트로 확인).

**API** (`org.example.sqlite.core`)
- 저수준: `VirtualTableModule`/`VirtualTable`/`VirtualCursor`, `IndexInfo`(제약·정렬·columnsUsed·distinct, Constraint.use/
  useAsInList/rhsValue/collation, idxNum/idxStr/orderByConsumed/estimatedCost/estimatedRows/uniqueScan), `FilterArgs.inValues`,
  `VtabUpdate`(Insert/Update/Delete + Unchanged — key 는 rowid 또는 WITHOUT ROWID 의 PRIMARY KEY), `VtabContext.config/onConflict`,
  `ColumnContext.noChange`, `VtabException(rc)`/`VtabConstraintException`. `SqliteConnection.createModule/dropModule`.
- 편의: `createTableFunction(name, columns, params: List<TableParam>) { args -> rows }` (eponymous, HIDDEN 파라미터 컬럼,
  기본값, 조인 인자, 필수 인자 누락 = `range: missing argument 'stop'`),
  `createCollectionTable(name, Iterable<T>, columns)` (라이브 읽기), `createCollectionTable(name, MutableMap<Long, T>, columns, toEntity)`
  (rowid = 키, rowid EQ 조회, 되돌리기 로그로 ROLLBACK·ROLLBACK TO·실패 문장 반영).
- JDBC: `org.example.sqlite.jdbc.VirtualTables.create(conn, name, module[, eponymousOnly])`/`drop`. `sqlite-jdbc` 는 코어를 `api` 로 의존.
- 등록은 커넥션별. 콜백 안에서 같은 커넥션으로 SQL 실행은 미지원.

**측정** (`VirtualTableBenchTest`, `-Dsqlol.bench=true`, 100만 행 `sum`, JDK 25)
| | ms | ns/행 |
|---|---|---|
| 테이블 값 함수 `range(1, 1e6)` | 1089 | 1089 |
| 재귀 CTE | 6450 | 6450 |
| 컬렉션 테이블 (`List<Long>`) | 1091 | 1091 |
| 실제 테이블 스캔 (페이지 캐시 경유) | 1569 | 1569 |
- 행당 경계 비용(xNext+xEof+xColumn ≈ 3회 wasm→JVM)이 1µs 남짓 — 같은 값을 SQL 로 만드는 재귀 CTE 보다 6배 빠르다.

**검증**: `VirtualTableTest`(14) · `VirtualTableWriteTest`(7) · `TableFunctionTest`(5) · `CollectionTableTest`(5) ·
`VirtualTableModesTest`(SHARED/PER_CONNECTION/PER_CONNECTION_NO_THREADS × 커넥션 6 동시) · JDBC `VirtualTablesJdbcTest`(2).

**남은 것**: xFindFunction(함수 오버로드), xShadowName(숨은 저장 테이블 보호), xIntegrity, 콜백 안 SQL 실행, DataSource 수준 자동 등록.

**툴체인 갱신 (기능 변화 없는 기준선 재빌드)**: wasi-sdk-34 + binaryen version_134 + wasm-tools 1.264.
- wasi-sdk-34 는 `wasm32-wasi-threads` 별칭을 없앴다 → build.sh 가 `wasm32-wasip1-threads` (같은 타깃, 33 에서도 유효).
- binaryen 134 의 `--all-features` 는 compact import section 을 켠다 (import 를 모듈별로 묶는 새 인코딩, 130 엔 없음) →
  endive 파서 호환을 위해 모든 `wasm-merge` 에 `--disable-compact-imports`. 재빌드 후 import 목록은 이전과 동일,
  export 차이는 wasi-libc 내부 심볼뿐 (`__wasi_init_tp` 제거 — @Disabled 스파이크만 이름으로 참조).
- 기준선: :modules:sqlite 104 (SHARED·NO_THREADS 실패 0), :modules:sqlite-jdbc 471 실패 0.

## §31. PagedMemory — 페이지 단위 linear memory 통합 (2026-12-20, 브랜치 `paged-memory`)

§29 의 두 구현(`NioBufferMemory` 618줄, `SegmentMemory` 531줄)은 둘 다 "64KiB 페이지 배열" 이고 페이지 저장소만 달랐다.
경계 검사·페이지 걸친 조립·grow·좁은 원자 CAS·wait/notify·데이터 세그먼트·C 문자열이 두 벌이었다 → 하나로.
설계: `docs/superpowers/specs/2026-12-20-paged-memory-design.md`, 계획: `docs/superpowers/plans/2026-12-20-paged-memory.md`.

**구조**
| 클래스 | 소스셋 | 내용 |
|---|---|---|
| `PagedMemory` | compat (`--release 11`) | endive `Memory` 구현 하나. `Page[]` + 위 공통 로직 전부. `PagedMemory(limits, PageAllocator)` |
| `Page` | compat | 64KiB 한 장의 추상 클래스 — 페이지 안 오프셋만 (경계 검사 없음): 일반 8/16/32/64 LE, 32/64 원자, 벌크, `copyTo`, `indexOfZero`(SWAR), C 문자열 훅 |
| `BufferPage` | compat | `ByteBuffer` (direct/heap/mapped). 절대 인덱스, 절대 벌크는 `publicLookup` MethodHandle. `direct()`, `heap()`, `HEAP_ATOMICS` |
| `ArrayPage` | compat | `byte[]` + `byteArrayViewVarHandle`. `allocator()`, `ATOMICS` (JDK 25 = false → 비공유 전용). `LinearMemory` 옵션엔 없음 |
| `SegmentPage` | main (22+) | `MemorySegment` (힙 `long[]`/네이티브/mapped, 크기 65536·정렬 ≥8 검사). `heap()`. C 문자열 = 세그먼트 `getString/setString` |
- `LinearMemory.DIRECT_BUFFER` = `PagedMemory + BufferPage.direct()`, `HEAP` = `PagedMemory + SegmentPage.heap()`. 바깥 API 그대로.
- 닫힌 계층: `Page` 생성자가 package-private. `sealed` 는 안 쓴다 — Java sealed 는 `--release 11` 불가, Kotlin sealed 는 같은 컴파일 모듈 제약이
  compat/main 분할과 충돌, JIT 는 sealed(`PermittedSubclasses`)를 devirtualization 에 쓰지 않는다(CHA + 타입 프로파일).
- 공유 메모리 + 원자 불가 allocator → 생성 시 `UnsupportedOperationException`. allocator 의 `atomic()` 만 믿지 않고 페이지마다 `Page.atomic()` 확인 (생성자 = 예외, grow = -1). 원자 불가 페이지는 원자 메서드 = 일반 접근(비공유 전용).
- 페이지 혼합이 가능하다 (`replacePage` 는 지금은 패키지 내부·테스트 전용). `-shm` mmap 이나 커넥션 간 공유 페이지를 꽂는 기반 — 미구현.
- 줄 수: 1149 → 1031 (Page 구현 셋이 메서드 목록을 각자 가져서 기대보다 덜 줄었다; 공통 로직은 한 곳).

**검증**: `PagedMemoryTest` 15개 — 공유 가능한 allocator 마다(direct, SegmentPage, 이 JVM 에서 되면 heap/ArrayPage) 병렬 벌크 경합,
좁은/넓은 원자 + 페이지 마지막 정렬 워드, trap·LE·grow, 겹치는 copy 양방향(경계 둘), grow 와 동시 접근, C 문자열(endive 기본과 동등),
혼합 페이지(Segment/Buffer/Array/Segment) 경계 걸친 값·copy·fill·C 문자열, SegmentPage 크기·정렬 거부, 실제 DB 동시 쓰기.
전체: sqlite 3모드 각 151 (기존 142 + PagedMemoryTest 15 − 옮겨 온 NioBufferMemoryTest 6) / jdbc 473, 실패 0.

**성능 게이트** (`MemoryBackendBenchTest`, JDK 25, 셀마다 3회 중앙값, 기준선 = 변경 전 `7ba1933` 같은 머신 재측정)
| 셀 | 기준선 ms | PagedMemory ms | 비율 |
|---|---|---|---|
| DIRECT C=8 | 6554 | 6655 | 1.015 |
| HEAP C=8 | 6771 | 6508 | 0.961 |
| DIRECT C=24 | 23549 | 23321 | 0.990 |
| HEAP C=24 | 23927 | 24361 | 1.018 |
| DIRECT C=64 | 61917 | 65287 | 1.054 |
| HEAP C=64 | 65585 | 66646 | 1.016 |
- 기하평균 1.009 (≤ 1.05), 최대 1.054 (≤ 1.10) → 통과.
- 눈여겨볼 것: DIRECT C=64 GC 962~1197ms → 1342~1419ms (횟수 144~165 → 170~184). 후보였던 `BufferPage.fill` 의 페이지 조각마다
  `byte[]` 할당은 뒤의 개선에서 없앴다 (아래). 마이크로 순차 int 는 HEAP 101~106 → 111~124ms (Page 가상 호출 한 단계), DIRECT 는 그대로.
- JVM 에 살아 있는 Page 타입이 2개(BufferPage·SegmentPage)라 핫 경로는 bimorphic. 테스트처럼 3종을 한 JVM 에서 섞으면 megamorphic 이 되므로
  벤치는 단독 실행 (`--tests MemoryBackendBenchTest`).

**머지 후 개선 (최종 리뷰에서 미룬 것들, 각각 실패하는 테스트 먼저)**
- `BufferPage.fill` (0 아닌 값): 조각마다 `byte[len]` 할당 → 할당 없는 절대 `putLong` 루프 (앞뒤 정렬 안 된 바이트만 `put`).
  `fill 0 아닌 값 - 페이지마다 배열을 새로 만들지 않는다`: 4MiB fill 할당 4,227,776B → 16KiB 미만 (ThreadMXBean).
- `BufferPage` 생성자: direct 버퍼 시작이 8바이트 정렬이 아니면 `IllegalArgumentException` (`alignmentOffset(0, 8)`) — 나중에 mapped/slice 페이지를
  꽂을 때 VarHandle 원자 연산이 날 예외로 터지지 않게.
- `grow`: 페이지 할당이 실패하면(`OutOfMemoryError: Direct buffer memory` 등) 예외 대신 -1. 지역 배열에 먼저 만들고 다 되면 공개하므로
  실패해도 크기·페이지 표가 그대로 (예전 두 클래스부터 있던 문제).
- **compat 하네스** `src/compatHarness/java/.../CompatHarness.java` (`--release 11`) + `./gradlew :modules:sqlite:compatHarness` → JDK 11·17·21 toolchain 으로
  각각 실행 (JUnit 테스트는 JDK 25 바이트코드라 옛 JVM 에서 못 돈다). JDK 25 가 못 밟는 heap ByteBuffer·`byte[]` 원자 true 경로(11~21)와
  절대 벌크 MethodHandle 없는 `duplicate()` 경로(JDK 11: `absBulk=false`)를 덮는다: 공유 allocator 마다 병렬 벌크 경합, 좁은/넓은/경합 원자,
  페이지 끝 좁은 원자, trap·LE, 겹치는 copy, fill, 페이지 걸친 C 문자열; 원자 불가 allocator 의 공유 거부. 3개 JDK 모두 OK.

## §32. 네이티브 호환 락 (opt-in) — fcntl 바이트 락 + mapped `-shm` + 호스트 파일 I/O (2026-12-20, 브랜치 `native-locking`)

`SqliteOptions(nativeLocking = true)` (기본값 = 시스템 속성 `sqlol.nativeLocking`) 이면 네이티브 SQLite(unix VFS)와 **같은 파일·같은 락**으로
다른 프로세스(네이티브 `sqlite3`, 다른 JVM)와 한 WAL DB 를 동시에 쓴다. 기본 모드는 코드 경로·동작 그대로.
설계: `docs/superpowers/specs/2026-12-20-native-locking-design.md`, 계획: `docs/superpowers/plans/2026-12-20-native-locking.md`.

**구조**
| 부분 | 파일 | 내용 |
|---|---|---|
| 호스트 파일 I/O | `os_jvm.c` (`vfs.f_open/read/write/sync/size/truncate/close`, export `jvm_set_native_locking`) | 메인 DB·WAL 만 WASI 대신 JVM 채널로. 짧은 읽기 = 0 채움 + `SHORT_READ`, sector 4096, `POWERSAFE_OVERWRITE` |
| 채널 표 + 바이트 락 | `HostFiles` (프로세스 전역) | 정규 경로당 `FileChannel` 하나 + 참조 수. 락이 남아 있으면 마지막 락을 풀 때 닫는다 — POSIX "아무 fd 나 닫으면 그 파일의 락 전부 해제" 함정 방지 |
| 2단 락 | `JvmVfsLocks.outer` → `ProcessLocks` → `HostFiles` | 안쪽 = JVM 안 커넥션 간(그대로), 바깥 = **프로세스 수준 상태가 바뀔 때만** fcntl (os_unix.c `unixInodeInfo` 역할) |
| wal-index | `MappedShm` | region 쌍이 처음 필요할 때 guest `malloc(128KiB)` 안의 64KiB 정렬 페이지를 `-shm` 파일 매핑 페이지로 `PagedMemory.replacePage` — 메모리 백엔드와 무관하게 **항상 `BufferPage`(MappedByteBuffer)** (아래 성능 참고) |
| 모드 혼용 차단 | `DbOwnerLock.acquire(shared=)` | 사이드카 `<db>.jvmlock`: 기본 모드 = exclusive, opt-in = shared → 서로 거부 (명확한 메시지). 마지막 shared 는 exclusive 로 바꿔 지운다 |

**바이트** (os_unix.c 와 같음): DB `PENDING=0x40000000`, `RESERVED=+1`, `SHARED_FIRST=+2`, `SHARED_SIZE=510`; `-shm` 슬롯 i = `120+i`, `DMS=128`.
- SHARED = PENDING shared → SHARED 범위 shared → PENDING 해제. RESERVED/PENDING = 그 바이트 exclusive. 전부 `tryLock`(실패 = BUSY, 예상 밖 예외 = `IOERR_LOCK`).
- EXCLUSIVE: Java 는 승격이 없어 SHARED 범위 shared 를 **풀고** exclusive. 그 틈에 새 SHARED 는 못 들어온다(우리가 PENDING 을 쥠, SHARED 획득이 PENDING 을 먼저 거침).
  실패하면 shared 를 다시 잡고 BUSY, PENDING 은 쥔 채 (os_unix 와 같음 — 새 reader 를 막아 writer 굶주림 방지). 내리기도 같은 논증.
- DMS: 프로세스가 그 `-shm` 을 처음 쓸 때 exclusive 가 되면 유일한 사용자 → 0 바이트 절단 → 풀고 shared. 강등이 없어 생기는 틈에 들어온 프로세스도 자르지만
  아직 아무도 wal-index 를 안 쓴 시점이라 결과가 같다.
- `-shm` 은 64KiB 단위로 키운다 (파일이 비었고 `bExtend==0` 이면 0) — **O_APPEND 로 끝에 0 을 덧붙이기만** (아래 두 번째 리뷰). 페이지 상한 = 128쌍(8MiB, 256 region ≈ 100만 프레임), 넘치면 `IOERR_SHMMAP`.
- `shm_map` import 에 conn 인자 추가 (음수 = -rc): 런타임의 마지막 사용자 연결이 `xShmUnmap` 할 때 매핑을 거둔다. 연결 없이 매핑을 들고 있으면
  네이티브가 지운 `-shm`(옛 inode)을 계속 보게 된다 — 반드시 거둔다. `deleteFlag` 면 os_unix 처럼 unlink.
- 커넥션별 모드: 런타임마다 같은 파일 구간을 자기 arena 에 매핑 (OS 페이지 캐시로 공유) — `ShmReplica`/`ShmHub` 안 씀. JVM 페이지 캐시 꺼짐.
- 열 때 `journal_mode=WAL` 이 `wal` 이 아니면 열기 실패 (WAL 전용).

**같이 고친 기존 버그** — `DbOwnerLock` 의 정체성 재검증(토큰 왕복)이 사이드카를 **두 번째 fd 로 열었다 닫아** POSIX 에선 그 순간 락이 풀렸다.
즉 기본 모드의 "다른 프로세스가 열면 거부" 가 실제로는 동작하지 않았다 (자식 JVM 테스트로 재현). → 경로 stat 의 `fileKey`(dev, ino)를 열기 전·후·잠근 뒤
비교 (fd 를 새로 안 연다). fileKey 없는 FS 는 토큰 왕복 + 두 번째 fd 를 락을 놓을 때까지 유지.

**제약**: ~~Windows 거부~~ (§34 에서 지원), `PER_CONNECTION_NO_THREADS` 거부 (원자 연산 없는 모듈), 같은 JVM 의 두 런타임 공유는 범위 밖(`HostFileOwners` 그대로),
WAL 전용, arena 한도, `-shm` 크기는 64KiB 단위(바이트 단위 동일성 포기, `readonly_shm` 범위 밖), `IsolatedWal` 경로 미지원.
JDBC·`SqliteWal` 은 옵션이 없어 시스템 속성으로만 켜진다. 네이티브 CLI 는 사이드카를 안 보므로 **기본 모드** 와 CLI 의 혼용은 여전히 못 막는다.

**검증** (새 테스트 31개): `HostFilesTest` 11 (아래 최종 리뷰 4개 포함) (자식 JVM `LockProbe` 와 겨룸: SHARED 공존, RESERVED 배타, PENDING 이 새 SHARED 차단, EXCLUSIVE 승격 실패 시
SHARED 복구, shm 슬롯, DMS 절단, close 함정), `NativeLockingOptionsTest` 3, `NativeLockingIoTest` 8 (HostFiles 경유, 다른 프로세스 EXCLUSIVE/WAL 쓰기 락/
RESERVED 반영, `-shm` 디스크·헤더 3007000·마지막 연결 때 삭제, 커넥션별 모드, arena 소진 = I/O 오류 후 무결), `NativeLockingInteropTest` 9 (모드 혼용 거부 3종 +
기본 모드끼리 거부, 롤백 저널 → WAL, `/usr/bin/sqlite3` 와 번갈아 300+300 커밋 + `wal_checkpoint(TRUNCATE)`, 두 JVM 동시 쓰기, kill -9 후 sqlol 먼저/sqlite3 먼저).
- 전체 (최종 리뷰 반영 후, HostFilesTest 11): 기본 3모드 sqlite 각 182 / jdbc 473, 실패 0. `-Dsqlol.nativeLocking=true` (SHARED, PER_CONNECTION): sqlite 182 / jdbc 473, 실패 0.
- 두 번째 리뷰 반영 후 (새 테스트 +8 → 39: HostFilesTest 13, NativeLockingIoTest 12, NativeLockingInteropTest 10, IsolatedWalTest +1): 기본 3모드·opt-in 2모드
  모두 sqlite 190 / jdbc 473, 실패 0.
  opt-in 에서 건너뛰는 것: `VirtualTableModesTest.PER_CONNECTION_NO_THREADS` (설계상 거부), `JvmPageCacheTest` 일관성(캐시 꺼짐 — 적중 검사 무의미).

**성능 기록** (`MemoryBackendBenchTest`, SHARED, 같은 날 같은 기계, 각 1회 — 두 번째 리뷰 반영 후)
| 셀 | 기본 ms | opt-in ms | 비율 |
|---|---|---|---|
| DIRECT C=8 | 6545 | 6451 | 0.99 |
| HEAP C=8 | 6428 | 6634 | 1.03 |
| DIRECT C=24 | 24700 | 24292 | 0.98 |
| HEAP C=24 | 24509 | 24498 | 1.00 |
| DIRECT C=64 | 61994 | 64132 | 1.03 |
| HEAP C=64 | 64785 | 67859 | 1.05 |
| DIRECT grow | 8448 / 8443 | 8597 / 8409 | ≈1.0 |
| HEAP grow | 8840 / 9123 | 8916 / 8921 | ≈1.0 |
- **고친 회귀 (grow 2.2배)**: 처음엔 "호스트 I/O 힙 복사 + 페이지 캐시 꺼짐" 으로 추정했지만 틀렸다 — `grow` 는 I/O 가 거의 없는 인메모리 정렬이다.
  JFR: wasm 정렬 비교 함수(`func_957`, 레코드 비교)에서 C2 `unstable_if` deopt 가 **`action=none` 으로 수백만 번** (재컴파일 한도 소진 → 그 분기마다 인터프리터).
  단독 실행은 정상이고 같은 JVM 에서 HEAP 셀(C=8/24/64)을 먼저 돌린 뒤에만 느렸다. 원인 = HEAP 메모리(`SegmentPage` = 힙 `long[]` 세그먼트)에
  **매핑(native) 세그먼트 페이지를 섞은 것** — 인라인된 세그먼트 접근 코드의 프로필이 갈라져 deopt/재컴파일이 반복된다. `Arena.ofShared` → `ofAuto`
  (close handshake 제거) 로는 그대로(19.5s)였고, 매핑 페이지를 항상 `BufferPage`(MappedByteBuffer) 로 바꾸자 9.0s. 교훈: **한 `PagedMemory` 안의
  같은 Page 클래스에 다른 백킹 구현을 섞지 말 것** (Page 클래스 자체가 둘인 건 괜찮다 — 이미 JVM 전체에서 DIRECT/HEAP 두 종류).
- 쿼리 부하는 기본과 같은 범위(-2~+5%, 1회 측정 잡음 수준).

**최종 리뷰 반영** (각각 실패 테스트 먼저)
- **인터럽트**: `FileChannel` 의 read/write/size/truncate/force/map 은 호출 스레드가 인터럽트돼 있으면 채널을 닫는다 → 그 fd 의 락이 프로세스 전체에서 풀림
  (guest 는 호출자 스레드에서 돌아 `Future.cancel(true)` 가 닿는다). → I/O 는 같은 fd 의 `RandomAccessFile`(seek+read, 파일마다 직렬 — 인터럽트 무관),
  매핑은 전용 데몬 스레드 `sqlol-shm-map`, `tryLock`/`release` 는 원래 무관. sync 는 항상 fsync (fdatasync 구분 없음).
- ~~`-shm` 확장은 WAL 쓰기 락(슬롯 0)을 쥔 쪽만~~ → 두 번째 리뷰에서 O_APPEND 로 바꿈 (아래).
- 사이드카: shared 는 마지막 shared 의 삭제용 exclusive 틈을 50×10ms 기다린다. 같은 JVM 두 번째 acquire 는 **채널을 열기 전에** 거부 (열었다 닫으면 첫 소유자 락이 풀림 — 기존 버그).

**두 번째 리뷰 + 미룬 것 정리** (각각 실패 테스트 먼저)
- **읽기 쪽 `-shm` 확장 (BUSY/PROTOCOL)**: 네이티브는 32KiB region 단위로 키우고 우리는 64KiB 쌍으로 매핑한다 → `sqlite3` 가 쓰기 트랜잭션을 쥔 채 `-shm` 이
  32KiB 면 JVM reader 가 쌍 0 을 못 늘려 `WAL_RETRY` ~10초 뒤 `SQLITE_PROTOCOL` (쌍 > 0 이면 읽기 도중 BUSY). → `extendShm` 은 별도 **O_APPEND fd** 로
  끝에 0 을 덧붙이기만 — 커널이 그 순간의 EOF 에 쓰므로 남이 써 넣은 바이트를 절대 덮지 않아 락이 필요 없다 (조금 더 커질 수는 있다, 무해).
  덧붙이기 fd 는 POSIX close 함정 때문에 raf 와 함께 락이 없을 때만 닫는다. (`NativeLockingInteropTest` "sqlite3 가 쓰기 중이어도 읽기는 막히지 않는다")
- **사이드카 별칭**: 같은 JVM 두 번째 acquire 검사가 경로 문자열 키라 심볼릭 링크 디렉터리·대소문자 무시 APFS·하드 링크로 우회 → 두 번째 fd 를 열었다
  닫아 첫 소유자 락이 풀렸다. → 레지스트리 키 = 경로 + **fileKey**(열기 전 stat), acquire 전체를 JVM 전역 락으로 직렬화, 겹침 예외 채널은 닫지 않는다.
- **사이드카 인터럽트**: shared 대기의 `Thread.sleep` 이 `InterruptedException` 을 던져 채널(fd)이 새고, 나중에 GC 가 닫으면 남의 락이 풀린다. → 모든
  실패 출구에서 채널을 닫고, acquire 동안 인터럽트 플래그를 내렸다가 끝에 되살린다 (채널 I/O 가 인터럽트로 닫히지도 않게). `close()` 멱등.
- **EXCLUSIVE 실패로 남은 PENDING**: 바깥 단이 PENDING 을 쥔 채 BUSY 를 돌려줘도 안쪽 레벨은 RESERVED 에 머물러 같은 JVM 의 새 SHARED 가 통과했다 →
  안쪽에도 PENDING 으로 기록 (os_unix 와 같음, 풀기는 unlock 이).
- **비정상 close 의 락 누수**: 커넥션을 닫지 않고 런타임이 닫히면 그 커넥션의 안쪽/바깥 락(예: WAL 쓰기 락)이 JVM 수명 내내 남았다 →
  `JvmVfsLocks.releaseOwner(connTag)`.
- **`f_open` CREATE 플래그**: CREATE 없이 연 없는 파일을 만들었다 → `SQLITE_CANTOPEN`. `HostFiles.guarded` 는 RuntimeException 도 rc 로 (wasm 관통 금지).
- **커넥션별 opt-in 의 arena**: 런타임마다 8MiB+64KiB 를 미리 malloc (커넥션 64개면 0.5GiB) → 쌍이 처음 필요할 때 호출한 인스턴스의 `malloc` 으로 지연 할당
  (한 쌍 = 128KiB). `nativeLocking` 은 `PagedMemory` 가 아니면 명확한 메시지로 거부.
- `IsolatedWalGroup` 생성 실패(예: `.tmp` 가 파일) 시 소유 락이 남아 같은 JVM 에서 그 DB 를 다시 못 열던 것.
- 테스트: shared 대기 테스트의 홀드를 300 → 100ms (부하 시 예산 ~500ms 에 근접).

**판단으로 남긴 것** (고치지 않음 — 이유와 비용)
- **한 파일을 두 guest 이름으로** (심볼릭 링크 등) — 조사 결과 대부분 이미 된다: SQLite `unixFullPathname` 이 WASI 안에서도 링크를 풀어
  `link.db`·`./`·`sub/../` 가 모두 `/db/a.db` 가 된다 (`-wal` 도 하나). 대소문자 별칭(`A.db`)은 사이드카 fileKey 로 거부된다.
  **진짜 버그 하나를 찾아 고쳤다**: endive 1.1.0 `path_readlink` 가 링크 대상의 **마지막 이름만** 돌려줘(`link.getFileName()`)
  `sub/up.db -> ../a.db` 가 `/db/sub/a.db` 로 풀려 **엉뚱한 빈 DB 를 새로 만들었다** (기본·opt-in 모두, 네이티브 sqlite3 는 정상).
  → `JvmVfsRuntime.readlink` 가 이 import 만 감싸 원래 링크 내용을 돌려준다 (호스트 절대 경로는 preopen 안이면 guest 경로로, 오류는
  원래 구현에). endive 는 고치지 않음 (함정 5 와 같은 방침). 남은 것: 하드 링크·preopen 밖을 가리키는 링크(열기 실패 = 안전).
- **쓰기 불가 파일의 읽기 전용 대체 열기**: 지금은 `CANTOPEN` (안전하게 실패). 지원하려면 `f_open` 이 읽기 전용 여부를 돌려줘 C 가 `pOutFlags` 에 `READONLY`
  를 세워야 한다 (ABI 변경) + 읽기 전용 Entry 의 exclusive 락 처리.
- **파일당 I/O 직렬화** (`Entry.io`, seek+read): 위 벤치에서 회귀로 보이지 않음. 읽기 동시성이 큰 파일 DB 에서 한계가 되면 fd 여러 개 줄무늬
  (fd 는 Entry 와 같이 락이 없을 때만 닫음) 가 순수 Java 해법. sync 는 항상 fsync (Linux 에선 fdatasync 보다 비쌀 수 있음).
- `dbUnlockTo` 의 재-SHARED `tryLock` 이 던지는 경우 상태 일부가 남음 / `rel()` 이 열린 채널의 진짜 release 실패를 삼킴: 채널은 인터럽트로 닫히지 않게 됐고
  (위) 닫히는 건 락이 없을 때뿐이라 도달 경로가 없다.
- 사이드카 shared 대기(최대 ~500ms)가 JVM 전역 acquire 락 아래 — 별칭 경합을 닫는 대가. 다른 프로세스의 마지막 shared 삭제 틈에서만 생긴다.

**릴리스 노트 (동작 변경)**: 기본 모드에서 같은 DB 를 다른 프로세스(다른 JVM 의 sqlol)가 이미 열고 있으면 이제 **실제로** 열기가 거부된다
(`IllegalStateException: … 다른 프로세스가 사용 중`). 이전에는 `DbOwnerLock` 버그로 거부가 동작하지 않아 두 프로세스가 같이 열 수 있었다 (그리고 서로의 WAL
락을 못 봐 손상 위험). 여러 프로세스가 함께 써야 하면 모든 프로세스에서 `nativeLocking = true`.

**작은 경로 정리** (동작 무변화, 세 모드 통합은 보류): wasm 모듈과 AOT 머신 팩토리를 한 곳에서 짝으로 선택, `RuntimeHandle.memoryMode` 는
되계산 대신 보관, 열 때 `journal_mode=WAL` 은 한 경로 (검사만 opt-in 조건).

## §33. Windows 에서 파일 DB 가 안 열리던 것 + endive 1.3.1 (2026-12-20, 브랜치 `native-locking`)

증상: Windows 에서 파일 DB 를 쓰는 테스트가 거의 전부 실패 (sqlite 191 중 129). WAL/`-shm` 이전에 **열기 자체**가 안 됐다. 원인 둘이 겹쳐 있었다.

1. **`DbOwnerLock` 사이드카 재검증** — 사이드카 `<db>.jvmlock` 을 `0..MAX` 로 잠근 뒤, fileKey 가 없는 FS(Windows 는 `fileKey()` = null)
   에서는 두 번째 fd 로 0 번 오프셋의 토큰을 읽어 정체성을 확인한다. Windows 바이트 락은 **강제(mandatory) 락**이라 잠긴 구간은
   같은 프로세스의 다른 핸들도 못 읽는다 → 16회 재시도 후 "소유 락 획득 실패". → 락 구간을 `16..MAX` (토큰 뒤)로. POSIX 는 구간끼리
   겹치므로 배제 관계 그대로.
2. **endive 1.1.0 WASI 의 `unix:*` 속성** — `path_filestat_get`/`fd_filestat_get`/`fd_readdir` 가 `Files.readAttributes(p, "unix:*")` 만 써서
   Windows 기본 FS 에선 ENOTSUP(58) → SQLite `unixFullPathname` 의 lstat 실패 → `sqlite3_open` rc=14. endive **1.3.1** 은 `unix` 뷰가
   없으면 `BasicFileAttributes` 로 채운다 (바이트코드 확인) → runtime·wasi·compiler·build-time-compiler 전부 1.3.1, AOT 재생성.
   1.3.1 은 `path_readlink` 도 링크 전체를 돌려준다 (§32 의 우회는 그대로 둠 — 호스트 절대 경로 → guest 경로 변환을 더 한다).

같이 고친 Windows 경로 문제:
- readlink 우회가 `..\a.db` 처럼 호스트 구분자를 돌려줬다 → guest 는 `/` 로만 나눈다.
- `attachDirs` 의 guest 경로 = 호스트 절대 경로 전제가 `C:\…` 에선 성립 안 함 → `SqliteOptions.attachPath(hostFile)`: POSIX 는 그대로,
  Windows 는 `/C:/dir/x.db`. preopen 키도 이 함수로.
- JDBC backup/restore: `Path.of` 가 못 읽는 이름(`(C:\…`)이 `InvalidPathException` 으로 새던 것 → CANTOPEN (`SQLiteException`).
- nativeLocking(§32, Windows 거부) 테스트는 `@DisabledOnOs(WINDOWS)` + Windows 거부 자체를 확인하는 테스트 추가. (→ §34 에서 Windows 지원, 건너뛰기 제거)

검증 (Windows 11, JDK 25): sqlite 192 실패 0 (건너뜀 44 = 벤치 17 + @Disabled 스파이크 4 + Windows 의 nativeLocking 23 — sqlite3 CLI 상호운용 4 포함),
jdbc 473 실패 0. **POSIX 재검증 필요** (endive 1.3.1 로 기본 3모드·opt-in 2모드, 성능 게이트).
### §33 후속 — 정리 + 라이브러리 의존성 줄이기
- `WasiOptions.inheritSystem()` (1.3.1 deprecated) → `inheritSystemStreams()` (같은 동작).
- readlink 보강은 endive 1.3.1 이 못 하는 한 경우만: 링크 대상이 preopen 안의 **호스트 절대 경로**면 guest 절대 경로로. 상대 경로는 endive 그대로.
- **jimfs(+guava ≈ 3.1MB) 를 선택 의존성으로** (`compileOnly`): `TempStore.JVM_HEAP` 에서만 쓴다. 없이 그 옵션을 켜면 열 때
  `IllegalStateException("TempStore.JVM_HEAP 은 선택 의존성 com.google.jimfs:jimfs 가 필요합니다 …")` (클래스를 건드리기 전에 확인).
  런타임 의존성: kotlin-stdlib + endive(runtime·wasm·wasi·log) 만. 라이브러리 + 의존성 약 8MB → 5MB.
  남은 큰 덩어리 = AOT 머신 두 벌 (`JvmVfsModuleMachineFuncGroup_0` / `…St…`, 각 압축 ~0.95MB).
## §34. Windows nativeLocking (§32 를 Windows 에서) (2026-12-20, 브랜치 `native-locking`)

§32 는 Windows 를 거부했다. 바이트 위치는 os_win.c 와 같다 (`WIN_SHM_BASE` = 120, `WIN_SHM_DMS` = 128, DB 의 PENDING/RESERVED/SHARED 범위,
NT 는 SHARED 범위 전체를 `LockFileEx` shared). Java `FileChannel.lock` 이 Windows 에선 `LockFileEx` 라 락 자체는 그대로 맞는다.
다른 건 **강제 락**과 **매핑된 파일**이다. 첫 쓰기(`CREATE TABLE`)가 `IOERR_SHMSIZE`(3850) 로 실패하던 것부터.

1. **빈 `-shm` 늘리기** — O_APPEND 로 0 을 덧붙이면 모든 연결이 shared 로 쥔 DMS(128) 바이트를 **덮어 쓴다** → Windows 거부.
   Java `setLength` 도 그 아래 락 바이트가 있으면 거부된다 (실측; os_win 의 `SetEndOfFile` 과 다름). → 파일이 `SHM_DMS` 이하면
   **마지막 바이트 하나**(`need-1`)만 써서 늘린다. 빈 파일을 늘리는 쪽은 `bExtend` writer 하나라 경합 없음. 그 이상은 기존 O_APPEND.
2. **매핑 해제를 GC 에 맡기던 것** — Windows 는 매핑이 남은 파일을 자를 수 없다 → 닫고 바로 다시 열면 DMS 절단이 실패.
   → `FileChannel.map(…, Arena.ofShared())` 로 쌍마다 arena, 페이지를 되돌린 뒤 `close()` 로 즉시 해제. `asByteBuffer()` 는 일반
   `DirectByteBuffer` 라 §32 의 C2 교훈(한 Page 클래스에 다른 백킹을 섞지 말 것)에 맞다. POSIX 에서도 지운 `-shm`(옛 inode)을 쥐지 않게 됨.
3. **`DbOwnerLock` shared + fileKey 없음** — 재검증을 건너뛰어 exclusive 소유자가 close 에서 지운 옛 파일을 잠그고 소유로 착각할 수 있었다
   → shared 도 토큰 왕복 (shared 끼리 덮어도 불일치 → 재시도라 안전).
- 테스트: 거부 테스트 → "닫고 바로 다시 열기 반복", `HostFilesTest` 빈 `-shm` 첫 확장 + fileKey 없는 FS 정체성 확인, O_APPEND 테스트는 잠긴 바이트를
  건너뛰고 읽는다. `NativeLockingInteropTest` 의 네이티브 CLI 탐색 = `-Dsqlol.sqlite3` → PATH(`sqlite3.exe`) → Unix 위치.
  Windows CLI: `winget install SQLite.SQLite` (3.55.0).
- 전체 (Windows 11, JDK 25): 기본 sqlite 195 / jdbc 473, opt-in SHARED 195 / 473, opt-in PER_CONNECTION 195 / 473 — 실패 0.
  건너뜀: 기본 21 (벤치 17 + spike 4), opt-in 은 거기에 설계상 해당 없음(NO_THREADS 거부·JVM 페이지 캐시 꺼짐) 2~5. **POSIX 재검증 필요**.

## §35. 리서치 — 모드 통합 방향 (스레드 빌드 하나, 커넥션별, 네이티브 호환 shm, 페이지 캐시, 힙 메모리) (2026-12-20)

목표 (사용자): ① 스레드 빌드 하나로 (no-threads 는 인터럽트 방식만 남김) ② 커넥션별이 정말 유의미하면 채택 ③ wal/shm 을 다른 SQLite
바이너리와 호환 ④ 페이지 캐시가 빠지는 경로 수정 ⑤ JVM 안 전용 다중 커넥션 wal/shm 최적화는 옵션으로 ⑥ 메모리는 가능하면 JVM 힙.

**측정** (`MemoryModeBenchTest`, Windows 11 4코어, JDK 25, 힙 2g, 셀 = `-Dsqlol.benchCells`, 실행마다 워밍업 1회 후 1회 — 동시 부하 숫자는
실행 간 ±50% 흔들림, 점 조회·열기는 안정)
| 셀 | 점 조회 | 4w+4r 쓰기 / 읽기 | 1w+8r 쓰기 / 읽기 |
|---|---|---|---|
| SHARED DIRECT, WASI I/O | 269~361µs | 3.4~3.8k / 82~113k | 3.7~4.6k / 79~83k |
| SHARED HEAP, WASI I/O | 268~387µs | 4.1~7.6k / 112~129k | 3.1~4.7k / 86~105k |
| PER_CONNECTION HEAP, WASI I/O | 282~368µs | 1.5~6.7k / 73~93k | 3.7~4.4k / 123~188k |
| PER_CONNECTION_NO_THREADS HEAP, WASI I/O | 275~370µs | 4.3~4.7k / 61~69k | 3.9~6.1k / 128~136k |
| SHARED HEAP, **호스트 I/O** (락은 JVM 안만, 실험 토글) | **16~17µs** | 4.5~8.7k / 36~48k | 4.3~4.4k / 39~43k |
| PER_CONNECTION HEAP, 호스트 I/O | **17~19µs** | 4.1~4.6k / 31~40k | 3.6k / 34~45k |
| SHARED DIRECT, nativeLocking | 22~23µs | 3.9~8.9k / 34~38k | 3.5~5.2k / 30~32k |
| SHARED HEAP, nativeLocking | 25~26µs | 4.3~5.7k / 39~45k | 5.3k / 30~35k |
| PER_CONNECTION HEAP, nativeLocking | 44~46µs | 6.5k / 43~55k | 6.1~6.5k / 41~42k |

**발견**
1. **Windows 의 WASI 파일 경로가 점 조회를 16배 느리게 한다** (270µs vs 17µs). §27 의 POSIX 측정(17µs)과 호스트 I/O 숫자가 같다 →
   endive WASI 의 Windows 경로(속성 대체 `BasicFileAttributes` 등) 비용으로 추정, 프로파일 미확인. os_jvm.c 의 호스트 I/O(`gNative`)는 이미
   있고 **락과 독립**(`jvm_set_native_locking` 은 메인 DB/WAL 의 I/O 경로만 바꾼다) → C 재빌드 없이 모든 모드에서 켤 수 있다.
2. **호스트 I/O 경로엔 JVM 페이지 캐시가 없다** (`jRead` 의 `HF(f)` 가 `pc_*` 앞에서 리턴) + 파일당 I/O 직렬화(`Entry.io`) → 동시 읽기
   2.5~5배 낮다 (WASI+캐시 80~190k vs 30~55k q/s). = "페이지 캐시 깨진 경로". 캐시를 Kotlin `f_read` 에 두면 C 변경 없음.
   다른 프로세스와의 일관성은 wal-index 로 판정 가능: 메인 DB 는 체크포인트(백필)로만 바뀌고, 백필은 모든 reader 의 read mark 이하 프레임만
   쓴다 → 그 reader 들은 그 페이지를 WAL 에서 읽는다. 그래서 read 슬롯을 잡을 때 매핑된 헤더의 (salt1, salt2, nBackfill) 가 마지막 본 값과
   다르면 DB 캐시 세대 증가(전체 무효화), salt 가 바뀌면 WAL 캐시도. WAL 프레임은 salt 가 같은 동안 커밋된 오프셋이 다시 쓰이지 않는다.
3. **NO_THREADS 전문화의 이득이 없다** (이 기계에서 잡음 안). AOT 머신 한 벌(압축 ~0.95MB)·wasm 2MB 를 지울 수 있다. 남길 것 = main 인스턴스에서
   직접 실행 + 인터럽트 플래그 직접 쓰기 (child 인스턴스 생략 → 커넥션별 열기 비용·메모리 감소). 스레드 빌드에서 뮤텍스 비용이 문제면
   커넥션별 런타임에 `SQLITE_CONFIG_MULTITHREAD`(코어 뮤텍스 유지, 커넥션 뮤텍스 끔 — 보조 정렬 스레드 안전) 후보. → §61 에서 열기 플래그(NOMUTEX)로 채택.
4. **SHARED + HEAP 이 더는 무너지지 않는다**: §26 의 8r 붕괴(24k → 0.85k)는 줄무늬 락 HeapMemory 시절. §31 이후 HEAP = `SegmentPage`(힙
   `long[]`, VarHandle 원자 연산 락 없음) → SHARED 에서도 DIRECT 와 같거나 낫다. **모든 모드 기본을 HEAP 으로** 해도 된다. 힙 밖에 남는 건
   nativeLocking 의 `-shm` 매핑(≤ 8MiB) 뿐 — 다른 프로세스와 공유하려면 피할 수 없다.
5. **커넥션별의 이득은 이 기계에선 아직 판정 불가**: 쓰기는 잡음 범위, 1w+8r 읽기만 커넥션별이 높다(WASI+캐시 123~188k vs 86~105k).
   nativeLocking 에선 커넥션별 점 조회가 2배 느리다(45 vs 25µs, 호스트 I/O 만 켜면 17µs 로 같음 → 커넥션별 + 매핑/프로세스 락 쪽 비용, 미조사).
   비용: 열기 ~2배(4~6ms), 커넥션당 힙 ~4.7MiB(닫으면 0). 장점: 닫으면 메모리 회수, 확장·오염 격리. → 아래 ③ 뒤 3~5회 중앙값으로 재판정.

**제안 구조** (통합 순서)
① 스레드 빌드 하나 — `JvmVfsModuleSt`·`sqlite3-jvm-st.wasm`·`PER_CONNECTION_NO_THREADS` 제거(옛 이름은 PER_CONNECTION 별칭으로 남길지 결정).
   커넥션별 런타임은 main 직접 실행 + 플래그 인터럽트.
② 메인 DB/WAL I/O 는 항상 호스트 I/O (WASI 는 임시·ATTACH 밖 파일만) + JVM 페이지 캐시를 `f_read`/`f_write` 로 옮기고 wal-index 세대 판정,
   `Entry.io` 직렬화 → 읽기 fd 줄무늬.
③ wal-index 백엔드 하나 = "region 쌍 → `Page` 를 각 런타임 `PagedMemory` 에 `replacePage`": 페이지 출처만 다르다 —
   JVM 전용(옵션, 기본) = 파일별 공유 **힙 `SegmentPage`** (같은 Page 객체를 모든 런타임에 꽂음 → 복사·병합 없음, `ShmArena`·`ShmReplica`/`ShmHub`·
   `shm_barrier`·`jvm_set_shm_sync` 제거), 네이티브 호환 = `-shm` 매핑 페이지(지금 `MappedShm`). 락은 `JvmVfsLocks` + (네이티브면) `ProcessLocks`.
   C2 주의(§32): HEAP 메모리에 힙 SegmentPage 를 꽂는 건 같은 백킹이라 프로필이 갈라지지 않는다.
④ 옵션 축 정리: `memoryMode = SHARED | PER_CONNECTION`, `locking = JVM | NATIVE` (지금 `nativeLocking`), `linearMemory` 기본 HEAP.
⑤ 3~5회 중앙값 + POSIX 에서 재측정 → 커넥션별 기본 채택 여부 판정.

## §36. 통합 ① — 스레드 빌드 하나 (2026-12-20)

§35 ①. 스레드 없는 전문화 모듈(`sqlite3-jvm-st.wasm`, AOT `JvmVfsModuleSt`, build.sh ④)을 지웠다. 이득이 잡음 안이었다 (§35).
- `PER_CONNECTION` 런타임은 커넥션 하나 → 커넥션을 child 없이 **main 인스턴스에서 직접** 실행 (`JvmVfsRuntime.directMain`,
  `SqliteWorker.direct`, 워커 락 = `mainLock`). 실행 중 취소는 export 대신 `u1.isInterrupted` 플래그 직접 쓰기 + full fence (§27 방식 그대로).
  SQLite 보조 스레드(정렬)는 그대로 child 로 뜬다 (스레드 빌드라 가능 — 전문화 모듈에선 못 했다). 런타임 로드 확장(§28)도 main 에 붙는다.
- `MemoryMode.PER_CONNECTION_NO_THREADS` = `@Deprecated`, `PER_CONNECTION` 과 같다 (시스템 속성·코드 값 호환). nativeLocking 과의 거부도 없앰.
- `generateWasmAot` 가 출력 폴더를 비우고 생성한다 — 지운 모듈의 클래스가 남아 jar 에 실려 있었다.
- 라이브러리 jar **2.9MB → 1.65MB**. 테스트 (Windows): SHARED/PER_CONNECTION × JVM/nativeLocking 네 조합 모두 sqlite 193 / jdbc 473, 실패 0.

## §37. 통합 ② — 메인 DB/WAL 은 항상 호스트 I/O + 페이지 캐시를 그 위에 (nativeLocking 포함) (2026-12-20)

§35 ②. C 변경 없음 (`jvm_set_native_locking(1)` 은 I/O 경로만 바꾼다 — 이제 모든 모드에서 부른다, 락은 Kotlin 쪽 `outer` 로 따로).
- **페이지 캐시를 Kotlin `f_open/f_read/f_write/f_truncate` 로**: 키 = guest 경로 (C `jDelete` 의 `pc_drop` 과 같음). 읽기는 캐시 먼저, 미스는
  읽은 새 배열을 복사 없이 보관 (`fillOwned`), 쓰기·절단 **후** 겹치는 구간 무효화(실패해도).
- **읽기 fd 줄무늬** (`HostFiles.Entry.readers`, 코어 수 2~8): `raf` 하나의 seek+read 직렬화 제거. 쓰기는 그대로 `raf`. 읽기 fd 도
  락이 없을 때만 닫는다 (POSIX close 함정).
- **nativeLocking 에서도 캐시 켬 — wal-index 로 다른 프로세스의 쓰기 판정** (`JvmPageCache.observeWalIndex`, read 슬롯 shared 를 잡은 직후
  매핑된 헤더 두 벌이 같을 때의 salt·mxFrame·szPage + `nBackfill`):
  - 메인 DB 는 백필로만 바뀌고, 백필은 모든 reader 의 read mark 이하 프레임만 쓴다 → 그 페이지들은 reader 가 WAL 에서 읽는다.
    (salt, nBackfill) 이 바뀌면 DB 캐시 전부 무효화.
  - WAL 은 salt 가 같은 동안 커밋된(≤ mxFrame) 프레임이 다시 쓰이지 않는다. 그 위(롤백된 꼬리 — 넘친 캐시로 쓰였다가 롤백, 우리 writer 가
    다시 읽어 캐시에 넣었을 수 있음)는 나중에 덮일 수 있다 → mxFrame 이 바뀌면 마지막으로 본 mxFrame 뒤를 무효화. salt 가 바뀌면 WAL 전부.
  - 처음 보는 DB / 헤더가 찢어져 읽기 실패 / 여러 슬롯 exclusive(= `walIndexRecover`) → 둘 다 비움. 비교·무효화·갱신은 DB 별 모니터 하나 아래
    (먼저 관찰한 쪽이 비우기를 끝내기 전에 다른 쪽이 읽기를 시작하지 않게).
  - 검증: `NativeLockingInteropTest` "JVM 페이지 캐시 - sqlite3 의 쓰기·체크포인트·롤백된 꼬리 뒤에도 최신을 읽는다" (9회전: sqlite3 의
    UPDATE+TRUNCATE / 넘친 롤백+UPDATE / UPDATE+PASSIVE, 우리 쪽 넘친 롤백 뒤 sqlite3 UPDATE, 매번 sqlite3 와 같은 결과 + integrity ok + 적중>0).
    **두 규칙 각각을 끄면 이 테스트가 실패함을 확인** (헤더 관찰 전체 끔 / mxFrame 꼬리 무효화만 끔).
- 측정 (`MemoryModeBenchTest`, HEAP, 2회):
  | | 점 조회 | 4w+4r 쓰기 / 읽기 | 1w+8r 쓰기 / 읽기 |
  |---|---|---|---|
  | SHARED, JVM 락 | **13µs** (§35: 270~390) | 4.6~5.4k / 76~124k | 2.6~6.1k / 84~114k |
  | PER_CONNECTION, JVM 락 | **13µs** | 6.0~6.2k / 100~124k | 3.9~5.4k / 184~204k |
  | SHARED, native | **17~19µs** (§35: 22~26) | 2.4~3.9k / 62~93k | 3.9~4.1k / 63~66k |
  | PER_CONNECTION, native | **18µs** (§35: 44~46) | 5.8~8.1k / 101~104k | 5.4~5.7k / 123k |
  - 커넥션별의 nativeLocking 점 조회 2배 느림(§35 발견 5)은 캐시가 꺼져 있던 탓이었다 → 사라짐.
  - 커넥션별이 읽기에서 꾸준히 높다 (1w+8r 1.5~2.4배). 쓰기는 여전히 잡음 범위.
- 테스트 (Windows): 네 조합 모두 sqlite 194 / jdbc 473, 실패 0.

## §38. ScopedValue 제거 — spawn 단계는 start_args 표식으로 (2026-12-20)

워커 spawn(§22)의 thread-spawn 디스패처는 "지금이 route A / 진입 / 종료 / 진짜 spawn 중 무엇인가" 를 ScopedValue 로 받았다 (JDK 25 정식 API —
JDK 21 지원의 걸림돌, 암묵 컨텍스트). 필요한 정보가 이미 wasm 메모리에 있다:
- route A = `start_args` 의 `fn@8 == 0 && arg@12 == ARG_SENTINEL` (정상 guest 는 null 함수로 스레드를 못 만든다). 결과(child·tid·args)는 디스패처
  필드 `routeA` 로 (mainLock 아래 pthread_create 호출 안에서만 채워짐 — 한 번에 하나).
- route B 진입/종료 = `wasi_thread_start` 가 `start_args.arg` 를 slot 0 디스패처의 첫 인자로 넘기므로, 부르기 직전 그 칸에 홀수 표식
  `ARG_START`/`ARG_EXIT` 을 쓴다 (정렬된 start_args 포인터와 겹치지 않음).
- 나머지 = guest 발 진짜 spawn (fn ≠ 0). 코드에서 ThreadLocal·ScopedValue·전역 컨텍스트가 모두 사라졌다.

## §39. 최저 Java 21 — Multi-Release JAR + 패키지 봉인 (2026-12-20)

**결정**: 바이트코드·API 를 21 로 낮추고 (Kotlin `jvmTarget 21` + `-Xjdk-release=21`, Java `release 21`), 22+ 전용(FFM)은 jar 의
`META-INF/versions/22` 에만 둔다. 실행 중 버전 검사·리플렉션 분기 없이 **같은 이름 클래스 두 벌**을 JVM 이 고른다.

| 클래스 | Java 21 (기본본, `src/main/java`) | Java 22+ (`src/java22/java`) |
|---|---|---|
| `HeapPages.heap()` (LinearMemory.HEAP) | `ArrayPage` — `byte[]` 뷰 VarHandle 원자 연산이 21 까진 된다 | `SegmentPage` — 힙 `long[]` 세그먼트 |
| `ShmMapping` (`-shm` 쌍 매핑) | `MappedByteBuffer` + `sun.misc.Unsafe.invokeCleaner` 로 즉시 해제 (21 엔 폐기 예정 표시 없음) | `Arena.ofShared()` → `close()` |

- `invokeCleaner` 는 리플렉션으로 찾는다. 없으면 (jlink 런타임 등 `jdk.unsupported` 없음) GC 해제로 물러나고, DMS 초기화의
  절단이 실패하면 (Windows: 매핑이 남은 파일은 못 자름) **내용을 0 으로 덮는다** (`HostFiles.resetShm`) — 헤더가 0 이면 SQLite 는
  초기화 안 됨으로 보고 WAL 에서 복구, 해시 블록도 쓰기 전에 0 으로 채우므로 결과가 같다. 22+ 는 Unsafe 를 부르지 않는다 (26 에서 forRemoval).
- `SegmentPage` 의 정렬 검사는 23 의 `maxByteAlignment()` 대신 22 에서 되는 판정 (힙 = `long[]`/`double[]` 바탕 + 주소 % 8).
- **봉인**: manifest `Sealed: true` — 다른 jar 가 `org.example.sqlite.core` 에 클래스를 끼워 넣지 못한다 (internal 보호).
  JPMS `module-info` 는 보류 (의존성의 자동 모듈 이름에 따라 사용자 빌드가 깨질 수 있음).
- **검증**: `test21` 태스크 = corretto 21 런타임 + **jar** 를 클래스패스에 (MR 선택은 jar 에서만). 테스트 클래스가 같은 패키지라
  봉인 jar 로는 로드가 거부되므로 (봉인이 동작한다는 증거) 봉인만 뺀 사본을 쓴다. 0 채우기 경로는 `HostFiles.forceZeroFillForTest` 로
  25 에서도 밟는다.
- 결과 (Windows 11): JDK 25 sqlite 196 / JDK 21 sqlite 196 (SegmentPage 직접 테스트 2 건만 건너뜀) / jdbc 473, 실패 0.
- 덤: Windows 는 죽은 프로세스의 파일 락을 비동기로 푼다 — kill-9 재오픈 테스트가 잠깐 재시도한다 (간헐 실패였음).

## §40. jimfs(+guava ~3 MB) 대체 — 내장 HeapFileSystem (2026-12-20)

`TempStore.JVM_HEAP` 의 WASI "/tmp" 는 jimfs(선택 의존성, guava 동반)였다. endive WASI(WasiPreview1)의 바이트코드에서 실제로 부르는
NIO 호출·잡는 예외를 뽑아 **그 범위만** `HeapFs.kt` (~450줄, 의존성 없음) 로 구현했다.
- 파일 = 64 KiB `byte[]` 블록 배열 (구멍 = null → 0 으로 읽힘, 절단 시 남는 블록 꼬리 0). 접근은 벌크 복사뿐이라 정렬·원자성 무관
  (22+ 의 byte[] 원자 연산 제약과 무관). 동시성: 파일마다 모니터(가시성), 디렉터리 트리는 FS 모니터.
- 속성 뷰는 `basic` 만 알린다 → endive 가 `unix:*` 대신 basic + `fileKey()`(inode Long) 경로를 탄다 — jimfs 때 `unix` 뷰를 켜야 했던
  NPE(→ wasm 관통 → 뮤텍스 고아) 문제가 구조적으로 없다.
- 오류는 endive 가 잡는 표준 예외만 (NoSuchFile·FileAlreadyExists·DirectoryNotEmpty·NotDirectory·NonReadable/NonWritable·UOE).
  링크(심볼릭·하드)는 지원 안 함 — SQLite 임시 파일은 쓰지 않는다.
- 사용자 영향: `TempStore.JVM_HEAP` 에 추가 의존성 불필요 (`requireJimfs` 오류 제거).
- 검증: `HeapFsTest` 9 (블록 경계 무작위 대조, 구멍, 절단 후 확장, 열기 옵션, 지운 파일·DELETE_ON_CLOSE, 디렉터리, 속성, 경로),
  E2E: `PRAGMA threads=4` 정렬 스필·임시 테이블·인덱스 빌드·VACUUM × SHARED/PER_CONNECTION. JDK 25/21 sqlite 208, jdbc 473, 실패 0.

## §41. 통합 ③ — wal-index 단일 백엔드 (공유 페이지) (2026-12-20)

wal-index 백엔드가 셋이었다: `ShmArena` (공유 모드, 런타임 malloc 8MiB 를 region 으로 분배), `ShmReplica`/`ShmHub` (커넥션별 모드,
사본 ↔ 원본 3-way merge 를 락·barrier 마다), `MappedShm` (네이티브 락, `-shm` 매핑 페이지 교체). 셋째 방식을 일반화해 하나로:
- `WalIndexShm`: region 쌍마다 guest 주소 공간의 64KiB 슬롯(지연 malloc)을 잡고, 그 슬롯을 `Source` 가 주는 **공유 Page** 로
  `replacePage` — guest 에게 주소를 주기 전. 이후 복사·동기화 없음.
  - JVM 락 = `HeapShmPages`: 파일·쌍마다 힙 Page 하나 (`SharedVfs` 묶음 공용, 공유 모드면 런타임 것). 커넥션별 메모리들이 **같은 Page
    객체**를 꽂는다 → 원자 연산도 같은 배열의 VarHandle. 메모리와 같은 종류의 페이지라 C2 프로필이 갈라지지 않는다 (§32 교훈).
    수명: wal.c 가 deleteFlag 를 줄 때(전체 마지막 연결이 WAL 정리) 잊는다 — 그 전엔 런타임이 모두 놓아도 남아 복구 없이 이어 쓴다.
  - 네이티브 락 = `FileShmSource`: 종전 MappedShm 의 DMS·확장·매핑 그대로.
- 제거: `ShmArena`(spike 테스트용으로 test 로 이동), `ShmReplica`/`ShmHub`, `jvm_set_shm_sync` 호출. `shm_barrier` import 는 no-op 으로 남김
  (C 는 sync 플래그가 꺼져 있으면 부르지 않는다 — wasm 재빌드 불필요). 공유 모드의 8MiB 선할당도 사라졌다 (쌍마다 지연).
- 검증 (Windows 11, JDK 25): SHARED/PER_CONNECTION × JVM/네이티브 4조합 sqlite 208 / jdbc 473 실패 0, JDK 21 sqlite 208.
  `WalIndexShmTest`: 런타임들의 슬롯이 같은 Page 객체 (identity), deleteFlag 후 레지스트리 비움·재오픈.

## §42. JDBC 경계 — opt-in SPI 제거, 공개 `lowlevel` API (2026-12-20)

JDBC 는 core 의 `internal` 을 못 본다 (Kotlin internal = 모듈 단위). 그래서 public sealed `IRuntimeHandle` + `@RequiresOptIn`
`openRuntime`/`openMemoryRuntime` 로 우회했었다 — 바이트코드는 public 이라 Java 에선 opt-in 없이 보였다.
- JDBC 가 실제로 하는 일 = 파일별 런타임 refcount 공유 + 포트 열기. 앞의 것은 이미 `SqliteDataSource` 가 하는 일이라 그걸 그대로 공유한다.
  core 공개 API 추가: `SqliteDataSource.openPort(readOnly, onClose)` (저수준 커넥션), `SqliteDataSource.inMemory(options)` (포트·커넥션마다
  사유 `:memory:`). 제거: `IRuntimeHandle`, `openRuntime`, `openMemoryRuntime`, `InternalRuntimeApi`.
- 저수준(C API 수준, stmt 핸들 Int) 타입은 `org.example.sqlite.lowlevel` 로: `WorkerDbPort`, `JvmCallbacks`, `CallbackEnv`.
  잘못 써도 wasm 샌드박스 안의 SQLite 오류·trap 이라 숨길 만큼 위험하지 않다. 0.x 동안 바뀔 수 있다.
- 우연히 public 이던 `JvmVfsRuntime`·`SpawnWorkerHandle` → internal.
- 검토 후 버린 대안: (1) 봉인 해제 + Java package-private 다리 — split package 라 JPMS 해석 실패, 클래스로더가 다르면
  (Tomcat 공용 lib) `IllegalAccessError`, 누구나 패키지에 끼어들 수 있어 보호도 약함. (2) 두 모듈 합치기 + internal — JDBC 드라이버
  (`jdbc:sqlite:`, xerial 과 같은 접두사)가 core 만 쓰는 사용자에게도 자동 등록되어 xerial 과 충돌, jar +394KB.
  (3) Kotlin `-Xfriend-paths` — 비공식, 바이트코드는 여전히 public.
- 검증: sqlite 210 (JDK 25·21) + `OpenPortTest` 2, jdbc 473, 실패 0.

## §43. 통합 ④ — 옵션 축 정리: `memoryMode` × `locking` (2026-12-20)

- `nativeLocking: Boolean` → `locking: Locking` (`JVM` | `NATIVE`), 시스템 속성 `sqlol.nativeLocking=true` → `sqlol.locking=NATIVE`.
  두 축이 독립 enum 이 되어 조합이 문서·코드에서 같은 모양: `SqliteOptions(memoryMode = PER_CONNECTION, locking = NATIVE)`.
  미배포(0.0.1-SNAPSHOT)라 옛 이름 별칭은 두지 않았다. 내부(런타임·락) 배선은 Boolean 그대로.
- `MemoryMode.PER_CONNECTION_NO_THREADS`(§36 이후 폐기 표시) 제거.
- 기본값(memoryMode, linear memory)은 §44 벤치로 정한다.
- 검증: 기본 sqlite 212, `-Dsqlol.locking=NATIVE` sqlite 212 / jdbc 473, 실패 0.

## §44. 기본값 — PER_CONNECTION + HEAP (2026-12-20)

통합 ⑤. `MemoryModeBenchTest` 3회 중앙값 (Windows 11, 4코어, `-Dsqlol.bench=true`):

| JDK 25, JVM 락 | 열기 / 커넥션 20개 힙 | 점 조회 | 정렬 20만 | 4w+4r tx/s / q/s | 1w+8r tx/s / q/s |
|---|---|---|---|---|---|
| SHARED + DIRECT_BUFFER (옛 기본) | 2.3ms / +5MiB | 12.3µs | 1311ms | 5,202 / 142k | 7,255 / 122k |
| SHARED + HEAP | 2.0ms / +5MiB | 13.8µs | 1417ms | 6,631 / 118k | 7,604 / 92k |
| PER_CONNECTION + HEAP | 3.8ms / +87MiB | 14.3µs | 1490ms | 14,625 / 205k | 17,954 / 212k |

JDK 21 (HEAP = `byte[]` ArrayPage) 도 같은 순서: PER_CONNECTION 4w+4r 9,824 / 159k, SHARED+DIRECT 5,608 / 90k, SHARED+HEAP 7,977 / 116k.
NATIVE 락은 세 셀 모두 쓰기 4.3~5.9k tx/s·읽기 76~108k q/s — 프로세스 간 락이 병목이라 모드 차이가 사라진다. 회차 편차 ±30%.

- 기본 `MemoryMode` = **PER_CONNECTION** (동시 쓰기 2.5~2.8배·읽기 1.4~1.7배). 대가 = 열린 커넥션당 힙 ~4.4MiB (닫으면 회수), 열기 +1.5ms.
  커넥션을 수십 개 이상 열어 두면 SHARED.
- 기본 `LinearMemory` = 모든 모드 **HEAP** (메모리가 힙 한도·GC 에 보인다). JDK 22+ SHARED 는 DIRECT_BUFFER 가 읽기 최대 ~20% 빠르므로 선택지로 남김.
- SHARED 의 경합은 메모리 배치가 아니라 한 SQLite 인스턴스의 전역 상태(malloc·pcache1·정적 뮤텍스) — multi-memory 로 풀리지 않는다.
  게다가 clang 의 `__attribute__((address_space(N)))` 는 LLVM 22 wasm 백엔드에서 **조용히 memory 0 으로** 낮춰진다 (memarg 에 메모리 번호 없음, 확인함).
  공유가 필요한 wal-index 는 §41 의 페이지 교체가 C 수정 없이 같은 효과를 낸다.
- SHARED 전용 메모리 성장 테스트 3개(FixedHeap·HeapTempStore·JvmPageCache)는 기본값에 기대지 않고 SHARED 를 명시.
- 검증: 기본 sqlite 199 / JDK 21 199 / jdbc 473, `-Dsqlol.memoryMode=SHARED` sqlite 199 / jdbc 473.

## §45. 실행기 옵션 — 정렬 보조 스레드 + `-shm` 매핑 (2026-12-20)

`-shm` 매핑을 숨은 스레드(처음엔 상주 단일 스레드 executor, 잠깐 호출마다 가상 스레드)에서 하던 것을 **드러난 옵션**으로.

- `SqliteOptions.guestThreads: Executor?` → **`executor: ExecutorService?`**. 쓰임 둘: ① `PRAGMA threads` 정렬 보조 스레드 (guest
  `pthread_create`, §22) ② `Locking.NATIVE` 의 wal-index 영역 매핑. null = 런타임마다 가상 스레드 실행기(`sqlite-guest-N`)를 만들고
  close 에서 닫는다 (실행기 소유를 `SpawnWorkerHandle` 에서 `JvmVfsRuntime` 으로 옮김). 넘긴 실행기는 닫지 않는다.
- 왜 호출 스레드에서 매핑하지 않나: `FileChannel.map` 은 인터럽트되면 채널을 닫는다. 그 채널은 프로세스가 같이 쓰는 `-shm` 엔트리라
  다른 커넥션이 깨지고, POSIX 는 fd 하나만 닫혀도 그 파일의 fcntl 락이 **전부** 풀린다. 같은 스레드에서 막는 공개 API 는 없고
  (`FileChannelImpl.setUninterruptible` 은 내부), 매핑 채널을 따로 두는 것도 POSIX 에선 같은 함정 (Windows 만 핸들 단위 락이라 안전).
  락 획득은 `tryLock` 만 써서 (begin/end 구간 없음) 인터럽트와 무관하다.
- 호출자 계약: 매핑을 맡기고 인터럽트를 받지 않고 끝까지 기다린 뒤 인터럽트 상태를 되살린다. 그 뒤 endive 가 wasm 실행 지점에서
  `WasmInterruptedException` 으로 드러낸다 (이미 인터럽트된 스레드로 들어오면 매핑 전에 바로 던진다 — 확인함).
- 실행기 계약 (KDoc): 작업이 동시에 끝까지 돌 수 있을 것 (caller-runs·꽉 찬 고정 풀 = 정렬 교착, 작은 고정 풀 = 매핑이 정렬 뒤에
  줄 섬), 쓰는 동안 그 스레드를 인터럽트하지 말 것 (`shutdownNow()` 금지), 거절 시 정렬은 보조 스레드 없이·매핑은 SQLITE_IOERR_SHMMAP.
- 테스트 `GuestThreadsTest`: NATIVE 매핑이 넘긴 실행기로 가고, 매핑 도중 호출 스레드를 인터럽트해도 먼저 열린 커넥션이 같은
  `-shm` 으로 계속 쓴다 (공유 채널 생존), 인터럽트는 플래그 또는 WasmInterruptedException 으로 보인다.

## §46. jdbc 도 Java 21 + 저장소 정리 (2026-12-20)

- `:modules:sqlite-jdbc` 가 툴체인 25 의 기본(바이트코드 69)으로 빌드돼, 코어는 21 에서 도는데 드라이버는 21 에서 로드조차 안 됐다.
  코어와 같이 `jvmTarget 21` + `-Xjdk-release=21`(API 도 21 로 제한), Java `release 21`, 테스트 바이트코드 21.
  `test21` 태스크 추가 — 코어는 jar 로 들어와 Multi-Release 기본본(21)이 선택된다 (jdbc 는 봉인 대상 아님).
- 루트 Spring 앱: Loom/IOCP/CFRunLoop 실험 코드(약 2,000줄)와 rsocket·native-access 설정 제거 → sqlol JDBC 위 WebFlux+JPA 예제만 남김.
- 원격 브랜치: HEAD 에 포함된 `jvm-virtual-tables`·`nullability-annotations`·`per-conn-memory` 삭제.
  HEAD 에 없는 커밋이 있던 `wasmgc-bridge`(정적 링크 확장 `bcba2d7`, 리뷰 수정 `6a201bc`)·`dummy_wip`(§14 대안선 33커밋)는
  `archive/wasmgc-bridge`·`archive/dummy_wip` 태그로 보관 후 삭제.
- 검증 (Windows 11): sqlite 201 (JDK 25·21) / jdbc 473 (JDK 25·21) / Spring 3, `-Dsqlol.locking=NATIVE` sqlite 201 / jdbc 473.

## §47. Linux 검증 + wasm 재빌드: SQLite 3.55.0 · wasi-sdk 35 · 정적 확장 · gc_collect 중첩 (2026-12-20, Duet `duet/linux-verify`)

결과 요약은 `docs/handoff/duet-linux-results.md`. 여기는 코드·빌드에 남는 결정만.

**Linux 에서 찾은 것 (A)**
- `GuestThreadsTest` "NATIVE 락 - -shm 매핑은 넘긴 실행기에서…" 가 `-Dsqlol.memoryMode=SHARED` 전체 실행에서 실패 ("새 커넥션이 매핑했어야 함").
  POSIX 고유 문제가 아니라 테스트 전제: wal-index 매핑([WalIndexShm]) 은 런타임마다 하나라 SHARED 에선 두 번째 커넥션이 첫 커넥션의 매핑을
  그대로 쓴다. 이 테스트는 "열린 커넥션이 채널을 쥔 채 새 커넥션이 매핑" 을 재현해야 하므로 `memoryMode = PER_CONNECTION` 으로 고정
  (§44 의 SHARED 전용 테스트를 SHARED 로 고정한 것과 같은 방식). Windows 도 SHARED 로 돌리면 같은 결과일 것 (확인은 못 함).
- `ConnectionTest.failsOpenDatabaseNoCreateUnavailablePath` 는 root 로 돌리면 `/NON-EXISTENT9123` 을 만들 수 있어 실패 — 환경 문제 (컨테이너가 root).
- 나머지 POSIX 경로 (fcntl `HostFiles`·`NativeLocking*`·`DbOwnerLock` fileKey 재검증·`CrashRecoveryTest`·JDK 21 `invokeCleaner` 해제·
  `GuestThreadsTest` NATIVE) 는 기본·NATIVE·SHARED·JDK 21 모두 통과. 건너뜀 1개 차이(sqlite 18 vs Windows 17)는 `HostFilesTest` 의
  "fileKey 없는 FS" — Windows 전용 경로라 POSIX 에서 건너뛴다.

**툴체인·아말감 갱신**
- SQLite **3.53.1 → 3.55.0** (2026-12-07, `c63252be…`). sqlite.org 는 이 환경에서 막혀 있어 공식 GitHub 미러 `sqlite/sqlite` 의 태그
  `version-3.55.0` 에서 `configure && make sqlite3.c shell.c` 로 아말감을 만들었다 (`manifest.uuid` 가 있어 `SQLITE_SOURCE_ID` 는 공식 배포본과 같다).
  `SqliteBuildFeaturesTest` 의 버전 기대값 갱신. jdbc 의 `WorkerDB.version()` 은 아직 `"3.53.0"` (jdbc 쪽 작업과 겹치지 않게 손대지 않음).
- wasi-sdk **34 → 35** (clang 23.1.6), binaryen 134 (`version_134.a` 릴리스 자산), wasm-tools 1.264. build.sh 기본 경로·주석만 바뀜.
- 재현성: 같은 소스(3.53.1)를 wasi-sdk 34 로 다시 빌드하면 코드 섹션은 커밋본과 같고, wasi-libc 의 `.debug_*` 섹션만
  빌드 경로 문자열 차이로 다르다 (2,037,279 → 2,036,831 B). AOT 는 디버그 섹션을 쓰지 않는다.

**정적 링크 확장 (archive `bcba2d7` 의 의도 이식)**
- `wasm-lib/ext/`: `gen_ext_misc.sh` (shell.c 의 ext/misc — regexp·decimal·ieee754·sha3·sha1·uint·base64·base85·series — 를 표식으로 잘라
  uuid.c·csv.c 와 한 번역 단위로), `jvm_ext.c` (`jvm_register_extensions(db, mask)`), uuid.c·csv.c 는 3.55.0 소스의 `ext/misc` 사본.
- `SqliteExtension` (비트는 `jvm_ext.c` 와 짝) + `SqliteOptions.extensions` (기본 `DEFAULT` = CSV 를 뺀 전부, `NONE` = 순정).
  `JvmVfsRuntime.extensions` (비트 마스크) → `SqliteWorker.openSession` 에서 `installExtensions` — SHARED 의 child 워커와
  PER_CONNECTION 의 main 직접 경로가 같은 곳을 지난다. `:memory:`·`IsolatedWalGroup`·`SqliteWal` 은 `DEFAULT`.
  JDBC 는 코어 기본값을 그대로 받는다 (URL/Properties 로 고르는 건 jdbc 쪽 작업 몫).
- 옛 브랜치와 다른 점: 전문화 모듈(§36 에서 제거)에 링크하던 부분은 없음. `StaticExtensionsTest` 4개 (기본 전부·CSV·NONE·일부).

**gc_collect 중첩 (archive `6a201bc` 의 브리지 부분)**
- Windows 쪽이 jdbc 로 옮긴 "중첩 queryGc" 테스트가 wasm 재빌드가 필요했던 이유: 브리지의 `gc_collect` 누적기가 인스턴스 전역 하나라,
  UDF 안에서 같은 커넥션으로 `queryGc` 하면 바깥 누적기를 덮어써 trap. WAT 에 누적기 스택(`$saved`) + 결과 칸(`$out`) + `gc_abort`
  (예외로 빠질 때 한 단계 되돌림), `GcBridge.collect` 가 예외 시 `gcAbort()`. `GcCollectReentryTest` (코어, 2단계 중첩) 통과.

**sqlite-vec — 넣었다가 뺌**
- §28 에서 런타임 로드는 비-PIC `libc.a` 때문에 막혔지만, 정적 링크는 그 문제가 없다는 것은 확인했다: asg017/sqlite-vec v0.1.9 의 `sqlite-vec.c` 를
  별도 번역 단위로 (`-DSQLITE_CORE -DSQLITE_VEC_STATIC -DNDEBUG`) 링크하면 `vec0` KNN·거리 함수가 동작했다 (opt-in `SqliteExtension.VEC` 시제품).
- 사용자 결정으로 빼서 커밋하지 않았다 (wasm −115 KB). 다시 넣는다면 같은 방식으로 정적 링크하고, 1.0 전 판이며 `vec_npy_file()` 이
  WASI 로 파일을 열 수 있으므로 CSV 처럼 기본은 끈다.

**Wasm SIMD (v128) 검토** — 켜지 않음
- endive 1.3.1 은 SIMD 명령을 지원하지만 구현은 `V128Words` — v128 을 `long` 두 개로 들고 레인 연산을 SWAR/스칼라로 푼다.
  `jdk.incubator.vector` 를 쓰지 않는다 (runtime·compiler jar 확인). AOT(`V128Emitter`) 도 이 정적 메서드를 부르는 코드를 낸다.
- `-msimd128` 로 빌드하면 clang 이 구조체 0 채우기·복사를 `v128.store`/`v128.const` 로 바꾸는 게 대부분 (v128.store 1,423 · shuffle 251 · lane 수백).
  AOT 는 SIMD 모듈도 인터프리터 폴백 없이 생성된다. `MemoryModeBenchTest` (JVM 락, 3회씩 번갈아) 에서 이득은 없고 PER_CONNECTION 점 조회
  중앙값이 13.9 → 17.4µs, 4w+4r 쓰기 7,962 → 6,636 tx/s 로 오히려 느린 쪽 (회차 편차 안쪽이지만 방향은 일관). wasm 은 +23KB.
  Vector API 가 정식이 되고 endive 가 그걸로 v128 을 내리기 전까지는 켜지 않는다 (그때 다시 잴 것: 정렬 비교·memcpy).
- 남은 건너뜀(jdbc 23) 중 수학 관련은 전부 xerial 의 `JDBC_EXTENSIONS` (extension-functions.c: `square`·`cot`·`reverse` 등, `log`=ln)
  를 요구 — `SQLITE_ENABLE_MATH_FUNCTIONS` 는 이미 켜져 있다. 비표준 함수이고 `log` 의미가 SQLite 와 반대라 넣지 않는다.

**크기**: 코어 jar 1,696,561 → 1,796,688 B (+98 KiB, +5.9%). wasm 2,037,279 → 2,262,272 B (코드 섹션 1,639,572 → 1,763,055).
단계별 wasm(디버그 섹션 포함): 3.53.1 재빌드 2,036,831 → +ext/misc·uuid·csv 2,173,838 → 3.55.0·wasi-sdk 35 2,262,156 → +gc 중첩 2,262,272
(sqlite-vec 시제품을 넣으면 2,377,774).

## §48. 회귀 수정 이식 (archive/wasmgc-bridge `6a201bc`) + JDBC 의 sqlol 옵션 (2026-12-20)

`6a201bc`(리뷰 수정) 의 회귀 테스트를 먼저 옮겨 HEAD 에서 실제로 재현되는 것만 고쳤다.

| 테스트 | HEAD 에서 | 수정 |
|---|---|---|
| `BusyRetryTest` | 단일 문장 BUSY 재시도 47 초, 다중 문장이 BUSY 에서 앞 문장까지 다시 실행 | `RetryPolicy.WINDOW_MS`(1 초) 마감 창, 트랜잭션 안(autocommit off)이면 재시도 안 함, 다중 문장(`exec`)은 재시도 없음 |
| `MemoryWaitNotifyTest` | 늦게 온 대기자가 앞선 notify 를 가로챔 (0, 기대 2) | `PagedMemory` 대기 상태에 `generation` (도착 뒤 깨움만 가져감) + 비면 맵에서 제거(`dead`) + 포화 마감. `lock(addr)` 은 지우지 않는 별도 맵 |
| `CallbackExceptionTest` | 콜백 예외가 wasm 을 넘어 메모리 범위 밖 접근 | jdbc `WorkerDB`: busy·progress·commit·rollback·update·collation 콜백을 `guarded` 로 감싸 오류를 보관 → 호출 끝에 SQLException. 중첩 UDF 호출 상태 저장·복원 |
| `FileUriTest` | `file:` 이 작업 디렉터리 상대 경로로 (`InvalidPathException` on Windows) | jdbc `openDB` 에서 URI 해석: 퍼센트 디코딩, `file://`(빈·localhost 호스트), Windows `/C:/`, `mode=memory`·`mode=ro` |
| `WalIndexReuseTest` | 통과 (§41 로 이미 해결) | — |
| `GcCollectReentryTest` | 중첩 `queryGc` 가 null 참조 trap | wasm 재빌드로 해결 — §47 (Duet: 누적기 스택·`gc_abort`). 이 커밋의 `@Disabled` 판은 §47 의 테스트로 대체 |

함께 옮긴 것 (테스트 없이 코드 리뷰로):
- `SqliteWorker.interrupt()` 를 `dbGate` 락 아래로 (닫는 중 해제된 db 에 interrupt 금지), `stop()` 은 진행 중 문장을 1 초 기다리고
  interrupt 후 60 초. 멈추지 못하면 `closed` 를 되돌리고 던진다 — `SqliteConnection`·`WorkerDbPort`·`SqliteDataSource`·`SqliteWal`
  의 `close()` 도 실패하면 런타임을 닫지 않고 다시 close 할 수 있게 (전엔 실행 중인 워커 밑의 런타임을 닫았다).
- `SqliteWal.open(..., options)` (`@JvmOverloads`), `readers >= 1`, 워커마다 `cacheSizeKiB`. 옵션→런타임 변환은
  `openRuntimeHandle(dir, name, options)` 하나로 (`jvmPageCache` 포함).
- `JvmVfsRuntime` 생성 실패 시 WASI·자체 실행기 정리. malloc 0 → SQLITE_NOMEM (SQL 버퍼·scratch). 집계 `xInverse` 의 aggSet 실패도 오류로.
- jdbc: 실제 경로(`toRealPath`)로 런타임 공유 키, `SQLitePooledConnection` 이 `InvocationTargetException` 을 벗겨 오류 이벤트를 낸다,
  열기 실패의 원인이 SQLException 이면 그대로 (전엔 "Error opening connection" 으로 덮었다).

### JDBC 에서 sqlol 옵션 — `sqlol.*`

URL `jdbc:sqlite:/data/app.db?sqlol.memoryMode=SHARED&sqlol.locking=NATIVE` 또는 Properties 같은 키 (Properties 가 이긴다).
키: `memoryMode`·`locking`·`linearMemory`·`tempStore`·`fixedHeapMiB`·`yieldEveryOps`·`jvmPageCache`·`attachDirs`
(경로 구분자)·`executor`(ExecutorService 객체 — Properties 로만, `SQLiteConfig.setSqlolExecutor`). 대소문자 무관.
모르는 키·잘못된 값은 SQLException (오타가 조용히 기본값이 되지 않게). `cacheSizeKiB` 는 받지 않는다 — 커넥션마다 거는
PRAGMA 라 드라이버의 `cache_size` 로 (안내 메시지와 함께 SQLException).

같은 JVM 에서 한 파일은 런타임(SqliteDataSource) 하나를 공유한다. `locking=NATIVE` 도 다른 **프로세스**(네이티브 sqlite3·다른 JVM)
와의 호환용이다: 같은 JVM 의 런타임 둘은 JDK 파일 락이 JVM 단위(`OverlappingFileLockException`)이고 POSIX fcntl 락은 fd 하나만
닫혀도 프로세스 전체가 풀리므로 서로 조정되지 않는다 (네이티브 SQLite 가 프로세스 전역 inode 표로 막는 것; 한 프로세스에 SQLite
두 벌이 링크된 것과 같은 위험). `DbOwnerLock` 이 JVM 안의 두 번째 런타임을 모드와 상관없이 거부하는 이유.

그래서 옵션은 파일당 하나: 첫 커넥션의 옵션으로 만들고, 뒤 커넥션이 **지정한** 옵션이 다르면 SQLException (열린 옵션과
"빼면 합류" 안내 포함), 지정하지 않으면 합류. `executor` 는 비교하지 않는다 (객체 동일성 — 먼저 연 쪽 것을 쓴다).
다 닫힌 뒤엔 새 옵션으로 열린다. 테스트 `SqlolOptionsTest`.
남는 한계: 결과가 여는 순서에 달려 있다 (맨 URL 이 먼저 열면 기본값 런타임이 생겨 옵션을 지정한 쪽이 거절된다).
다음 단계로 SharedVfs(락·wal-index·페이지 캐시)를 파일당 하나로 두고 런타임은 커넥션 옵션대로 만들어 그 위에 붙이면
`locking`·`jvmPageCache` 만 파일 단위로 남고 나머지는 커넥션마다 달라도 된다.

`sqlol.extensions` (§47 의 `SqliteExtension`): `DEFAULT`(기본, CSV 뺀 전부)·`NONE`·이름 목록(`,`), 합집합 — 예 `DEFAULT,CSV`.
드라이버가 알리는 SQLite 버전(`WorkerDB.version()`·`sqlite-jdbc.properties`)도 3.55.0 으로 (§47 의 남은 일).

### BUSY 창이 드러낸 것

JDK 21 전체 실행에서 `JvmPageCacheTest`(쓰기 2 + 읽기 4 + 60 트랜잭션마다 `wal_checkpoint(RESTART)`)가 `BEGIN IMMEDIATE` 의
BUSY 로 실패했다 — 한 번의 시도가 busy_timeout(5초)을 다 쓰고 5.4초 (오류 메시지에 시도 수·경과 시간을 넣었다).
RESTART 체크포인트가 읽기들이 빠질 때까지 쓰기 락을 쥐고 기다리는 것으로, 네이티브 SQLite 도 같은 상황에서 BUSY 다.
전에는 200회 × busy_timeout 재시도가 가려 줬다. 같은 구조인 `FixedHeapTest` 도 JDK 25 에서 같은 식으로 실패 — 두 테스트의
쓰기가 앱처럼 BUSY 에서 다시 하도록 고쳤다 (나머지 경합 테스트는 이미 `retry` 헬퍼를 쓴다).

그 실패 뒤 테스트가 **멈췄다** (17 분): 실패 후 `pool.shutdownNow()` 가 wasm 안에서 문장을 돌던 읽기 스레드를 인터럽트 →
endive 가 `WasmInterruptedException` 으로 게스트 프레임을 풀어 sqlite 뮤텍스가 잠긴 채 남음 → `ds.close()` 의 `sqlite3_finalize`
가 그 뮤텍스를 영원히 기다림 (jstack: `PagedMemory.await` 하나뿐, 쥔 스레드 없음). 이번 변경 전부터 있던 위험이다 —
후속: wasm 밖으로 예외가 빠져나간 런타임을 "오염"으로 표시하고 닫을 때 게스트를 부르지 않고 버린다 (커넥션별 모드는 그 메모리만,
공유 모드는 런타임 전체).

검증 (Windows 11): sqlite 211 (JDK 25·21) / jdbc 481 (JDK 25·21) / Spring 3, `-Dsqlol.locking=NATIVE` sqlite 211 / jdbc 481 — 실패 0.
merge (§47 Duet + §48) 후 (Windows 11, SQLite 3.55.0 wasm): sqlite 215 (JDK 25·21, 건너뜀 17·19) / jdbc 482 (JDK 25·21) / Spring 3,
NATIVE sqlite 215 / jdbc 482 — 실패 0.

## §49. 스레드 인터럽트 = 깨끗한 SQLITE_INTERRUPT (2026-12-20)

§48 에서 두 번 겪은 멈춤의 원인: endive 생성 코드는 뒤로 가는 분기·호출마다 `checkInterruption()` 을 불러, 스레드가
인터럽트돼 있으면 `WasmInterruptedException` 으로 게스트 C 코드를 **아무 데서나** 끊는다. sqlite 뮤텍스·malloc 힙을 쥔 채로
끊기면, 그 메모리를 쓰는 다음 호출(같은 커넥션의 `close` 의 `sqlite3_finalize`, SHARED 면 다른 커넥션 전부)이 영원히 기다린다.
`ExecutorService.shutdownNow()`·`Future.cancel(true)`·풀 종료처럼 앱이 평범하게 하는 일로 생긴다.

바꾼 것 — 인터럽트는 게스트를 끊지 않고, 문장 경계에서 SQLite 방식으로 끝낸다:
- **생성 코드의 인터럽트 확인 끄기**: `generateWasmAot` 가 생성 직후 `JvmVfsModuleMachineShaded.checkInterruption()V` 를
  빈 메서드로 바꾼다 (ASM, buildscript classpath 에 이미 있음). 이름·시그니처가 바뀌면 빌드가 실패한다 (endive 갱신 때 조용히 옛 동작으로
  돌아가지 않게). 런타임 쪽 `Instance.setTailCall` 의 확인은 꼬리 호출 순환에서만 불리고 SQLite C 빌드엔 없다.
- **progress handler 가 본다**: 모든 워커 커넥션에 기본 progress handler (`installProgress`, 전 `installYield`) — 주기는
  `yieldEveryOps` 가 있으면 그것, 없으면 1000 VDBE 명령. 스레드가 인터럽트돼 있으면 1 을 돌려 문장이 `SQLITE_INTERRUPT` 로 끝난다.
  사용자 progress handler 가 걸린 동안에도 먼저 본다. **플래그는 지우지 않는다** — 호출자가 본다. 커넥션은 계속 쓸 수 있다.
  비용: 3M 행 재귀 CTE·200k 행 스캔에서 회차 편차보다 작다 (주기 1000 vs 사실상 끔 비교, 끈 쪽이 오히려 느리게 나옴).
- **게스트 안의 기다림은 끊지 않는다**: `PagedMemory.await` (memory.atomic.wait — 뮤텍스·pthread_join) 는 인터럽트를 받아도 끝까지 기다리고
  플래그만 되살린다. WASI `poll_oneoff`(busy handler 의 잠) 은 인터럽트되면 플래그를 되살리고 EINTR — SQLite 기본 busy handler 는
  지연 표로 시간을 세므로 잠이 바로 끝나면 금방 BUSY 로 돌아온다.
- **호스트 쪽 재시도·닫기**: BUSY 재시도(`retryBusy`·`WorkerDbPort.step`)는 인터럽트된 스레드면 다시 하지 않는다 (`SQLITE_INTERRUPT`).
  `SqliteWorker.stop()` 의 시간 제한 `tryLock` 이 인터럽트에 `InterruptedException` 을 던져 **인터럽트된 스레드가 커넥션을 못 닫던**
  §48 의 회귀를 고쳤다 (인터럽트로 끊지 않고 기다린 뒤 플래그만 되살림). 파일 I/O 는 원래 인터럽트와 무관하다 (§32, RandomAccessFile).

사용자에게 보이는 동작: 긴 문장을 돌리는 스레드를 인터럽트하면 다음 확인 지점(≤1000 명령)에서 rc 9 (`SqliteNativeException` /
JDBC `SQLException` errorCode 9). 뮤텍스·join 대기나 체크포인트처럼 한 명령이 긴 구간은 그 구간이 끝난 뒤. 전처럼 엔진 예외로
"아무 데서나" 끊기는 일은 없다. 취소는 지금처럼 `cancel()`(`sqlite3_interrupt`) 도 된다.

테스트: `InterruptTest` (SHARED·PER_CONNECTION — 긴 문장 인터럽트 후 같은 커넥션 재사용·플래그 유지, 쓰기 4 + 읽기 4 를 `shutdownNow()`
로 끊은 뒤 `close` 가 60초 안에 끝나고 다시 연 DB 의 integrity_check), jdbc `InterruptJdbcTest` (errorCode 9, 인터럽트된 스레드의 close).
`GuestThreadsTest` 의 NATIVE 매핑 인터럽트 테스트는 이제 "플래그가 남고 문장·close 가 정상으로 끝난다" 를 본다.

검증 (Windows 11): sqlite 219 (JDK 25·21) / jdbc 484 (JDK 25·21) / Spring 3, NATIVE sqlite 219 / jdbc 484 — 실패 0.

## §50. wasm strip + 경로와 무관한 재현 빌드 (2026-12-20, Duet `duet/linux-verify`)

- `build.sh`: `wasm-merge` 결과를 `out/sqlite3-jvm-merged.wasm` 에 두고 `wasm-tools strip` 해서 `chicory-aot/sqlite3-jvm.wasm` 으로.
  기본 strip 은 사용자 정의 섹션(wasi-libc 의 `.debug_*`, `producers`, `target_features`)을 지우고 `name` 은 남긴다 (지금 모듈엔 `name` 이 없다).
  §47 결과 문서의 "~140 KB" 는 잘못 셌다 — `.debug_info`·`.debug_abbrev` 까지 합쳐 실제로는 **~350 KB** (2,262,272 → 1,911,884 B).
- strip 만으로는 AOT 산출물이 **바이트 단위로 같다**: 커밋본 wasm 과 그걸 strip 한 wasm 으로 각각 `:modules:sqlite:jar` 를 만들어 풀어 비교
  (`diff -r` 차이 없음, 1,801,579 B 둘 다). AOT 는 사용자 정의 섹션을 읽지 않는다.
- strip 뒤에도 빌드 디렉터리에 따라 바이트가 달랐다 — 데이터 섹션에 `…/wasm-lib/out/ext_misc.c` 절대 경로가 있었다. ext/misc 소스의
  `assert` 가 켜진 채라 실패 메시지용 `__FILE__` 이 들어간 것. `ext_misc.o` 를 `-DNDEBUG` 로 (sqlite3.c 는 원래 assert 가 꺼져 있다).
  이제 서로 다른 경로 두 곳에서 빌드한 결과가 md5 까지 같다 (`23289910…`). 데이터 섹션에 `/home` 같은 경로 문자열 없음.
- 크기: wasm 2,262,272 → **1,896,268 B**. 코어 jar 1,801,579 → **1,784,479 B** (−17 KB — assert 를 뺀 몫. strip 몫은 0).
- §49 의 `disableInterruptPolling` 은 재생성한 머신 클래스에서도 `checkInterruption()V` 를 정확히 1개 찾아 비운다 (빌드 통과, `javap` 로 본문 `return` 확인).

## §51. 파일마다 조정 상태 하나, 런타임은 커넥션 옵션대로 (2026-12-20)

§48 의 남은 한계 ("같은 파일 = 런타임 하나 = 옵션 하나", 여는 순서에 따라 거절) 를 푼다. 네이티브 SQLite 에서 프로세스에 하나뿐인 것은
라이브러리가 아니라 파일별 inode 표(락·shm)다. 여기서 그 역할은 [SharedVfs] (락 표·wal-index 공유 페이지·JVM 페이지 캐시) 인데,
지금까지는 커넥션별 모드에서만 썼고 공유 모드 런타임은 자기 것을 따로 가졌다.

- `SharedVfs` 를 **파일마다 하나, 모든 모드에서** 쓴다. 락 규약(`nativeLocking`)도 여기로 (파일 단위).
  `JvmVfsRuntime(…, shared: SharedVfs, perConnection: Boolean, …)` — 전엔 `shared == null` 이 곧 공유 모드였다.
- `RuntimeHandle` 은 그 위에 런타임을 설정(`RuntimeSpec` = memoryMode·linearMemory·fixedHeapMiB·yieldEveryOps·extensions)대로 붙인다:
  커넥션별 모드 = 커넥션마다 새 런타임(커넥션 소유), 공유 모드 = DataSource 기본 설정이면 `rt`, 아니면 설정마다 하나(핸들과 같이 닫힘).
  실행기는 설정 키에 넣지 않는다 (객체 동일성 — 공유 모드 런타임은 처음 만든 쪽 실행기를 쓴다).
- 공개 API: `SqliteDataSource.getConnection(options)`, `openPort(readOnly, onClose, options)`. 파일 단위 옵션
  (`locking`·`jvmPageCache`·`tempStore`·`attachDirs`) 이 DataSource 와 다르면 `IllegalArgumentException` (무엇이 다른지 말한다).
  `tempStore`(JVM_HEAP 은 핸들이 FS 를 소유)·`attachDirs`(NATIVE 락의 경로 해석이 첫 런타임 기준) 는 파일 단위로 남겼다.
- JDBC: `WorkerDbRuntimes` 가 자체 비교를 버리고 core 에 맡긴다 — 런타임 옵션은 커넥션마다 달라도 되고(같은 파일 상태 위에
  그 설정의 런타임), 파일 단위 옵션이 다르면 SQLException. 옵션을 지정하지 않은 커넥션은 DataSource 옵션으로 합류.
  앞 예("맨 URL 이 먼저 열면 `memoryMode=SHARED` 가 거절된다") 는 이제 둘 다 열린다.
- `:memory:` DataSource 도 옵션(fixedHeap·실행기·확장 등)을 그대로 쓴다 (전엔 memoryMode 만).

테스트: `MixedRuntimeTest` (공유/커넥션별 × HEAP/DIRECT 네 설정의 쓰기·읽기 커넥션이 같은 파일에서 동시에 — 합계 불변·integrity_check,
JVM·NATIVE 락 둘 다), 파일 단위 옵션 거절. jdbc `SqlolOptionsTest` 를 새 규칙으로 (메모리 모드·선형 메모리·확장이 다른 세 커넥션이
같은 데이터를 보고, `jvmPageCache` 가 다르면 거절).

## §52. `SQLITE_ENABLE_MEMORY_MANAGEMENT` 제거 — SHARED 쓰기 굶음 (2026-12-21, Duet `duet/linux-verify`)

원인 (3차 G, 결과 문서): 이 옵션은 pcache1 을 통합 캐시(mode-2)로 고정한다 → SHARED 런타임(= SQLite 인스턴스 하나)의 모든 커넥션이
페이지 캐시 그룹 하나와 LRU 뮤텍스 하나를 같이 쓰고, 읽기 8개가 점 조회마다 그 뮤텍스를 잡아 writer 가 굶었다 (writer 시간의 ~80% 가
`pcache1Fetch`/`pcache1Unpin` 의 futex 대기). 옵션을 빼면 `SQLITE_THREADSAFE` 빌드는 커넥션마다 캐시를 따로 가진다 (`separateCache`).

- `build.sh`·§2 플래그 목록에서 삭제, §17 "압박 시 동작" 고침. 코드 변경은 `JvmVfsRuntime` 주석 한 줄뿐.
- 재빌드: 두 경로에서 같은 md5 `01137d99…`. wasm 1,896,268 → **1,894,840 B**, 코어 jar 1,788,587 → **1,787,958 B**. `disableInterruptPolling` 통과.

**얻은 것** (`MemoryModeBenchTest` JVM 락 3회 중앙값, Linux 4 vCPU):

| 셀 | 4w+4r tx/s 전 → 후 | 1w+8r tx/s 전 → 후 | 읽기 q/s (1w+8r) 전 → 후 |
|---|---|---|---|
| SHARED + DIRECT_BUFFER | 2,006 → **9,334** | 857 → **10,590** | 59,181 → 73,232 |
| SHARED + HEAP | 1,458 → **11,775** | 764 → **10,625** | 60,211 → 70,105 |
| PER_CONNECTION + HEAP | 7,731 → 7,197 | 7,478 → 7,422 | 66,307 → 68,959 |

이 벤치에서는 SHARED 가 쓰기도 PER_CONNECTION 을 넘는다 — §44 의 기본값(PER_CONNECTION) 근거였던 "동시 쓰기 2.5~2.8배" 가
이 옵션 탓이었을 수 있다 (Windows 에서 다시 잴 것).

**잃은 것 — 고정 C 힙에서 NOMEM** (이게 가장 중요한 결과):
- `sqlite3_release_memory()` 가 빠지면서, soft heap limit 에 닿았을 때 **다른 커넥션의** 캐시 페이지를 풀어 주는 길이 사라졌다.
  각 커넥션은 자기 캐시 안에서만 재활용하므로, 커넥션 수 × 캐시가 풀을 다 차지하면 그 위의 할당(정렬 버퍼 등)이 NOMEM 이 된다.
- `FixedHeapTest` "선형 메모리 - 커넥션 24개 기본 cache_size 동시 스캔·정렬…" (SHARED, 풀 8MiB, 24 커넥션) 이 **세 세트·JDK 21 모두 실패**:
  `query rc=7 (out of memory): SELECT k FROM (SELECT k, b FROM t ORDER BY k) LIMIT 1`. 옛 wasm 에서는 통과.
  같은 테스트의 나머지 둘(일관성·큰 할당)과 `JvmPageCacheTest`·`HeapTempStoreTest` 는 통과.
- 경계 (같은 부하, 프로브 — 성공/실패 문장 수, 96 중):

| 설정 | 옛 wasm | 새 wasm |
|---|---|---|
| SHARED 풀 8MiB, 24 커넥션 | 96/0 (C 힙 최고 6MiB) | 77/**19** (7MiB) |
| SHARED 풀 12MiB, 24 커넥션 | 96/0 | 92/**4** |
| SHARED 풀 16MiB, 24 커넥션 | 96/0 | 96/0 (15MiB) |
| SHARED 풀 8MiB, 8·12 커넥션 | 통과 | 통과 |
| SHARED 풀 8MiB, 24 커넥션, cache_size 256KiB | 96/0 | 76/**20** |
| PER_CONNECTION 풀 8MiB, 24 커넥션 | 통과 | 통과 (커넥션마다 풀) |

  실패는 전부 ORDER BY 문장. cache_size 를 줄여도 실패가 그대로라 페이지 캐시만의 문제는 아니다 — 정렬 버퍼 할당이 풀의 남은 자리를 못 얻는다 (추정).
  옛 wasm 은 같은 부하에서 1.5~1.8배 느렸다 (release_memory 가 남의 캐시를 비우는 비용).
- 판단할 것 (Windows 쪽, 손대지 않았음): ① 고정 힙을 쓸 때 풀 크기를 커넥션 수에 맞추라고 문서화하고 테스트 풀을 16MiB 로,
  ② 고정 힙 모드에서만 비슷한 동작을 직접 (예: soft limit 에 닿으면 다른 커넥션에 `sqlite3_db_release_memory` — 이건 옵션 없이도 있다),
  ③ 옵션을 되살리고 SHARED 굶음은 다른 길로 (커넥션마다 `SQLITE_CONFIG_PCACHE2` 등). 고정 힙 프로브(풀 8MiB, 1w+8r)에서는 NOMEM 없이
  SHARED 쓰기가 258 → 1,787 tx/s 로 올랐다.

## §53. 쓰기 1 + 읽기 N — 어디서 기다리나 (2026-12-21, Windows)

같은 부하(Duet `StarveProbeTest` — 자동 커밋 INSERT 를 쉬지 않는 writer 1 + 20만 행 점 조회 reader N, 6초)로 Windows 11 (24 스레드) 에서:

| 조건 | 쓰기 tx/s | 읽기 q/s |
|---|---|---|
| PER_CONNECTION r=0 | 27.2~28.0k | — |
| PER_CONNECTION r=8 | 14.7~15.6k | 243~264k → **280~291k** |
| SHARED r=8 | 5.7~6.4k | 108~117k |

writer 스택 표본 (3ms, 표본 추출 자체가 처리량을 깎으므로 비율만):
- PER_CONNECTION: 거의 전부 RUNNABLE (wasm 실행 ~50%, `HostFiles.write` 12%, `sync` 6%). 락 대기는 `JvmVfsLocks.shmLock` 3% 뿐 —
  r=0 대비 절반은 락이 아니라 CPU·메모리 대역 몫.
- SHARED: `PagedMemory.await` (게스트 뮤텍스 = pcache1) 34% + `wake` 의 락 5% — §52 가 겨냥하는 곳.

바꾼 것: **`JvmPageCache` 적중 읽기에서 락을 뺐다.** 파일마다 `ReentrantLock` + `TreeMap` 이던 것을 `ConcurrentSkipListMap` 으로,
적중(조회 + wasm 메모리로 복사)은 락 없이. 일관성 규칙(§16 세대 토큰)은 그대로 — 채우기의 "토큰 확인 + 넣기" 와 쓰기의
"세대 증가 + 겹치는 엔트리 제거" 만 락 안. 미스 토큰은 맵을 본 뒤 읽고, 실제 쓰기 → 무효화 순서라 새 토큰이면 디스크도 새 바이트.
읽기 +10% 남짓, 쓰기는 그대로 (Windows 에선 writer 가 이 락에서 기다리지 않았다).

해 보고 버린 것: `PagedMemory.wake` 를 `signalAll` 대신 깨울 수만큼 `signal` — SHARED r=8 쓰기 5.7~6.3k 로 차이 없음. 되돌렸다
(효과 없는 동기화 변경은 남기지 않는다). §52 뒤 SHARED 를 다시 재서 그때 판단.

**§52 를 합친 뒤 Windows 재측정** (`MemoryModeBenchTest` 3회 중앙값, JDK 25, JVM 락, 기본 HEAP):

| 셀 | 4w+4r 쓰기 / 읽기 | 1w+8r 쓰기 / 읽기 |
|---|---|---|
| SHARED | 6,266 tx/s / 315k q/s | 4,845 (3.7~6.4k) / 222k (189~304k) |
| PER_CONNECTION | 5,775 / 276k | 6,140 / 300k |

- 이 기계에선 두 모드가 같은 범위 — §44 의 "동시 쓰기 2.5~2.8배" 차이는 사라졌다. SHARED 1w+8r 만 회차 편차가 크다.
  (§44 표의 PER_CONNECTION 14~18k 와 절대값이 다른 것은 그때와 기계 부하가 달라서 — 같은 실행 안의 두 모드 비교만 본다.)
- 기본값은 그대로 PER_CONNECTION: 성능 근거는 약해졌지만 커넥션 격리(한 커넥션의 메모리 압박·실패가 남에게 안 번짐)와
  고정 힙 크기 규칙이 단순하다는 점(§17)이 남는다. SHARED 의 이점은 커넥션 20개에 힙 +6MiB (PER_CONNECTION +88MiB).
- 고정 힙 `FixedHeapTest` 24 커넥션은 풀 16MiB 로 (§17 풀 크기 규칙). 전체: sqlite 221·jdbc 484·Spring 3, JDK 21, NATIVE 락 모두 실패 0.

## §54. 커넥션별 페이지 캐시 + 고정 힙 캐시 간 회수 (2026-12-21, Duet — `duet/pcache2-exp` 실험 후 채택)

§52 뒤 남은 문제: SHARED 고정 힙에서 24 커넥션이 8MiB 풀에 들어가지 못한다 (정렬이 NOMEM). §53/§17 의 답은 풀을 16MiB 로 키우는
규칙(1번). 이 절은 3번(사용자가 1번 대신 채택) — 풀을 그대로 두고 **놀고 있는 다른 커넥션의 캐시 페이지를 풀어 주는 경로**를 되살리되, §52 의
쓰기 굶음(통합 캐시 LRU 뮤텍스 하나)은 다시 만들지 않는 것 — 을 시험한 기록이다. 채택하면서 §17 풀 크기 규칙과 `SqliteOptions` KDoc 을 8MiB 기준으로 되돌리고 실험 스위치를 뺐다.

### 원인부터 (같은 빌드, 실험 스위치 `-Dsqlol.pcache=builtin` 으로 SQLite 기본 pcache1 과 A/B)
`FixedHeapProbeTest` (FixedHeapTest 와 같은 부하: 8000행×4000B, 24 커넥션이 전체 스캔 + ORDER BY 를 2회씩, 96 문장):

| 풀 · cache_size | pcache1 (성공/96) | 이 절의 캐시 |
|---|---|---|
| 8MiB · 기본(2MiB) | 82, 88, 90, 91 | **96, 96** |
| 12MiB · 기본 | 90, 96 | 96, 96 |
| 16MiB · 기본 | 96, 96 | 96, 96 |
| 8MiB · 256KiB | 75, 90, 92, 96 | 96, 96 |
| 8MiB · **64KiB** | **96, 96, 96** | 96, 96 |
| PER_CONNECTION 8MiB | 96 | 96 |

- 캐시를 64KiB × 24 = 1.5MiB 로 줄이면 pcache1 도 매번 통과한다 → NOMEM 의 원인은 정렬 버퍼가 아니라 **커넥션들이 쥔 페이지 캐시**.
  256KiB × 24 = 6MiB 는 soft limit(6MiB)과 같아 경계에 걸린다 (4차의 256KiB 실험이 캐시를 사실상 줄이지 못했다는 지적이 맞다).
- 실패 수가 회차마다 다르다 (스케줄링에 따라 정렬이 몰리는 정도가 달라서). 비교는 여러 회차로.

### 설계 — `wasm-lib/jvm_pcache.c` (`SQLITE_CONFIG_PCACHE2`, sqlite3_unit.c 가 아말감 뒤에 include)
- 캐시는 pager 마다 하나, 자기 해시 + LRU (pcache1 의 분리 캐시와 같은 모양). 페이지 버퍼는 `sqlite3Malloc` 으로 **선형 메모리**에
  잡고 캐시에 있는 동안 움직이지 않는다 — §16 의 "재-fetch 시 같은 주소" 불변식을 건드리지 않는다. 재활용·회수 대상은
  pcache.c 가 `xUnpin` 으로 넘긴(= nRef 0, clean) 페이지뿐이고, pcache.c 는 그 페이지를 기억하지 않고 다음에 `xFetch` 로 묻는다
  (pcache1 통합 캐시가 다른 커넥션 페이지를 재활용하던 것과 같은 계약).
- `createFlag` 규칙은 pcache1 그대로: 1 이면 고정 페이지가 cache_size 의 90% 이상이거나 압박 중 재활용할 게 부족할 때 NULL
  (pcache.c 가 dirty 페이지를 spill 하고 2 로 다시 묻는다), cache_size 에 닿았거나 압박(`sqlite3HeapNearlyFull`)이면 자기 LRU 재활용.
- **평소(dlmalloc)**: 캐시에 뮤텍스가 없다 — 캐시는 그 커넥션의 db 뮤텍스 아래에서만 불린다 (pcache1 분리 캐시와 같음).
  버린 페이지 버퍼는 캐시마다 64개까지 빈 목록에 두고 다시 쓴다 (pcache1 의 묶음 할당 대응 — 없으면 다른 커넥션의 쓰기 뒤
  `pager_reset → xTruncate(0)` 마다 malloc/free 가 dlmalloc 전역 락을 오가서 SHARED 4w+4r 쓰기가 ~30% 떨어졌다).
- **고정 힙(memsys5)일 때만** 캐시 간 회수:
  - 캐시마다 FAST 뮤텍스 하나 + 등록부(캐시 목록, 뮤텍스 하나). 등록부를 막고 잡는 건 `xCreate`/`xDestroy` 뿐이고 그때 다른 락은 없다.
  - 할당기를 감싼다 (`SQLITE_CONFIG_GETMALLOC` → 래퍼 `SQLITE_CONFIG_MALLOC`). 래퍼는 언제나 `mem0.mutex` 아래에서 불리므로
    (MEMSTATUS=1) 그 안에서는 아무 캐시도 기다리지 않는다: `mem0.nearlyFull` 이거나 memsys5 가 NULL 을 주면 **mem0 를 놓고**
    (`sqlite3MallocAlarm` 이 `sqlite3_release_memory` 를 부르던 방식 그대로) 등록부와 다른 캐시를 **tryLock 으로만** 잡아
    빈 목록과 LRU 끝 페이지를 `sqlite3_free` 한 뒤 mem0 를 다시 잡고 재할당한다 (실패면 요청의 2·4·8·16배까지 풀며 4회).
    잡히지 않는 캐시(그 커넥션이 지금 쓰는 중, 자기 캐시 포함)는 건너뛴다. 시작 캐시는 돌아가며 바꾼다.
  - 이 경로는 **db 뮤텍스를 잡지 않는다** — 옛 `sqlite3_release_memory` 가 pcache 그룹 락 하나만 잡던 것과 같은 범위.
    잠금 순서는 캐시 → mem0 (페이지 할당) 하나뿐이고, 반대 방향은 전부 tryLock 이라 교착이 생길 수 없다.
- `SQLITE_ENABLE_MEMORY_MANAGEMENT` 는 되살리지 않았다: 맞춤 pcache 를 쓰면 `sqlite3_release_memory` →
  `sqlite3PcacheReleaseMemory` 는 pcache1 의 그룹만 훑으므로 아무것도 못 푼다 (MM 이 하던 일을 위 래퍼가 대신한다).
  MM 의 다른 효과(pcache1 을 통합 캐시로 고정)는 pcache1 을 안 쓰니 상관없다.
- 실험 동안 쓴 `-Dsqlol.pcache=builtin`(pcache1 A/B) 스위치는 채택하며 뺐다 (C 의 `jvm_config_pcache(0)` 은 남김). 진단 `JvmVfsRuntime.pcacheStat(0..3)`: 회수 페이지 수,
  회수 호출 수, 회수 뒤 재할당 성공 수, 캐시 간 회수 켜짐. 8MiB 24 커넥션 한 번에 회수 ~700~930 페이지 / ~380~500 호출, 재할당 성공 0
  (전부 soft limit 근처의 선제 회수로 끝나고 memsys5 가 NULL 을 주는 데까지 안 간다).
- wasm 1,894,840 → 1,900,830 B.

### 성능 (같은 빌드, pcache1 과 번갈아)
`MemoryModeBenchTest` (JVM 락, 3회 중앙값) — 오차 범위 안:

| 셀 | 4w+4r 쓰기 (이 캐시 / pcache1) | 1w+8r 쓰기 | 1w+8r 읽기 q/s | 점 조회 µs |
|---|---|---|---|---|
| SHARED + DIRECT_BUFFER | 6,236 / 6,097 | 2,392 / 2,172 | 100,022 / 67,781 | 13.6 / 12.8 |
| SHARED + HEAP | 5,240 / 6,323 | 2,343 / 2,307 | 92,390 / 86,846 | 13.4 / 13.6 |
| PER_CONNECTION + HEAP | 7,144 / 6,867 | 2,611 / 3,086 | 96,429 / 91,382 | 15.3 / 13.4 |

`StarveProbeTest` 쓰기 tx/s (이 캐시 3회 / pcache1 4회 중앙값): SHARED r=0/1/4/8 = 8,451/5,627/1,989/563 vs 10,058/6,017/1,901/585,
PER_CONNECTION r=8 = 622 vs 770, SHARED 고정 8MiB r=8 = 646 vs 668. 고정 힙 셀에서 회수 경로가 쓰기를 깎지 않는다.

**주의 — §53 뒤 이 기계의 1w+8r**: 위 1w+8r 쓰기 ~2.3k 는 두 캐시 모두 같고, 4차(3ee628b) 표의 10.6k 와 다르다. 같은 시간에
3ee628b 와 9624050(+이 캐시)을 번갈아 재면 SHARED 1w+8r 쓰기 6.1~8.5k → 1.9~2.1k, 읽기 40~43k → 85~86k q/s
(PER_CONNECTION 5.7k → 2.5k, 읽기 52k → 90k). 페이지 캐시와 무관하게 §53(JvmPageCache 적중 읽기 무잠금) 뒤 읽기가 빨라진 만큼
쓰기가 줄었다 — writer 표본의 65% 가 `JvmVfsLocks.shmLock` 대기 (WAL 읽기 락 쪽). Windows 표(§53)와 방향이 다르니 그쪽에서 판단.

### 검증
- `FixedHeapTest` 는 이 브랜치에서 풀 **8MiB** 로 되돌렸다 — 세 세트·JDK 21 모두 통과 (24 커넥션, 선형 메모리 그대로).
- 세 세트 + JDK 21: sqlite 221·jdbc 484·Spring 3. 실패는 jdbc 의 root 전용 1개와, `FixedHeapTest` 일관성 테스트의 5분 시간 초과
  — 후자는 **손대지 않은 9624050 에서도 Linux(CPU 4)에서 나고** 3ee628b 에서는 3.8초에 통과한다 (§53 뒤). 가상 스레드 캐리어를
  24개로 주면(`-Djdk.virtualThreadScheduler.parallelism=24`) 이 브랜치에서도 기본·SHARED 모두 1~6초에 통과. 자세한 건 결과 문서 5차.
- wasm 은 서로 다른 두 경로에서 같은 바이트 (`1f5459362b0937e9d43ee23ad1bc2efb`).

## §55. JDK 25+ 가상 스레드 양보는 `parkNanos(1)` — `Thread.yield()` 가 타이머로 깬 스레드에 차례를 못 넘긴다 (2026-12-21, Windows)

증상 (Duet 결과 문서 5차 I5): `FixedHeapTest` 일관성 테스트가 Linux(CPU 4)에서 5분 시간 초과. Windows 에서 캐리어를 4개로
(`-Djdk.virtualThreadScheduler.parallelism=4`, 이제 테스트 JVM 으로 전달된다) 주면 똑같이 재현, 5개면 6초에 통과.

- 계측: 읽기 4개는 초당 ~570 문장씩 계속 진행, 커밋은 50 에서 멈춤 — 한 writer 는 첫 `wal_checkpoint(RESTART)` 의 busy handler,
  다른 writer 는 `BEGIN IMMEDIATE` 의 busy handler 에서 잠든 채 **다시 올라오지 못함** (busy_timeout 5초가 끝나지도 않는다).
  읽기 4개가 막히는 곳 없이 캐리어 4개를 다 쥐어서다. §53 전엔 읽기가 페이지 캐시 락에서 잠깐씩 park 해 틈이 났다 (§53 이 원인이
  아니라 가리던 것을 걷어냈다).
- `yieldEveryOps = 1000` 도 안 풀렸다 — 양보는 초당 ~3,300회 일어나는데 writer 는 그대로. **순수 Java 로 재현**
  (캐리어 4, 쉬지 않는 가상 스레드 4 + `sleep(10)` 루프 하나, 3초 동안 깨어난 횟수, 이상값 ~300):

  | 회전하는 쪽이 부르는 것 | JDK 21.0.3 | JDK 25.0.5 (jbr) | JDK 26.0.1 |
  |---|---|---|---|
  | 없음 | 0 | 0 | 0 |
  | `Thread.yield()` | 190 | **0** | **0** |
  | `Thread.sleep(0)` | 190 | **0** | — |
  | `LockSupport.parkNanos(1)` | 193 | 295 | 296 |

  JDK 25 부터 타이머로 깨는 가상 스레드는 yield 하는 스레드들 뒤로 차례가 오지 않는다 (§23 의 측정은 writer 가 락에서 unpark
  되는 경우라 yield 로 풀렸다). 호출당 비용 (경합 없음): JDK 25 yield 0.5~0.7µs / parkNanos(1) 0.9~1.0µs, JDK 21 yield 0.4~0.7µs / parkNanos(1) ~5µs.
- 고침: `xProgress` 의 양보를 `JvmVfsRuntime.vtYield()` 로 — JDK 25+ 는 `parkNanos(1)`, 21 은 그대로 `Thread.yield()`.
  인터럽트 플래그가 서 있으면 parkNanos 는 바로 돌아오고 플래그를 지우지 않는다 (§49 그대로).
- 테스트: 일관성 테스트에 `yieldEveryOps = 1000` — 쉬지 않는 가상 스레드 읽기가 캐리어 수만큼이면 앱도 이걸 켜야 한다 (§23).
  기본값은 이때 0(끔)으로 두었다가 §56 에서 10000 으로 바꿨다.
- 결과 (Windows): 캐리어 4개로 sqlite 221 실패 0 (일관성 테스트 포함). 기본 캐리어로 sqlite 221 (JDK 25·21)·jdbc 484 (25·21)·Spring 3·
  NATIVE 락 sqlite 221·jdbc 484 모두 실패 0. 맞춤 페이지 캐시(§54) wasm 위.

## §56. `yieldEveryOps` 기본값 10000 (2026-12-21, Windows + Duet Linux 6차)

- 이유: §55 로 보면 끄고 두는 쪽이 함정이다. 쉬지 않는 가상 스레드 쿼리가 캐리어 수(보통 코어 수)만큼이면 busy handler 에서
  잠든 쓰기가 다시 돌지 못해 사실상 멈춘다 (busy_timeout 도 그 잠이 끝나야 센다). 4 vCPU 컨테이너의 가상 스레드 앱이면 흔한 조건.
- 숨은 동작이 아니다: `SqliteOptions.yieldEveryOps` 에 값이 보이고 0 으로 끈다. 결과·락 의미는 그대로, 스케줄링에만 관여.
- 플랫폼 스레드는 영향 없음: 진행 콜백은 인터럽트 확인(§49) 때문에 원래부터 1000 명령마다 불렸다 (`INTERRUPT_CHECK_OPS`).
  양보는 `isVirtual` 일 때만. 사용자 progress handler 를 걸어도 같은 콜백에서 양보하므로 슬롯 충돌 없음 (주기는 사용자 것).
- 측정 (`VtYieldBenchTest`, 가상 스레드 writer 4 × 300건 + 쉬지 않는 reader 4; 비용 = 10만 행 스캔 1건):

  | 조건 | N=0 writer | N=1000 writer | 스캔 플랫폼 N=0 → 1000 | 스캔 가상 N=0 → 1000 | N=100 가상 |
  |---|---|---|---|---|---|
  | JDK 25, 캐리어 24 | 701ms | 345ms | 315 → 313ms | 314 → 325ms | 365ms |
  | JDK 25, 캐리어 4 | **30초에 135/1200** | 450ms | 313 → 307ms | 325 → 313ms | 356ms |
  | JDK 21, 캐리어 24 | 758ms | 445ms | 293 → 288ms | 296 → 294ms | 318ms |

  Windows 에선 1000 의 비용이 노이즈 안 (±4%). 100 은 가상 스레드에서 +13~16%.
- 처음엔 1000 으로 올렸다 (3506544). Duet 6차(Linux 4 vCPU)에서 가상 스레드 스캔이 N=1000 에 +13~27% — 편차가 아니었다.
  같은 벤치의 "양보 N회" 가 PER_CONNECTION 에서 0 으로 찍히던 계수 버그(`ds.rt` 하나만 읽음 → `ds.runtimes()` 합산)를 고치고 보니
  스캔 1건에 N=1000 536회·N=10000 53회. 양보 1회 비용 (N=100 줄에서 역산):

  | | 양보 1회 | N=1000 스캔 비용 | N=10000 (추정) |
  |---|---|---|---|
  | Windows JDK 25 (`parkNanos`) | ~9µs | ~+2% | ~0.2% |
  | Linux JDK 25 (`parkNanos`) | ~47µs | ~+11% (실측 +13~27%) | ~1% |
  | Linux JDK 21 (`yield`) | ~32µs | ~+7% | ~0.7% |

  띄엄띄엄 부르면 매번 잠든 캐리어·타이머 스레드를 깨우는 지연이 붙는다 (연달아 부르면 1µs — §55 의 Cost 측정이 놓친 것).
  Linux 컨테이너는 이 지연이 5배쯤 크다.
- 그래서 **10000**: 멈춤은 그대로 막고 (캐리어 4, N=10000 writer 1200건 Duet 0.3~0.5초·Windows 0.46초), 비용은 ~1% 이하.
  대가는 읽기가 캐리어를 내놓는 간격 — 이 스캔 기준 1000 명령 ≈ 0.6ms 라 최대 ~6ms. 인터럽트 확인(§49) 주기도 같이 10000 이 된다.
- 대안으로 명령 개수 대신 시간(예: 2ms 넘게 쥐면 양보)도 있었으나 옵션 의미가 바뀌어 보류.
- 테스트: 일관성 테스트는 이제 기본값으로 돈다 (`yieldEveryOps` 지정 제거).

## §57. 양보는 JDK 21 도 `parkNanos(1)` (2026-12-21, Duet Linux 7차 + Windows 재현)

- 증상 (Duet 7차, `09e6267` 기본 10000): Linux 4 vCPU **JDK 21** 에서 `FixedHeapTest` 일관성 테스트가 4회 중 3회 5분 시간 초과.
  JDK 25 는 통과. 덤프는 §55 와 같은 모습 — 쓰기 둘은 busy 잠(`VirtualThread.sleepNanos`), 읽기 4개만 `sqlite3_step` 안에서 돈다.
- Windows 재현: JDK 21 (corretto 21.0.3) `-Djdk.virtualThreadScheduler.parallelism=4` → 3회 모두 150초 넘게 멈춤.
  같은 조건에서 `vtYield()` 를 `parkNanos(1)` 로만 바꾸니 3회 모두 통과 (18~24초, gradle 포함).
- 해석: §55 의 순수 Java 재현에선 JDK 21 yield 가 통했지만, 그건 양보를 쉬지 않고 부를 때다. 이 테스트의 읽기(`SELECT sum(bal)`, 2000행)는
  쿼리당 VM 명령 ~1만이라 10000 이면 양보가 드물고, JDK 21 의 yield 는 그때 타이머로 깬 writer 에게 차례를 넘긴다는 보장이 없다
  (1000 이던 6차엔 통과). parkNanos 는 타이머를 거쳐 다시 스케줄러 큐로 들어가므로 깨어나 기다리던 writer 와 공정하게 줄을 선다.
- 비용: 띄엄띄엄(50·300µs 간격) 부를 때 JDK 21 parkNanos 6.1·7.5µs, yield 1.8·2.0µs (Windows, `Spaced.java`). JDK 25 parkNanos 6~9µs 와 같은 급.
  기본 10000 이면 10만 행 스캔 1건에 53회라 무시할 만하다 (§56 표: Linux 에서도 ~1% 추정, Duet 7차 JDK 25 실측 +4%).
- 고침: `JvmVfsRuntime.vtYield()` = 언제나 `LockSupport.parkNanos(1)`. JDK 버전 분기(`YIELD_BY_PARK`) 삭제.
- 참고 (탐침, 커밋 안 함): 점 조회만 쉬지 않고 도는 읽기 4 + 쓰기 2, N=1000·캐리어 4·JDK 25 에서도 양보가 초당 ~2,700회 일어나고
  (읽기·쓰기 합산 — 짧은 문장도 진행 카운터가 쌓이는 것으로 보이나 누가 양보했는지는 안 나눴다) 20초 동안 커밋이 진행했다.
  다만 한 번 5초 가까이 커밋이 멈췄다 풀린 구간이 있었다 — 따로 볼 거리.

## §58. SHARED 1w+8r 쓰기 조사 + WAL 프레임 쓰기 합치기 (되돌림 — `wal-frame-combine` 브랜치로 분리) (2026-12-21, Windows)

**조사: SHARED 쓰기 1 + 읽기 8 이 Linux 4 vCPU 에서 ~2.5k tx/s (§53 전 6~8.5k) — 락이 아니라 CPU 몫.**
- Duet 의 `StarveProbeTest` 는 5ms 마다 `ThreadMXBean` 으로 스택을 뜬다. CPU 가 모자라면 그 표본이 결과를 크게 왜곡한다
  (Windows 에서 테스트 JVM 을 CPU 4개에 묶어 재현): 5ms 표본이면 SHARED r=8 쓰기 120~535 tx/s·쓰기 CPU 4~6%·읽기 CPU 합 ~120%
  (CPU 400% 중 ~270% 가 놀았다), 1초 표본이면 **2.1~3.7k tx/s**·쓰기 CPU 31~42%·읽기 240~320%. 그래서 "writer 표본 65% 가
  `JvmVfsLocks.shmLock`" (Duet 5차) 은 근거로 쓰기 어렵다. 묶지 않은 24코어에선 쓰기가 99% RUNNABLE, `shmLock` 대기 0.3%.
- 바쁜 스레드 9개가 CPU 4개를 나누면 한 스레드 몫은 ~44% — 쓰기는 그만큼 받는다. 처리량은 트랜잭션당 CPU 가 가른다.
  네이티브 비교 (Python sqlite3 3.40.1, 프로세스 9개를 CPU 4개에 고정): 쓰기 혼자 ~52k tx/s, 읽기 8 과 함께 ~10k tx/s.
- §53 전에 쓰기가 빨랐던 건 읽기가 페이지 캐시 락에서 자주 멈춰 CPU 를 덜 썼기 때문 — §53 뒤엔 읽기가 제 몫을 다 쓴다 (읽기 2배).
- 그러므로 손댈 곳은 쓰기 트랜잭션 하나의 CPU. `shmLock` 무잠금화는 근거가 없어 보류.

**쓰기 혼자의 CPU** (`WriterProfileBenchTest`, JFR 1ms, PER_CONNECTION, 자동 커밋 INSERT): 26~27k tx/s, 트랜잭션당 CPU ~34µs.
wasm 코드 43% (VDBE 로 보이는 `func_201` 21%, 벤치의 `printf` 패딩 `sqlite3_str_vappendf` 11%), 파일 I/O 30% (`write0` 25%·`seek0` 4%),
linear memory 19% (`PagedMemory` 페이지 표 — §31 구조 비용), fsync 6% (체크포인트). wasm 은 §50 에서 name 섹션을 지워
내부 함수 이름이 없다 — export 표와 본문 크기로 짐작했다 (`func_N` = import 80개를 포함한 함수 인덱스).

**WAL 프레임 쓰기 합치기 (`HostFiles.write`) — 시도 후 되돌림.** 17cd950 에 넣었다가 SQLite 의 "페이지 먼저, 헤더 나중" 쓰기 순서를
어기는 것이라 본선에서 뺐다. 코드·테스트(`WalFrameWriteTest`)는 `wal-frame-combine` 브랜치(17cd950)에 그대로 있다.
`native-locking` 의 `HostFiles` 는 4a388ad 와 같다 (쓰기마다 seek+write). 아래는 그 시도의 기록.
- SQLite 3.55 `walWriteOneFrame` 은 프레임마다 페이지(szPage)를 먼저, 그 바로 앞 24바이트에 헤더를 나중에 쓴다. 우리 쓰기는
  `RandomAccessFile` seek+write (인터럽트 무관이 필요해 위치 지정 `FileChannel` 을 못 쓴다) 라 프레임 하나에 시스템 호출 4번.
- `-wal` 파일의 512..65536 바이트 쓰기는 바로 쓰지 않고 `Entry` 에 복사해 들고 있다가, 다음 쓰기가 그 앞 24바이트(헤더)면
  [헤더|페이지] 를 한 번에 쓴다 → 2번. 그 밖의 쓰기·읽기·크기·자르기·sync·닫기는 들고 있던 것을 **먼저** 써서 순서를 지킨다.
  들고 있는 건 한 프레임의 두 쓰기 사이뿐 — 커밋 프레임도 `walFrames` 가 끝나기 전에 합쳐 쓰므로 wal-index 갱신·락 해제 전에 파일에 있다.
  다른 커넥션(JVM 안)은 `HostFiles.read` 를 지나므로 먼저 써진 것을 본다. JvmPageCache 는 쓰기 때 그 범위를 이미 무효화한다.
- **대가 (알고 받아들인 것)**: SQLite 가 페이지를 먼저 쓰는 건 "프로세스가 죽을 때" 헤더만 있고 페이지가 옛것인 프레임을
  체크섬에만 기대어 거르지 않으려는 것 (소스 주석). 합친 쓰기는 시스템 호출 하나라, 그 순서 보장이 "쓰기 한 번이 도중에 끊기는 경우"
  로 좁아질 뿐 사라지지는 않는다 — 그때는 SQLite 가 전원 손실에 대해 이미 받아들이는 수준(체크섬)으로 돌아간다. 파일 형식은 그대로.
- 측정 (`WriterProfileBenchTest`, 같은 때 번갈아 2회씩): 트랜잭션당 CPU 34.2·34.1µs → **30.9·30.0µs (~-11%)**, 파일 I/O 비중
  28~29% → 20~23%. 처리량은 fsync 편차로 흔들려(22~30k) 비교에 쓰지 않았다.
- 테스트: `WalFrameWriteTest` — 합쳐 쓰기, 들고 있는 동안 읽기·크기·sync·다른 쓰기·같은 자리 덮어쓰기·자르기 전에 먼저 쓰기,
  닫을 때 쓰기, WAL 이 아닌 파일은 안 들기.
- 다른 길 (안 함): `RandomAccessFile.write(byte[],off,len)` 의 `off` 는 배열 안 위치라 seek 는 그대로 필요하고, 위치 지정 쓰기(pwrite)는
  `FileChannel.write(ByteBuffer, long)` 뿐인데 인터럽트에 채널이 닫힌다. `-wal` 전용 채널 + 인터럽트 때 다시 열고 재시도는 락 면에서는
  안전하나 (SQLite 는 `-wal` 에 락을 걸지 않는다) 기대 이득이 `seek0` 몫 ~4% 라 보류. WAL 쓰기 순서(X+24 → X → X+4144)가
  이어지지 않아 seek 건너뛰기도 안 된다.

## §59. endive 함수 쪼개기 — VDBE 실행기가 그동안 인터프리터로만 돌았다 (2026-12-22, Windows)

**원인.** HotSpot 은 바이트코드 8000바이트를 넘는 메서드를 JIT 하지 않는다 (`-XX:+DontCompileHugeMethods` 기본값). 생성된 메서드 29개가
8000 이상이었고, 그중 `func_201`(VDBE 실행기로 짐작)이 ~63KB, `func_137`(`sqlite3_str_vappendf`)이 ~16KB. JFR 프레임 종류로 보면 쓰기 표본의
35% 가 인터프리터였다. AOT 가 바이트코드를 만들었다고 해서 기계어로 도는 것은 아니었다.

**고침** (`build.gradle.kts`, `GenerateEndiveModules`)
- `Config.withMethodSplitting(true)` (endive 1.3.1, 기본 꺼짐): 큰 함수를 `chunkK_func_N` 여러 개로 나눈다. wasm 은 그대로다.
- endive 는 조각 크기를 어림해서 자른다. 기본 목표 8000 이면 조각 3개가 한도를 넘고, 하필 가장 뜨거운 `chunk1_func_201` 이 8480 이라
  여전히 인터프리터로 돈다 (표본의 17%). 목표를 **6600** 으로 낮추면 (`endive.hugeMethodLimit`) 넘는 메서드가 0개.
- 생성 뒤 실제 `code_length` 를 읽어 8000 을 넘는 메서드가 있으면 경고한다. `endive.hugeMethodLimit` 은 Compiler 클래스가 로드될 때 한 번만
  읽으므로, 값을 바꿔 비교할 때는 `./gradlew --stop` 을 먼저 한다.
- 비교용 스위치: `-Psqlol.methodSplitting=false`, `-Psqlol.splitLimit=N`.

**측정** (번갈아 2회, JDK 25, 24코어; 쓰기 혼자는 `WriterProfileBenchTest`, 나머지는 `MemoryModeBenchTest` PER_CONNECTION)

| | 끔 | 8000 | 7200 | **6600** |
|---|---|---|---|---|
| 쓰기 혼자 CPU/tx | 34.4 · 34.5µs | 26.2 · 25.9 | 19.7 · 19.5 | **19.7 · 20.0** |
| 쓰기 혼자 tx/s | 26.4k · 27.0k | 34.2k · 34.6k | 45.0k · 44.5k | **44.3k · 44.0k** |
| 인터프리터 몫 | 35% | 17% | 0% | **0%** |
| 점 조회 | 11.8 · 11.7µs | 11.3 · 11.3 | 7.5 · 7.9 | **7.3 · 7.1** |
| 20만 행 정렬 | 1359 · 1352ms | 1044 · 1045 | 374 · 361 | **364 · 369** |

- 섞인 부하의 읽기는 1.5~2배쯤 (1w+8r: 306k·281k → 578k·487k q/s). 그 부하의 **쓰기는 빨라지지 않았다** (6.4k·5.5k → 4.4k·5.6k tx/s) — 편차가 커서 줄었다고도 단정 못 한다.
- 이제 쓰기 CPU 는 파일 I/O 가 절반이다 (`write0` ~41%, `seek0` ~7%). §58 의 비중(I/O 30%, seek 4%)은 쪼개기 전 값.
- Linux 와 JDK 21 의 성능은 아직 재지 않았다.
- **seek 는 그대로 둔다** (§58 의 `FileChannel` 안 정정): 프레임 순서(4096 → 24)로 쓰는 작은 벤치에서 Windows 의 `FileChannel` 위치 지정 쓰기는
  seek+write 보다 ~15% **느리다** (JBR 25: 6.4 대 5.5µs/프레임, OpenJDK 26·GraalVM 25·Corretto 21 도 같은 방향). seek 를 아예 없앤
  하한도 ~0.6µs/프레임이라 얻을 것이 트랜잭션의 3~4%. 참고: JBR 의 `RandomAccessFile` 은 속이 `FileChannel` 이지만 인터럽트 상태에서도 닫히지 않는다 (확인함).

## §60. WAL 체크섬 빠른 경로 (되돌림 — `wal-checksum-fastpath` 브랜치로 분리) (2026-12-22, Windows)

**시도 후 되돌림.** cec03e9 에 넣었다가 본선에서 뺐다. 결과는 SQLite 와 같지만, 생성된 바이트코드에서 함수를 지문으로 찾아 코드를 끼우는 방식이라
SQLite·wasi-sdk·endive 를 올릴 때마다 지문을 사람이 확인해야 하고, 처리량(tx/s) 이득은 fsync 편차에 묻혀 확인하지 못했다.
코드와 테스트(`WalChecksumTest`)는 `wal-checksum-fastpath` 브랜치(c5bc554)에 있다. 아래는 그 시도의 기록.

§59 뒤 쓰기 표본의 ~17% 가 `walChecksumBytes`(`func_887` 3% + 거기서 부르는 `PagedMemory.readInt` 13~14%)였다. 4KB 페이지를 int 1024개로 읽으며
int 마다 페이지 조회와 경계 검사를 한다.

- **고침**: `WalChecksum.tryRun` — 페이지를 한 번만 찾고 8바이트씩 읽어 같은 식을 계산한다. 빌드(`patchWalChecksum`)가 생성된 `walChecksumBytes` 맨 앞에
  `if (tryRun(...)) return;` 을 끼운다. SQLite C 코드와 wasm 은 그대로이고 **계산 결과·파일 형식·쓰기 순서도 그대로다.** 바이트 순서가 다르거나,
  64바이트보다 작거나, 64KiB 페이지를 걸치거나, 메모리가 `PagedMemory` 가 아니면 원래 코드가 돈다.
- **찾는 법**: wasm 에 이름이 없어(§50) 생성 명령열의 SHA-256 으로 찾는다. 본문이 한 명령이라도 다르면 건드리지 않고 경고한다 (느릴 뿐 결과는 같다).
  SQLite·wasi-sdk·endive 를 올린 뒤 경고가 나거나 `WalChecksumTest` 가 실패하면, 찍힌 후보가 `walChecksumBytes` 인지 확인하고 `WAL_CHECKSUM_SHA256` 을 갱신한다.
- **측정** (`WriterProfileBenchTest`, 번갈아 3회): 트랜잭션당 CPU 19.7·19.3·19.3µs → **17.3·17.3·17.2µs (~-11%)**. 체크섬은 표본의 ~2%(`Page.walSum`)로 줄었다.
  처리량은 fsync 편차에 묻혀 (44.2~45.4k → 43.8~48.8k tx/s) 늘었다고 단정하지 못한다.
- 테스트: `WalChecksumTest` — 끼워졌는지, 페이지 종류 3가지에서 **원래 wasm 본문**과 메모리 전체가 같은지(무작위 2000회씩), 거절할 때 아무것도 안 쓰는지.

## §61. 커넥션 뮤텍스 끔 (`SQLITE_OPEN_NOMUTEX`) + 네이티브 비교 + 읽기 프로파일 (2026-12-22, Windows)

**네이티브와 비교** — 같은 3.55.0 아말감·같은 기능 옵션을 gcc 13.2 `-O2` 로 컴파일한 C 벤치. 단일 스레드 CPU 시간, WAL, synchronous=NORMAL.
"전/후" 는 아래 뮤텍스 변경의 전/후 (번갈아 2회 평균), `ReaderProfileBenchTest`·`WriterProfileBenchTest`.

| | 네이티브 | sqlol 전 | sqlol 후 | 후/네이티브 |
|---|---|---|---|---|
| 점 조회 (prepared) | 6.1µs | 4.97µs | **4.50µs** | 0.7배 |
| 텍스트 인덱스 조회 | 9.6µs | 8.44µs | **7.84µs** | 0.8배 |
| INSERT 자동 커밋 | 13.0µs | 17.2µs | **16.2µs** | 1.2배 |
| 행 200개 × 4열 | 51.6µs | 444µs | **276µs** | 5.3배 |
| 20만 행 sum | 14.6ms | 74ms | 74ms | 5배 |
| 20만 행 정렬 | 42.4ms | 414ms | 420ms | 10배 |

INSERT 의 전/후 값은 WAL 체크섬 빠른 경로(§60)가 있을 때 잰 것. 그것을 되돌린 뒤 다시 재니 20.2·19.8·19.5µs (네이티브의 1.5배) —
이때 디스크 대기가 길어 (CPU 56~89%) 같은 때 번갈아 잰 비교는 아니다.

점 조회가 네이티브보다 빠른 건 코드가 빨라서가 아니라 OS 호출이 적어서로 보인다 (기본 JVM 락, 캐시 미스를 `JvmPageCache` 가 받음). NATIVE 락에선 줄어들 것 — 재지 않았다.

**커넥션 뮤텍스.** 행 가져오기 프로파일의 상위 `func_2905`/`func_2907` 은 libc 의 `pthread_mutex_lock`/`unlock` 이었다. serialized 모드의 SQLite 는
`sqlite3_column_*` 마다 커넥션 뮤텍스를 잡고 푸는데, 우리는 커넥션마다 `SqliteWorker.run` 의 `ReentrantLock` 으로 이미 직렬화한다.
- **고침**: `Session` 이 커넥션을 `SQLITE_OPEN_NOMUTEX` 로 연다 (SQLite 가 지원하는 multi-thread 모드). 코어 뮤텍스(malloc·페이지 캐시·정렬 스레드)는 그대로.
- **조건**: 한 커넥션을 두 스레드가 동시에 쓰지 않을 것. 점검한 것 — `s.x`/`s.db` 를 쓰는 코드는 전부 `run`/`submit` 안, 콜백(UDF·훅·가상 테이블)은 락을 쥔
  그 스레드, 백업의 파일 쪽 db 는 같은 `submit` 안에서만, 닫기는 락 아래. 락 밖은 `interruptDb` 하나이고 `sqlite3_interrupt` 는 뮤텍스 없이 플래그만 쓴다.
  애초에 인스턴스의 `__stack_pointer` 가 하나라 같은 인스턴스 동시 진입은 뮤텍스가 있어도 안전하지 않았다.
- 테스트: `ConnectionSharingTest` — 한 커넥션을 스레드 8개가 읽고 쓰는 동안 다른 스레드가 cancel, 끝나고 값·`integrity_check` 확인 (두 메모리 모드).

**해 보고 버린 것 — VDBE 조각 구성** (§59 의 조각 사이 이동을 줄이려고)
- 안 쪼개고 `-XX:-DontCompileHugeMethods`: `func_201` 이 그래도 대부분 인터프리터로 돈다 (스캔 표본의 87%) → 스캔 401ms, 정렬 1621ms. 노드 한도를 늘려도 같다.
- 조각 20000·40000 + 같은 옵션: 스캔 298·88ms. 조각 5000·3500·2500: 70~74ms 로 6600 과 편차 안. → **6600 유지**.
- **정렬 비교 빠른 경로** (커밋 안 함): 정렬 표본의 26% 인 `func_993` = `vdbeSorterCompareInt`. §60 과 같은 방법으로 정수를 8바이트 읽기 한 번으로 비교하게 했더니
  20만 행 정렬 399~423ms → 386ms (~-7%, 1회). 첫 키가 정수인 정렬에만 듣고 구조체 오프셋에 의존해 버렸다. 정렬·스캔의 비용은 함수 하나가 아니라
  VDBE 조각 사이 이동과 linear memory 접근에 퍼져 있는 것으로 보인다.

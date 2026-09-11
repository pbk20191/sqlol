# JVM SQLite (WASM + Chicory) 빌드 노트

순수 JVM에서 동작하는 전체 기능 SQLite. 네이티브 코드/JNI 없음.
파이프라인: **SQLite(C) → wasm32-wasi(.wasm) → Chicory AOT(JVM 바이트코드) → Kotlin C API 래퍼**

> **상태 스냅샷 — 2026-09-08 갱신 (2026-06-12 통합 + §14 dylink 트랙; 이어서 작업 시 이 블록 → 필요 시 § 상세 순)**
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
> L0   sqlite3-jvmvfs.wasm = sqlite 3.53.4(THREADSAFE=1) + **jvm_wasi_sqlite_extension.c** (§14 —
>      표준 `sqlite3_<name>_init` 진입점의 VFS 확장; helpers.c 는 제거된 채 유지 —
>      keep-alive 는 `-u,pthread_detach`, 콜백 13종은 CallbackShim 합성 shim)
>      — **--export-all + --growable-table + -u,pthread_detach 유지 필수**, **wasi-sdk-34**, 자기재현 md5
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
> 7. wasm 재빌드 시 --export-all + --growable-table + **-u,pthread_detach** + 동일 링크 플래그
>    (§2 build.sh 에 코드화). `-u` 가 빠지면 링커가 pthread_detach 를 GC 해 §9 워커 종료가 깨진다.
> 8. (§14) dylink 확장 인스턴스는 **child 당 1개 + 그 child 의 __stack_pointer 바인딩**. 단일 Instance
>    를 여러 스레드에서 동시 호출하는 것 자체가 안전하지 않다 (파손은 타이밍 의존 — 통과 ≠ 안전).
> 9. (§14) 확장 로더는 pthread 부트스트랩 **이후**에 붙는다 (그 전엔 child SP 초기값이 전부 동일).
>
> **함정 7종 (각 § 상세 — 1~4 근원 수술 완료; 5 는 endive 1.1.0 이 해소, 6 은 툴체인 고정으로 소멸, 7 은 로더 요구사항):**
> - 함정 1 (§7): chicory-wasi fd table thread-unsafe → 공유 WASI 1 + synchronized/RW-락.
> - 함정 2 (§8): 단일 워드 양방향 futex 신호 = wakeup 도둑질 → (현재는 모델 자체가 소멸).
> - 함정 3 (§9.1): ByteBufferMemory 벌크의 position 레이스 → StatelessBulkMemory (Chicory 이슈 후보).
> - 함정 4 (§11.3): libc/sqlite malloc 혼합 → 힙 오염 (진단법: jcmd VT 덤프 — **AOT 메서드 이름에 wasm 함수명이 붙어 있어** 역해석 불필요, §14 MethodPrefixer).
> - 함정 5 (§14, **해소 — endive 1.1.0**): 1.0.1 은 `call_indirect` 함수 타입을 타입 인덱스 숫자로
>   비교해 모듈 경계를 못 넘었다(같은 시그니처가 main type[1] / 확장 type[5]). 1.1.0 의
>   *Fix CALL_INDIRECT cross-module type index resolution*(#88/#90)으로 해소 — **타입 리맵 리라이터
>   불필요**. 회귀 가드를 "고쳐지면 실패"로 심어둔 덕에 즉시 감지했다.
> - 함정 6 (§14, **채택 툴체인에선 소멸**): sdk33 non-threads 산출물은 data 가 active 라 인스턴스마다
>   재적용되어 확장의 정적 상태를 리셋한다. sdk34 threads-PIC 은 passive + `__wasm_init_memory`
>   once-only 라 재적용 없음(실측) — 그래서 확장 툴체인을 34 로 고정한다.
> - 함정 7 (§14): 예약 영역 **zero-init 누락 = data 초기화 통째 실패**. once-only 플래그가 그 영역에
>   살아 쓰레기 값이 "초기화됨"으로 읽힌다(실측 -1). `mem_size` > data 세그먼트 합(=.bss)도 같은 이유.
>
> **검증 그물:** :modules:sqlite **87** (스킵 7 = @Disabled 스파이크 5 + 성능 벤치 2; 크래시 복구 4종 +
> dylink 스파이크·로더 18 + GOT 해소 + 파싱 fallback 2 + 공유테이블 결정실험 2 + VFS ABI·확장 진입점 3 포함)
> + :modules:sqlite-jdbc **464**
> (스킵 23 = 업스트림 자체 + 저널 시맨틱 2 — 상시 WAL 에선 우리가 정답). JDBC 코퍼스 = xerial 무수정.
> 빌드: `WASI_SDK=… ./wasm-lib/build.sh` → out/*.wasm 을 chicory-aot/ 복사 → gradle 이 AOT 재생성.
>
> **성능:** 네이티브 표면 부하(1200w+3200r) 0.26s (~22배 — synchronous=NORMAL + stmt LRU).
> JDBC fine-grained 핫루프는 park-carrier 로 3.4× (마샬링 제거). 지배 비용 = wasm 실행.
> SQLITE_DEFAULT_MEMSTATUS=0 (2026-06-12): mem0 static mutex 를 malloc/free 핫패스에서 제거 —
> 단일 워커 INSERT -6%, 동시 GROUP/ORDER 읽기 -4% (작지만 무손실; 지배 비용이 wasm 실행임을 재확인).
>
> **기각/보류 (재논의 방지):** `ImportValues` 공유 기각(§14 — 복사는 실재하나 배열 5개/인스턴스화 1회),
unix-excl 대체 기각(WASI 에 파일락 시스콜 없음 — os_jvm 이 그 대체물),
> poll_oneoff 락 면제 기각(이득 0),
> **CM/WASI p2·p3 보류 (2026-09-03 근거 갱신 — 종전 "스레드 없음"은 부정확했다)**: 컴포넌트 모델의
> 협력적 스레딩(🧵; wasi-sdk 34 의 `experimental-coop-threads` 사이스루트, Wasmtime
> `-W component-model-threading`)은 **concurrency 이지 parallelism 이 아니다.** 명세가 명시한다 —
> *"cooperative threads do not allow a single component instance to increase its internal parallelism"*
> (component-model `design/mvp/Concurrency.md`). 우리 헤드라인이 **병렬** WAL(reader N 동시 + writer 1)
> 이라 채택 = 다운그레이드. 게다가 컴포넌트는 linear memory 를 공유하지 않아 sqlite 확장(raw 포인터·
> 함수 포인터 공유)과 애초에 안 맞는다(§14). **지켜볼 것은 CM threading 이 아니라 core
> `shared-everything-threads` 제안** — 그게 현재 wasi-threads/p1 + shared memory 의 정통 후계다.
> 자료: `docs/CoopThreading.md`(wasi-sdk 문서 사본), `roastedroot/endive-cm`(endive 의 CM 지원, 초기
> 단계 — instantiation phase 05 / WASI p2 phase 06, p3·CM threading 미착수). 부수: 함정 5(교차 모듈
> `call_indirect`)는 CM 의 core module 합성에서도 터질 문제라 그쪽에 이슈를 제기할 가치가 있다
> (roastedroot = sqlite4j 조직이므로 §10 ④ 기여 창구와 동일).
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
> lib.malloc+FREEONCLOSE 패턴) ⑤ SqliteWal 빌림 API 공개 / mainLock 도메인 재검토.
> **⑥ dylink 확장 로더 (§14, **동결** 2026-09-08 — 명세 구현 완료, 재개 조건 = wasi-libc PIC threads)**: 타당성 실증 완료(end-to-end 그린) + `--growable-table`
> 재빌드 반영 ✓. data 세그먼트 재적용 확인 **완료 ✓**(함정 6). 남은 순서 = ⓐ wasm 리라이터
> = **없다.** ~~공유메모리 import 패치~~·~~data 섹션 제거 변종(함정 6)~~은 확장 툴체인을 sdk 34
> threads-PIC 으로 확정하며, ~~타입 섹션 리맵(함정 5)~~은 endive 1.1.0 이 해소했다 — **신규 wasm
> 리라이터 부품이 0개**다. 남은 것은 순수 로더 로직: 예약 영역 **zero-init**(함정 7) + 정렬 +
> `withStart(true)` + **child 팬아웃**(불변식 8·9, §9 spawn 경로 배선).
> → ⓑ child 팬아웃을 §9 spawn 경로에 배선 → ⓒ sqlite-vec 실물. endive 업스트림 이슈(함정 5)는 별건으로 제기하되 **의존하지 않는다.**
> 참고: os_jvm/helpers 를 dylink 로 빼는 것은 **이 트랙의 payload 가 아니다** — VFS 는 핫패스이고,
> 그쪽 목표(순정·경계 위생)는 "C 글루 제거 → Kotlin VFS/콜백"이 더 직접적이다 (별도 검토 대상).
>
> **역사적 § 포인터:** §14 dylink 확장 스파이크(최신) / §9 부트스트랩 원리 / §9.1 시간순 증거 로그(클로저→바인딩→ResultSet→detached→
> ScopedValue) / **§9.2 park-carrier(현행 모델)** / §10 생태계(sqlite4j·redline·ZeroFs) / §11 JDBC 벤더링 /
> §11.1 코퍼스 이식 / §11.2 콜백 / §11.3 backup·serialize + 함정 4.


## 1. 툴체인: wasi-sdk

[wasi-sdk](https://github.com/WebAssembly/wasi-sdk/releases) 다운로드 (현재 기준: `wasi-sdk-34.0-arm64-macos`).

macOS는 다운로드 바이너리에 quarantine이 붙어 clang이 안 뜨므로 제거:
```bash
xattr -dr com.apple.quarantine /path/to/wasi-sdk-34.0-arm64-macos
```

## 2. SQLite → wasm 빌드 (아말감 — autoconf/configure 불필요)

**[2026-06-11 전환]** 소스는 공식 아말감 배포본(`sqlite-amalgamation/`: sqlite3.c/h/ext.h)만 사용한다.
빌드 전체가 `wasm-lib/build.sh` 한 스크립트:

```bash
WASI_SDK=/path/to/wasi-sdk-34+ ./wasm-lib/build.sh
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
-DSQLITE_ENABLE_NULL_TRIM -DSQLITE_ENABLE_PERCENTILE -DSQLITE_ENABLE_MEMORY_MANAGEMENT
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

## §14. dylink 스파이크 — 런타임 로드형 sqlite 확장 (2026-08-31)

**질문**: sqlite-vec 같은 서드파티 확장을 **빌드타임 고정이 아니라 런타임에** 끼울 수 있는가?
(동기: 업스트림 순정 유지 + 교체 가능한 확장점 + 모듈 경계 위생 — 빌드 속도가 아님)
**답**: 가능. `SELECT length(vecish('abc'))` = 128 로 end-to-end 실증 — 런타임에 로드한 별도 wasm 안의
C 함수를 sqlite 가 공유 테이블 `call_indirect` 로 호출했다. (`DylinkProbeSpikeTest`, 8 테스트)

### 빌드 레시피 (확장 쪽) — **툴체인 = wasi-sdk 34** (main 도 2026-09-07 부터 34)

```bash
# 확장 전용 툴체인은 wasi-sdk 34. main(sqlite3-jvmvfs.wasm) 은 33 빌드 그대로 둔다 —
# 확장과 main 은 env.sqlite3_*/memory/table 로만 만나므로 툴체인이 같을 필요가 없다(실측).
$SDK34/bin/clang --target=wasm32-wasip1-threads -pthread -O2 -fPIC -shared \
      -Wl,--unresolved-symbols=import-dynamic -o ext.wasm ext.c -I<amalg>
```

> ⚠️ **정정 (2026-09-08)** — 아래 표의 "sdk34 threads = ✅" 는 **libc 를 쓰지 않는 확장에 한한다.**
> 실물 확장(sqlite-vec v0.1.9)으로 재보니 sdk34 의 `wasm32-wasip1-threads` **`libc.a` 자체가 `-fPIC`
> 로 빌드돼 있지 않다** — `strtod`→`floatscan`, `strtol`→`intscan`, `bsearch`→`qsort_nr`, `assert`,
> `__init_tls`, `__lock`, `preopens` 전부 `R_WASM_MEMORY_ADDR_* cannot be used against symbol ...;
> recompile with -fPIC`. 우리 fixture 들이 libc 를 한 줄도 안 건드려서 여태 드러나지 않았다.
> 실물 확장의 실측 결과와 남은 블로커는 §14 "실물 확장 프로브" 참조.

**왜 34 + threads 인가 (2026-09-03 실측)**:

| | sdk 33 | sdk 34 |
|---|---|---|
| `wasip1-threads` + `-fPIC -shared` | ❌ 링크 실패 (`libc.a(__init_tls.c.obj)` 가 PIC 아님) | ✅ 성공 |
| 산출물의 `env.memory` 선언 | non-shared `[1,max]` → **endive 거부** | **shared `[1,65536]`** |
| host 메모리(shared 512/32767)에 붙나 | 패치 필요 | ✅ **패치 없이 붙음** |
| `needed_dynlibs` | `[libc.so]` | **비어 있음** |

마지막 항목이 중요하다: non-threads 산출물이 요구하는 `libc.so`(sdk 34 가 wasip1/p2/p3 용으로 실제
배포)를 **별도 side module 로 로드하면 같은 메모리 위에 힙이 둘이 된다 — 함정 4 의 최악 형태.**
확장의 libc 심볼은 반드시 **main 의 export** 로 해소한다. threads 타깃은 `needed` 가 비어 있어
그 유혹 자체가 없다.

**새 제약**: threads-PIC 산출물은 `__tls_base` 를 **정의된 global(init 0)** 로 갖고 초기화 코드가
없다(`__wasm_init_tls` export 없음). → **확장은 `thread_local` 을 쓰면 안 된다.** 쓰려면 로더가
child 마다 TLS 블록을 잡아 `__tls_base` 를 세팅해야 한다. (sqlite-vec 은 안 씀)

**방향성**: wasi-sdk 는 **21.0 부터** `libc.so` / `libdl.so` 등 공유 빌드를 배포해 왔다
(공식 `tool-conventions/DynamicLinking.md` — 사본 `docs/DynamicLinking.md`; 33 에도 있음을 확인).
33→34 의 차이는 libc.so 유무가 아니라 **threads 타깃의 PIC 지원**이다. 어느 쪽이든 wasi-libc 가
동적 링킹을 실제로 만들고 있다는 뜻이고, 이 트랙이 업스트림과 같은 방향이라는 신호.

**main 도 34 로 올렸다 (2026-09-07, 완료 ✓)** — 함께 아말감도 3.53.1 → **3.53.4**. 재빌드 후
:modules:sqlite 69 / :modules:sqlite-jdbc 464 **실패 0**, 두 번 빌드해 md5 일치(자기재현 유지).
§9 부트스트랩 무손상(`ARG_SENTINEL` 자가검증 포함 통과) — 우려했던 clang 22→23 코드젠 +
wasi-libc 갱신의 `struct pthread`/`start_args` 영향은 없었다. 배포 전 확인한 불변식: 테이블
`min=782, max=없음`(growable 유지) / export 7종(`pthread_detach`·`__indirect_function_table`·
`__stack_pointer`·`install_jvm_vfs`·`xFuncPtr`·`pthread_create`·`malloc`) / 메모리 `shared 512/32768`.
산출물: `sqlite3.wasm` 2188366→2192877, `sqlite3-jvmvfs.wasm` 2256911→2272154.
유일한 실패는 `SqliteTest > 라이브러리 버전` 의 하드코딩 핀(3.53.1→3.53.4 로 갱신 — 아말감이 몰래
바뀌는 걸 잡는 카나리아라 핀 자체는 유지). (34 도 macOS 는 `xattr -dr com.apple.quarantine` 필요 — §1)

> **build.sh 필수 수정 — 타깃 이름**: wasi-sdk 34 는 구 별칭(`wasm32-wasi`, `wasm32-wasi-threads`)의
> **sysroot include 디렉터리를 제거했다**(33 은 구/신 이름 둘 다 있었다). 드라이버는 별칭을 계속
> 받지만 `<stdio.h>` 를 못 찾아 아말감 컴파일이 죽는다. → `wasm32-wasip1[-threads]` 를 쓴다.
> (이전 기록에 "별칭이 34 에서도 유효하니 build.sh 는 그대로 쓸 수 있다"고 적었던 것은 **오류** —
> include 가 없는 파일로 시험해서 놓쳤다.)

> **교훈(과정)**: 이 재빌드에는 **SDK 33→34 와 아말감 3.53.1→3.53.4 두 변화가 함께** 들어갔다.
> 전부 통과했으니 결과적으로 문제없었지만, 깨졌다면 원인을 가리기 어려웠다. 다음에 이런 변경은
> 한 번에 하나씩.

산출물 구조 (실측, wasi-sdk 33 non-threads 기준 — 34 threads 는 위 표 참조):
- `dylink.0` (mem_size / mem_p2align / table_size / table_p2align / needed=[libc.so])
- import: `env.memory`, `env.__indirect_function_table`, `env.__stack_pointer`(스택 쓰는 코드가 있을 때만),
  `env.__memory_base`, `env.__table_base`, 그리고 **`env.<sqlite3_*>` 함수 import** — main 이
  `--export-all` 로 전부 export 하므로 그대로 연결된다 (`__wasi_init_tp` 포함).
- **평범한 확장에는 GOT.mem / GOT.func 이 나오지 않는다.** 함수 포인터는 elem 세그먼트(offset=
  `__table_base`), 정적 데이터는 data 세그먼트(offset=`__memory_base`)로 나오고 **endive 가
  인스턴스화 때 알아서 적용**한다. 다만 **호스트(main)의 심볼 주소를 취하면** 링커가 GOT 을 낸다 —
  `ext_got.wasm` 이 그 자산이다(아래 "GOT 해소"). 로더는 둘 다 처리한다.

### 로더 6단계

① `dylink.0` 파싱 → ② `malloc(mem_size)` = `__memory_base` → ③ 테이블 `grow(table_size)` = `__table_base`
→ ④ base 2개 주입 + SP 바인딩 → ⑤ `env.<sqlite3_*>` import 를 main export 로 연결
→ ⑥ 진입점 호출. 이후 커넥션별 등록은 **`sqlite3_auto_extension`** 이 채널 —
`OMIT_LOAD_EXTENSION=1` 에서도 쓸 수 있다 (sqlite3.c 의 auto-extension 절이 그 `#endif` **바깥**).

### 빌드 변경 — `--growable-table` (필수)

배포 wasm 의 `__indirect_function_table` 이 `min=max=782` 로 고정이라 확장 함수를 넣을 자리가 없었다.
`build.sh` 의 jvmvfs 링크에 **`-Wl,--growable-table`** 추가 → `min=782, max=없음`
(endive `TableLimits` 는 max 없으면 `MAX_TABLE_ENTRIES` 로 잡아 `grow` 허용).
교체 전 **플래그 없이 재빌드해 기존 바이너리와 md5 완전 일치**를 확인했다(툴체인 동일성).
회귀: sqlite 65 / sqlite-jdbc 464, 실패 0 (스킵 6 / 23 — 종전과 동일).

### 신규 불변식 (전부 실측 근거)

8. **확장 인스턴스는 워커(child)마다 1개**, 각자 **그 child 의 `__stack_pointer`** 에 묶는다.
   근거 ⓐ PIC side module 은 자기 스택이 없고 호출자의 SP 를 import 한다 — SP 를 공유하면 스택 오염
   (20만 회 검사 중 20만 회 오염). ⓑ 그 이전에 **endive `Instance` 하나를 여러 스레드에서 동시 호출하는
   것 자체가 안전하지 않다** (`InterpreterMachine` 의 `stack`/`callStack` 이 인스턴스 필드 — 20라운드 중
   20라운드 파손). 주의: ⓑ 는 **타이밍 의존**이라 단발 시도는 조용히 통과할 수 있다(실측) — 통과가
   안전을 뜻하지 않는다.
9. **로더는 pthread 부트스트랩(§9) 이후에 붙는다.** 부트스트랩 전 child 는 SP 초기값이 전부 같다
   (실측 [65536, 65536]) — 인스턴스를 나눠도 SP 를 그 child 것으로 세팅하지 않으면 무의미.

### 함정 5 — endive `call_indirect` 의 교차 모듈 타입 (해소됨: endive 1.1.0, 2026-09-07)

**1.0.1 까지의 문제**: `verifyIndirectCallByTypeIdx`(AOT 의 `Shaded.callIndirect` 도 동일)가 함수 타입을
**타입 인덱스 숫자로** 비교했다. 인덱스는 모듈마다 자기 타입 섹션 기준이라 교차 모듈에선 의미가 없다.

> 실측(1.0.1): `vecish` 는 `(i32,i32,i32)->nil`. **main 에선 type[1], 확장에선 type[5].** 시그니처는
> 완전히 같은데 `indirect call type mismatch` 로 트랩. 타입 순서만 손으로 맞춘 변종은 통과 —
> **다른 문제는 하나도 없었다.**

**해소**: endive **1.1.0** 의 *Fix CALL_INDIRECT cross-module type index resolution* (#88 → #90).
실측(1.1.0): 타입 순서를 맞추지 **않은** 원본 산출물(`ext_stack.wasm`)로 end-to-end SQL 이 그대로 돈다
(`SELECT vecish('abc')` → 128 바이트). (`타입 인덱스가 어긋난 side module 도 교차 호출된다` 가 회귀 감시)

**귀결: 로더의 타입 섹션 리맵 리라이터가 통째로 불필요해졌다.** 함정 5·6·7 을 거쳐 리라이터가 할 일이
3 → 1 → **0** 이 됐다. 남은 것은 순수 로더 로직(zero-init / 정렬 / `withStart(true)` / child 팬아웃)뿐이고
**신규 wasm 리라이터 부품은 없다.** 기각했던 우회(ⓑ 등록 호출 가로채기, ⓒ 타입 리맵)는 모두 불필요.

> 교훈: 이 항목은 "업스트림 수정을 기다리지 말자"고 판단해 우회를 설계했었는데, 회귀 가드를
> **"고쳐지면 실패하도록"** 심어둔 덕에 업스트림 수정을 즉시 감지해 우회를 통째로 버릴 수 있었다.

### 로더 바인딩 = endive `Store` (2026-09-07)

**정정**: 앞서 "endive 에 모듈 간 링크가 없어 host function 브리지를 손수 만들어야 한다"고 적었는데,
`run.endive.runtime.Store` 가 바로 그 링커다. `register(name, instance)` 가 인스턴스의 export 섹션을
훑어 `(name, exportName)` 키로 전부 등록한다. (JVM 경유 자체는 남는다 — `ImportFunction.exportAsImport`
의 핸들이 `(inst, args) -> f.apply(args)` 다. 없어진 건 *우리가 그걸 작성하는 일*이다.)

```kotlin
Store()
  .register("env", target)                                    // 대상 인스턴스의 export 전부 → env.*
  .addMemory(ImportMemory("env", "memory", rt.main.memory()))  // main 은 memory 를 import 하므로 직접
  .addGlobal(                                                  // ⚠️ register **이후에** 덮어쓴다
      ImportGlobal("env", "__memory_base", konst(memoryBase)),
      ImportGlobal("env", "__table_base",  konst(tableBase)),
  )
  .toImportValues()
```

손수 배선보다 **정확한** 이유 4가지:

1. export 타입을 `instance.exportType(name)` 에서 그대로 가져온다 — 타입 섹션 수동 조회 불필요.
2. `exportAsImport` 가 **`sourceInstance`** 를 채운다. 주석 그대로 *"source instance for cross-module
   canonical type matching"* — **1.1.0 의 #90 수정이 쓰는 값**이다. 손수 만든 `HostFunction` 은 이걸
   비워 두므로, 교차 모듈 정합성을 우연에 맡기게 된다.
3. `env.__indirect_function_table` / `env.__stack_pointer` 가 대상 인스턴스의 export 에서 자동으로
   잡힌다 → **child 에 바인딩하면 그 child 의 테이블·SP 가 자동 선택**된다(불변식 8 이 공짜로 지켜진다).
4. **없는 export 는 링크 시점에 크게 실패한다.** 손수 배선은 모듈이 선언한 import 이름을 그대로
   `main.export(name)` 에 매핑했는데, main 에 그 export 가 없으면 **죽은 바인딩**이 되어 호출 시점까지
   숨는다. 실제로 겪었다 ↓

> **`__wasi_init_tp` 사건**: wasi-sdk **34 로 main 을 재빌드하자 `__wasi_init_tp` export 가 사라졌다.**
> sdk33 으로 빌드한 확장은 그걸 import 하므로 이제 붙지 않는다. 손수 배선에서는 `withStart(false)` 라
> 그 함수가 호출되지 않아 **아무 증상이 없었다** — `Store` 로 바꾼 순간 `UnlinkableException` 으로
> 즉시 드러났다. 확장 툴체인을 sdk34 로 고정한 결정이 여기서 한 번 더 정당화된다(sdk34 threads-PIC
> 산출물은 `__wasi_init_tp` 를 import 하지 않는다).

> **함정: `register` 가 base 를 가린다.** main 은 non-PIC 이라 `__memory_base`/`__table_base` 를
> **값 0 으로 export** 한다(실측 0). `register` 가 그걸 먼저 store 에 넣으므로, 우리가 할당한 base 로
> **반드시 뒤에서 덮어써야** 한다. `addGlobal` 은 `put` 이라 나중 값이 이긴다.

### 참조 타입(`externref`/`funcref`)·파서 API 재검토 (2026-09-08)

**질문**: shim 을 만들고 보니 `applyWithRefs` / `externref` / `funcref` / `withCustomParsers` /
`ParserListener` 를 응용할 여지가 있는가? (제안: 사용자)

**참조 타입 — sqlite 를 향한 경로**(2026-09-08 정정: "여지가 없다"가 아니라 **"테이블을 공유하면
가능하나 이득이 작다"** — 아래 externref 절 참조). 아래 3개는 여전히 사실이다:
1. 참조 타입은 **linear memory 에 저장할 수 없다**(아래 절의 실측 3종). 그런데 sqlite 가 우리에게
   되돌려 주는 모든 식별자(`pApp`, `sqlite3_module`/`sqlite3_io_methods` 의 함수 포인터)는 linear
   memory 의 i32 다.
2. sqlite 가 `call_indirect` 하는 `__indirect_function_table` 은 **`funcref`** 이고, endive 는 funcref 를
   object-ref 로 취급하지 **않는다** — `ValType` 주석 그대로 *"GC refs AND externref, but **NOT
   funcref** (which stays as int for call_indirect dispatch)"*. 그래서 JVM 객체를 함수 포인터 자리에
   넣을 수 없고 **(import 인덱스, 인스턴스) 쌍이 유일한 경로**다 = shim 이 필요한 이유.
   - ⚠️ **조용한 함정**: funcref 테이블에 `setObjRef` 를 부르면 오류가 아니다 —
     `objRefs` 가 null 이라 참조는 버려지고 `refs[index] = 0`(= **함수 인덱스 0**)이 들어간다.
     §9 가 child 테이블 slot 0 을 부트스트랩 트램펄린으로 쓰므로, 잘못 쓰면 sqlite 콜백이 pthread
     부트스트랩 디스패처로 흘러간다. funcref 슬롯에는 **반드시 `setRef`** 를 쓴다.
3. `WasmFunctionHandle.applyWithRefs` 는 wasm 시그니처에 ref 타입 파라미터/반환이 있을 때만
   관여한다. sqlite 콜백 시그니처는 전부 i32/i64 고정이다.

→ 여지가 있는 곳은 **sqlite 의 C 구조체를 거치지 않는** JVM↔wasm 통로뿐이다(현재 없음). 나중에
"확장이 Kotlin 서비스를 직접 호출" 류를 만들면 그때는 i32 핸들 레지스트리 대신 externref +
`applyWithRefs` 가 맞다.

**파서 API — 여기는 실익이 있었다(적용함).** `dylink.0` 를 손수 파싱하며 매직/섹션 헤더를 직접
걸어갔고 바이너리를 두 번 훑었다. 그런데 endive 파서는 **커스텀 파서를 등록하지 않은 이름을
`UnknownCustomSection` 으로 보존**한다(`Parser.parseCustomSection` 의 기본 분기). 그래서
`WasmModule.customSection("dylink.0")` 으로 **페이로드만** 받아 서브섹션 리더만 남겼다 —
파싱 1회, 프레이밍 코드 제거. `Parser.builder().withCustomParsers(...)` 로 전용 `CustomSection`
타입을 만들 수도 있으나 **`CustomSection` 생성자가 package-private 이라 외부 상속이 불가**하므로
**전용 `CustomSection` 타입 — 가능하고, 채택했다(제안: 사용자).** 처음엔 "`CustomSection` 생성자가
package-private 이라 외부 상속 불가"로 판단했으나 **틀렸다**: 같은 패키지에 두면 Kotlin 도 Java
package-private 생성자를 호출할 수 있다(프로젝트 밖 standalone `kotlinc` 로 실측 —
`class DylinkSectionProbe : CustomSection()` 컴파일 성공). 그래서
`run/endive/wasm/types/DylinkSection.kt` 를 두고 `Parser.builder().withCustomParsers(...)` 로
등록한다 — 파서가 **파싱된 채로** 모듈에 담아 주므로 나중에 `bytes()`(방어적 복사)를 다시 뜯지 않는다.
- ⚠️ **`withCustomParsers` 는 맵을 교체한다.** 기본 맵의 `"name"` 파서를 같이 넣지 않으면 name 섹션이
  `UnknownCustomSection` 으로 떨어져 `module.nameSection()` 이 깨진다.
- ⚠️ **트레이드오프(알고 택함)**: 우리 jar 가 `run.endive.wasm.types` 에 클래스를 실으므로 endive 의
  wasm jar 와 **split package** 다. 클래스패스에선 무해하지만 **JPMS 모듈 경로에선 불법**이다.
  이 모듈은 `module-info.java` 가 없지만, 소비자가 두 jar 를 모듈 경로에 올리면 깨진다.
- ✅ **그 fallback 을 실제로 배선했다** (제안: 사용자). 말로만 적어 두면 그날 터진다. 구체적으로 위험한
  배치는 **endive 가 module path, 우리 jar 가 classpath** 인 경우다 — `run.endive.wasm.types` 의
  소유권이 named module 로 가고 unnamed module 쪽 동명 패키지 클래스는 **무시**되어
  `NoClassDefFoundError` 가 난다. 그래서:
  - `PARSER` 를 `runCatching` 으로 감싸 실패하면 **기본 파서**로 물러난다.
  - `from()` 은 `DylinkSection` / `UnknownCustomSection` 양쪽을 읽는다. ⚠️ `is DylinkSection`
    **자체가 클래스를 로드**하므로 그 검사에 닿기 전에 `TYPED_AVAILABLE` 로 한 번만 확인하고,
    섹션 이름도 `DylinkInfo.SECTION_NAME` 으로 따로 선언한다(이름 하나 때문에 로드하면 안 되니까).
  - fallback 의 `UnknownCustomSection.bytes()` 는 **`clone()` 을 건다**(바이트코드 실측:
    `getfield bytes:[B` → `invokevirtual "[B".clone`). 읽기만 하므로 `LookupUnsafe` 로 필드를
    **그대로 공유**한다(제안: 사용자). 신뢰 lookup 이 없으면 복사하는 `bytes()` 로 다시 물러난다 —
    정확성은 같고 복사 한 번이 붙을 뿐이다. 진단은 `DylinkInfo.parseStrategy`
    (`typed` / `unknown+share` / `unknown+copy`).
  - `DylinkParseFallbackTest` 가 **네 자산 전부에서 두 경로의 `DylinkInfo` 가 같음**과 필드 공유를
    실측한다. 이 등가성이 깨지면 fallback 은 있으나 마나다.

**`LookupUnsafe` — 개방성은 전역 사실이 아니라 *대상*의 성질이다** (지적: 사용자). 종전 구현은 init 에서
`privateLookupIn(Thread.class, ...)` 로 **한 번 프로브해 캐시**했다. 이건 틀린 질문이었다:
`java.lang` 은 `java.base` 소속이라 `--add-opens` 없이는 누구에게도 안 열린다. 그래서 스펙 정상 경로가
"사용 불가"로 기록되고, **잘 닿을 수 있는 대상까지 전부** `sun.misc.Unsafe` 다리로 떨어졌다.

실측으로 갈린다 — endive 는 classpath, 즉 **unnamed module** 이고 우리도 거기 있다:
```
privateLookupIn(endive)    OK, getter=MethodHandle(UnknownCustomSection)byte[]
privateLookupIn(java.lang) FAIL: module java.base does not open java.lang to unnamed module
```
unnamed module 은 모두에게 열려 있으므로 **플래그 0개로 성공**한다. 반면 Unsafe 다리는 우리 타깃
JVM(JEP 491, JDK 24+)에서 공짜가 아니다 — 27-ea 실측:
```
WARNING: A terminally deprecated method in sun.misc.Unsafe has been called
WARNING: sun.misc.Unsafe::staticFieldBase has been called by ...
```
즉 **필요 없는 권한을 요구하다가 필요 없는 경고까지 매번 찍고 있었다.** 고침:
- 전역 프로브 제거. `lookupIn(target)` 이 **대상별로** `privateLookupIn(target, lookup())` 를 먼저 시도한다
  (이 lookup 은 `Lookup.in` 이 PRIVATE 을 떨어뜨리므로 캐시·텔레포트가 불가능하다 — 원래도 대상별이었다).
- Unsafe 다리는 **lazy**. 닫힌 대상을 만나기 전까지는 `Unsafe` 를 건드리지도 않는다.
- `strategy`/`isSupported` 를 `strategyFor(target)`/`isSupported(target)` 로 바꿨다 — 전역 boolean 은
  이제 의미가 틀린 답을 준다.
- 테스트가 `strategyFor(UnknownCustomSection) == "opened"` 를 못 박는다. 이게 뒤집히면 stderr 에
  terminal-deprecation 경고가 나가기 시작한다는 뜻이라 조용히 넘어가면 안 된다.

**`ImportValues` 공유는 기각한다** (제기·자진 철회: 사용자 — 실측으로 확인). `Store.toImportValues()` 는
`LinkedHashMap.values()` 로 **매번 새 배열 5개**를 만든다 — 복사 자체는 실재한다. 그런데:
- `ImportFunction`/`ImportMemory` **객체는 이미 공유**된다. 새로 생기는 건 배열뿐이고 main 의 import 는
  54개다(실측: func 53 + memory 1). 즉 참조 54개, ~500B.
- 호출 빈도가 **`hostStore` 생성 후 main 1회 + child 생성마다 1회**뿐이다. `hostStore` 는 그 뒤로 자라지
  않는다 — 확장은 바인딩마다 **자기 Store** 를 만든다. 그 한 번에 딸린 작업이 2.2MB 모듈 인스턴스화다.
- ⚠️ "Store 로 전파하면 복사가 없어진다"는 것은 사실이 아니다 — `Store.instantiate` 는 **내부에서
  `toImportValues()` 를 그대로 호출**한다(바이트코드 실측). 복사는 사라지지 않고 자리만 옮긴다.

바로 위 `bytes()` 건과 갈리는 지점: 그쪽은 **페이로드를 통째로** 복사하고 제거 수단이 이미 있었다.

**`ParserListener` — 처음엔 "이득 없음"으로 잘랐으나 틀렸다(제안: 사용자).** 두 모드가 다르다:
- `parse(in, listener)` — **디코딩된** `Section` 을 **파일 순서대로** 흘려준다(모듈은 안 만든다).
- `parseWithoutDecoding(in, listener)` — **`RawSection(id, bytes)`** 만, 디코딩 없이. 즉 **섹션 분해기**다
  (`RawSection` 은 공개 생성자 + `contents()`).

여기서 나오는 두 가지 실익:
1. **순서 검사 (적용함)**. 명세는 `dylink.0` 가 **첫 섹션**이어야 한다고 요구하는데
   (*"allows detection of whether a binary is a dynamic library without having to scan the entire
   contents"*), [WasmModule] 은 커스텀 섹션을 **맵**으로 들고 있어 **순서를 알 수 없다**. 리스너만이
   그걸 볼 수 있다. `SideModule.prepare` 가 본 파싱 전에 `parseWithoutDecoding` 으로 이것만 확인한다 —
   확장은 서드파티 바이트라, side module 이 아닌 입력을 **전체 디코딩 전에** 거르는 편이 낫다.
   (커스텀 섹션의 `RawSection.contents()` 는 `name(vec) + payload` 라 이름만 읽으면 된다.)
2. **섹션 단위 재작성의 기본 도구 (지금은 불필요, 기록만)**. `parseWithoutDecoding` 으로 분해 →
   원하는 섹션 교체/제거 → `magic+version+(id,len,bytes)*` 로 재조립. 우리가 필요로 했던 리라이터
   3종(메모리 import 패치 / 타입 리맵 / data 제거 변종)은 전부 사라졌지만, 다시 필요해지면
   **섹션 프레이밍을 손으로 짜지 말고 이걸 쓴다.**

### `externref` 핸들 — **가능하다(실증)**, 채택은 보류 (2026-09-07 기각 → 2026-09-08 정정)

"os_jvm VFS 를 `externref` 를 받아 생성하고 install 한다"는 안을 검토했다. **메커니즘은 실재한다**:
`static __externref_t reftab[0];` 가 `table[0] type=externref` 를 만들고 `__builtin_wasm_table_get/
set/grow/size` 가 진짜 `table.*` 명령으로 나온다(실측). `externref` 파라미터 host import 도 성립하며
endive 쪽에는 `WasmFunctionHandle.applyWithRefs` 가 있다.

**2026-09-08 정정 — 아래 "모순"은 C 경로와 비공유 테이블에 한정된 것이었다(지적: 사용자).**
`Store` 가 [ImportTable] 로 **하나의 externref `TableInstance` 를 전 인스턴스에 공급**하면 모순이
풀린다. C 로는 테이블을 import 할 수 없지만(실측: *"'import_module' attribute only applies to
functions"*) **wat 은 할 수 있고**, 등록은 어차피 JVM 이 하므로 C 래퍼도 필요 없다.
end-to-end 실증(`ExternRefTableSpikeTest`): `TableInstance(ValType.ExternRef)` + `setObjRef` →
wasm `table.get` → host function 이 `WasmFunctionHandle.applyWithRefs` 로 **JVM 객체를 그대로** 수령
(빈 슬롯은 null 로 구분). **즉 "불가"가 아니라 비용 대비 판단이다.**

*채택 보류 근거*: 얻는 것은 ⓐ 콜백마다 도는 재진입 `sqlite3_user_data` 크로싱 1회 제거
(shim 이 인라인으로 부르면) ⓑ JVM 쪽 i32→객체 해시 조회 제거. 치르는 것은 ⓐ **shim 이 "코드 0줄"을
잃는다** — 지금은 슬롯이 *import* 를 가리켜 host 로 직행하지만, 코드가 생기면 슬롯이 shim 의 정의된
함수를 가리켜 **인터프리터로 몇 스텝**을 돈다(런타임 로드라 AOT 가 아니다). 절감한 크로싱과 상쇄되거나
더 나쁠 수 있다. ⓑ 슬롯 할당/해제기를 따로 둬야 한다(기존 키 카운터와 대동소이).
그리고 우리는 **이 부류의 변경이 벤치에 안 잡힌다는 것을 이미 측정했다**(fileId 건, §14).
→ 성능 근거가 없고 구조도 단순해지지 않으므로 **보류**. main 에는 externref 가 안 들어가므로
(shim 에만 국한) 나중에 필요해지면 그때 도입해도 비용이 커지지 않는다.

**어디서 확실히 옳은가**: sqlite 의 C 구조체를 거치지 않는 JVM↔wasm 통로(예: 확장이 Kotlin 서비스를
직접 호출). 거기서는 i32 핸들 레지스트리 대신 이 방식이 맞고, **이제 동작이 검증돼 있다.**

원래 기각 근거(아래)는 여전히 유효하다 — 참조 타입은 linear memory 에 못 살고, 그래서 **테이블이
유일한 통로**라는 점:

**그런데 (C 경로에서) 우리 실행 모델과 모순이다**: 참조 타입은 linear memory 에 저장할 수 없고(실측: `&r` →
*cannot take address of WebAssembly reference*, `__externref_t *p` → *pointer to WebAssembly reference
type is not allowed*, struct 필드 대입 → LLVM 백엔드 `Cannot select: store funcref`), 그래서 핸들의
**인덱스**를 공유 메모리에 둘 수밖에 없다. 그런데 **테이블은 인스턴스별 사본**이라 child A 가 넣은
슬롯 5 를 child B 는 자기 슬롯 5 로 읽는다 — 인덱스는 전역, 테이블은 지역. 우회로 테이블을 `env` 에서
import 해 JVM 이 하나만 공급하면 정합성은 맞지만 **객체를 JVM 이 들고 있는 셈**이라 i32 레지스트리
대비 이득이 사라진다. 게다가 main 은 AOT 라 externref 테이블은 **AOT 표면의 신규 기능**이 된다.

**다만 아이디어의 핵심은 유효하다 — 채택 후보로 남긴다**: 현재 VFS import 6종이 **호출마다**
`readCString` + `ConcurrentHashMap` 조회를 한다(`lock`/`unlock`/`check_reserved`/`shm_map`/`shm_lock`/
`shm_unmap` 전부). 경로는 변하지 않는데도 매번 UTF-8 디코드 + String 할당이다. → **`xOpen` 에서 JVM 이
i32 핸들을 발급하고 이후 호출은 핸들만 넘긴다.** 새 wasm 기능 표면 0, 수명이 `xOpen`/`xClose` 에 명시적
으로 묶임(§11.2 "훅 키 수명" 부류를 구조적으로 차단), 그리고 os_jvm 의 import 표면이 줄어 **분리 자체가
쉬워진다**. 효과 측정은 WAL 벤치로.

### 함정 7 — 예약 영역 zero-init 은 선택이 아니다 (2026-09-03)

명세는 로더에게 `memorysize` 만큼 예약하고 **0 으로 초기화**하라고 요구한다. 두 가지 이유로
지키지 않으면 조용히 깨진다:

1. **`mem_size` > data 세그먼트 총량 = .bss** — 실측: `mem_size=20` vs `.rodata` 8바이트,
   `mem_size=16` vs `.data` 4바이트. 나머지는 세그먼트가 없는 .bss 이므로 로더가 0 을 채워야 한다.
   `malloc` 은 0 을 보장하지 않는다.
2. **`__wasm_init_memory` 의 once-only 플래그가 그 예약 영역 안에 산다.** 0 으로 안 채우면 쓰레기
   값이 "이미 초기화됨"으로 읽혀 **`.data` 가 영영 적용되지 않는다.** 실측: 영역을 0xFF 로 채우고
   로드하면 `state` 가 42 가 아니라 **-1**. (`zero-init 을 빠뜨리면 data 초기화가 통째로 실패한다`)

즉 zero-init 은 .bss 위생 문제가 아니라 **초기화 프로토콜의 전제**다.

### 로더 요구사항 — 명세(`docs/DynamicLinking.md`) 대조 결과

- **초기화 순서**: 인스턴스화(start = `__wasm_init_memory` 실행) → `__wasm_apply_data_relocs`
  → `__wasm_call_ctors` / `_initialize`. 명세: relocs 는 "after the module is instantiated, and
  **before any other function, including `__wasm_call_ctors`**".
- **정렬**: `mem_p2align` / `table_p2align` 을 지켜 예약해야 한다 (2의 거듭제곱 인코딩).
- **dylink.0 서브섹션은 5종**: MEM_INFO(1) / NEEDED(2) / EXPORT_INFO(3) / IMPORT_INFO(4) /
  RUNTIME_PATH(5). 파서는 **미지 서브섹션을 건너뛸 수 있어야** 한다.
  - `IMPORT_INFO` 의 `binding-weak` = **해소 실패를 허용해야 하는 약한 import** (실패가 아니라 null).
  - `EXPORT_INFO` 의 `tls` = TLS 심볼 표시 — 위 `__tls_base` 제약과 연결된다.
- **GOT.mem / GOT.func 글로벌은 `mut i32` 여야 한다** — "the dynamic linker might need to modify
  the value after instantiation". 우리 시험 모듈엔 안 나왔지만 sqlite-vec 규모에선 나올 수 있다.
- **export 된 데이터 주소는 relocation 전 값**이다 — 로더가 `__memory_base` 를 더해 최종 주소를 만든다.
- **shared library 는 memory/table 을 import 한다**(export 하지 않는다) — 실측 산출물과 일치.

**참고 구현**: toywasm 의 [`libdyld`](https://github.com/yamt/toywasm/tree/master/libdyld) 가
PIE/non-PIE 양쪽 + dlopen 류 호스트 함수까지 구현한 동적 링커다. 우리 로더의 설계 대조군으로 쓸 것.

### endive 1.1.0 업그레이드 — 우리와 관련된 변경 (2026-09-07)

`run.endive:{runtime,wasi,build-time-compiler}` 1.0.1 → **1.1.0**. 전체 회귀 그린
(:modules:sqlite / :modules:sqlite-jdbc, 실패 0). 릴리스 노트 중 이 프로젝트에 걸리는 항목:

- **`Fix CALL_INDIRECT cross-module type index resolution` (#88/#90)** — **함정 5 해소.** 위 참조.
  단일 변경으로 dylink 트랙의 마지막 신규 부품(리라이터)이 사라졌다.
- **`Runtime: fix lost wakeup from late-arriving atomicWait/notify` (#107)** — §7 `SqliteWalPool` 이
  `atomicWriteInt(req)+atomicNotify(req)` → `atomicWait(done)` 무폴링 블로킹을 쓴다(§8 함정 2 의
  해결책). **늦게 도착한 notify 의 lost wakeup** 은 정확히 그 경로의 실패 양식이므로, 우리에게는
  기능 수정이 아니라 **잠재 행 버그 제거**다. (30s 데드락 워치독이 그동안 그물이었다.)
- `Fix TableLimits#grow not ensuring min <= max` (#119) — `--growable-table` 의존과 인접. 우리 용례는
  max 부재(=`MAX_TABLE_ENTRIES`)라 영향 없음을 회귀로 확인.
- `Read data segments without copying` (#169) — 함정 6·7(data 세그먼트 적용/zero-init) 발견을 무효화할
  수 있는 변경이라 재검증했다. 결과 동일: sdk34 threads-PIC 은 재적용 없음, zero-init 누락 시 초기화 실패.
- `Decode block types as s33 and keep type indices distinct from value types` (#136) — 타입 인덱스
  처리 정정. 위 #90 과 같은 계열.
- `feat: optionally use WASM function names for compiled methods` (#168) — **함정 4 진단법이 쉬워진다.**
  §11.3 의 진단 절차가 "jcmd VT 덤프 + wasm-objdump 함수명 역해석"인데, 컴파일된 메서드에 wasm 함수명을
  붙일 수 있으면 스택 트레이스에서 바로 읽힌다. 다음 힙 오염류 조사 때 켤 것.
- `Initial redline port`(#92) / `Redline maven plugin`(#131) / `Document the experimental Redline native
  compiler`(#166) — redline 이 외부 프로젝트가 아니라 **endive 모듈**로 들어왔다. 다만 §10 의 보류 사유
  (ⓐ FFM 다운콜이 VT 를 핀 → park-carrier 전제 붕괴, ⓑ "네이티브 코드 없음" 정체성 충돌)는 **그대로
  유효**하므로 보류 유지. 접근성이 좋아졌다는 것이 채택 근거는 아니다.

### helpers.c 제거 완료 (2026-09-07) — wasm 안의 우리 C 는 os_jvm.c 하나

`helpers.c` 의 존재 이유는 두 가지였고 **둘 다 C 없이 대체**했다.

| helpers.c 절반 | 대체 | 근거 |
|---|---|---|
| `pthread_detach` keep-alive | `-Wl,-u,pthread_detach` | 링커가 GC 하지 못하게 강제. export 유지 실측 |
| 콜백 13종 `extern`+`*Ptr()` | [CallbackShim] — 코드 0줄 shim 을 **Kotlin 이 합성** (아래 shim 합성기) | 실측 |

**shim 메커니즘**: endive 의 `TableInstance.setRef(idx, funcId, instance)` 는 `(함수 인덱스, 소유
인스턴스)` 쌍을 요구하고 **import 가 함수 인덱스 0..N-1 을 선점**한다. 따라서 **import 선언만 있고
코드가 0줄인 모듈**을 인스턴스화해 두면 그 인덱스를 sqlite 의 함수 포인터(테이블 슬롯)로 심을 수 있다.
`helpers.c` 가 LLD 를 시켜서 하던 일과 같고, C 컴파일러도 wasm 재빌드도 필요 없다.
(`HostFnSlotSpikeTest` 가 최소 재현: `SELECT shimfn(7)` 이 JVM host function 을 호출하고 그 값을 반환.)

**설계상 필수 조건 2개**:
1. **shim 인스턴스는 host 인스턴스마다** 만들고 host function 클로저에 그 host 를 **캡처**한다.
   슬롯 디스패치에서 endive 는 `refInstance.getMachine().call(...)` 을 하므로 host function 이 받는
   `instance` 는 **shim** 이고 호출자를 알 수 없다. 그런데 콜백 본문은 `value_*`/`result_*` 를 위해
   **호출한 인스턴스의 exports** 를 써야 한다 — 워커 한가운데서 main 의 export 를 부르면 main 의
   `__stack_pointer` 를 쓰게 되어 불변식 1·6 위반이다. sorter(손자 인스턴스)까지 훅으로 덮는다.
2. **슬롯 인덱스는 전 인스턴스 동일**해야 한다 (sqlite 가 함수 포인터를 공유 메모리에 보관).
   부팅 때 main 기준으로 base 를 한 번 정하고, 이후 인스턴스에는 그 인덱스에 심기만 한다.
   부팅 시 예약이라 "그 전에 생긴 child" 문제가 없다.

**전환 절차(안전판)**: 먼저 `cbPtrs` 만 shim 으로 바꾸고 **wasm 은 그대로** 둔 채 JDBC 코퍼스 464 를
통과시켜 등가성을 확인한 뒤, 그 다음 커밋에서 `helpers.c` 를 지우고 재빌드했다. 콜백은 코퍼스가
가장 두껍게 덮는 경로라 이 순서가 위험을 크게 줄였다.

**결과**: `sqlite3-jvmvfs.wasm` 의 테이블이 782 → **768** (콜백 13 + `pthread_detach` 주소 1 = 14 감소).
크기 2272154 → 2271272. 회귀 :modules:sqlite 74 / :modules:sqlite-jdbc 464, 실패 0. 자기재현 md5 유지.

**남은 것**: `os_jvm.c`. 같은 메커니즘으로 대체 가능하지만 추가 작업이 있다 —
`sqlite3_vfs`/`sqlite3_io_methods` 구조체(sqlite3.h 공개 ABI, 16 메서드)를 Kotlin 에서 조립해야 한다.

### endive 기능 채택 정리 (2026-09-07)

목표는 endive 가 주는 것을 최대한 쓰는 것이었고, 실익을 따져 **둘 채택 / 둘 기각**으로 정리했다.

| endive 기능 | 판정 | 근거 |
|---|---|---|
| **linking (`Store`)** | **채택 ✓** | 아래 |
| **wabt (`Wat2Wasm`)** | 채택했다가 **철회 (2026-09-08)** | wat→wasm 빌드타임 생성은 체크인 바이너리를 없앴지만, wat 이 **단일 진실이 아니었다** — 시그니처가 Kotlin 에도 있었다. 모듈을 Kotlin 이 직접 합성하면서 wat 자체가 사라져 용처가 없어졌다 (아래 shim 합성기) |
| `HostModuleProcessor` | 기각 | 아래 |
| `WasmModuleProcessor` | 기각 | `@WasmModuleInterface` 가 주는 typed exports/imports 는 **`build-time-compiler` 가 이미 준다**(`JvmVfsModule_ModuleExports`). 남는 용처는 로드한 확장의 typed 인터페이스인데 확장은 **런타임에 정해지므로** 컴파일타임 인터페이스가 성립하지 않는다 |

**linking 채택 범위**: 호스트 import 전부를 런타임당 [Store] 하나에 모으고 **main 과 모든 child** 가
그것을 쓴다. `(module, name)` 키라 **이름 기준** 배선이 되는데, 이게 실제 함정을 하나 없앤다 —
종전 `buildChild` 는 `instance.imports().functions()`(= **추가 순서** 배열)를 복사했고 그 배열의
인덱스가 모듈 import 인덱스 공간과 달라서 "인덱스로 인덱싱/교체 금지" 주의가 붙어 있었다.
확장 로더의 바인딩도 `Store.register("env", target)` 을 쓴다(§14 의 Store 절 — `sourceInstance` 를
채워 주는 것이 1.1.0 의 교차 모듈 타입 매칭에 필요하고, 없는 export 는 링크 시점에 실패한다).
부팅 미완 대비 폴백이 `buildChild` 에 남아 있으나 정상 경로에서는 타지 않으며,
`워커 import 는 Store 경로로 배선된다` 가 폴백 횟수 0 을 감시한다(폴백이 조용히 살아나 Store 배선이
죽은 코드가 되는 것을 막는다).

**`HostModuleProcessor` 기각 근거**: 이득은 "13종 시그니처를 `callbacks.wat` 과 `CallbackShim`
두 곳에서 손으로 맞추는 것"을 한 곳으로 줄이는 것 + `@CString` 마샬링 생성이다. 그런데
- 그것은 `javax.annotation.processing.Processor` 라 Kotlin 에서 쓰려면 **kapt** 가 필요하고 kapt 는
  유지보수 모드다(제안: 사용자). **KSP 로는 javax 프로세서를 실행할 수 없다.**
- kapt 를 피하려면 해당 클래스를 **Java** 로 둬야 한다(모듈에 이미 `compileJava` 가 돌아 가능하고,
  애노테이션 클래스가 `toHostFunctions()` 를 직접 노출하면 Kotlin↔Java 순환도 없다). 다만 Kotlin
  전용 모듈에 Java 파일이 들어온다.
- `@CString` 의 이득은 VFS 를 **i32 핸들**로 바꾸면 문자열이 사라져 크게 줄어든다(§14 채택 후보).
→ 대안으로 **shim 모듈을 Kotlin 이 직접 합성**하면 단일 진실이 Kotlin 한 곳이 되고 wat·빌드태스크·
  프로세서가 모두 불필요하다. **2026-09-08 구현 — 아래.**

### shim 합성기 (2026-09-08) — 콜백 13종의 단일 진실을 Kotlin 으로

**문제**: 같은 13종이 **세 곳**에 있었다 — `callbacks.wat`(이름+시그니처), `CallbackShim.names`(순서),
`hostFunctions()`(이름+시그니처+본문). `init` 의 이름 대조가 **순서** 어긋남은 잡았지만
**시그니처 불일치는 못 잡았다**(wat 의 `param i32 i32` vs Kotlin 의 `listOf(i32)` 같은 것).
그 경우 어디서 터지는지도 나쁘다 — 링크가 아니라 콜백이 실제로 불릴 때다.

**해결**: `CallbackShim.SPECS` 하나가 이름·시그니처·본문을 전부 들고, 거기서 모듈을 **합성한다**.
예상(위 기각 노트)은 "LEB128 인코딩 소량" 이었으나 **인코딩조차 필요 없었다** — endive 가
`WasmModule.builder()` / `TypeSection.builder()` / `ImportSection.builder()` /
`FunctionImport(mod, name, typeIdx)` 를 전부 공개한다. 바이트를 만들지 않고 모듈 객체를 만든다.

```kotlin
val ti = typeIndex.getOrPut(spec.type) { types.addFunctionType(spec.type); typeIndex.size }
imports.addImport(FunctionImport(MODULE_NAME, spec.name, ti))
```

**없어진 것**: `wasm-lib/callbacks.wat`, `Wat2WasmTask`, `generateWatModules`, 생성 리소스 srcDir,
buildscript 의 `run.endive:wabt` 의존. 빌드 단계 하나와 의존 하나가 줄었다.

**부수 효과**: `ptrs()` 가 슬롯을 **이름으로** 찾는다(`SPECS.indexOfFirst`). 종전 `base+0..base+12`
하드코딩은 `SPECS` 순서가 바뀌면 조용히 틀렸다. 이제 순서에 의존하는 곳이 남지 않았다 —
테이블에 심는 것도 `SPECS.indices` 이고 import 선언 순서도 같은 리스트에서 나온다.

**전환 절차**: helpers.c→shim 때와 같은 순서를 썼다. 먼저 합성 모듈로 바꾸고 **wat 은 그대로 둔 채**
JDBC 코퍼스 464 를 통과시켜 등가성을 확인한 뒤, 그 다음에 wat·빌드태스크·의존을 지웠다.
콜백은 코퍼스가 가장 두껍게 덮는 경로라 이 순서가 위험을 크게 줄인다.

**남은 것**: `HostModuleProcessor` 의 나머지 이득인 `@CString` 마샬링 생성. VFS 를 i32 핸들로 바꾸며
문자열이 대부분 사라져(아래 절) 이득이 더 줄었다 — 기각 유지.

### jvm_wasi_sqlite_extension 으로 전환 (2026-09-11) — VFS 를 **표준 확장 형태**로

**결정: 사용자.** VFS 를 Kotlin 이 조립하던 것(`VfsShim`, 아래 절)을 되돌리고, C 로 된 **표준 sqlite
확장**으로 다시 만든다. 근거는 표준화 — VFS 를 제공하는 확장의 정식 모양은 sqlite 본체의
`ext/misc/memvfs.c`·`vfsstat.c` 와 같은 `int sqlite3_<name>_init(sqlite3*, char**, const
sqlite3_api_routines*)` 진입점 하나이고, 그 규약을 따르면 우리 빌드 밖 사람도 아는 모양이 된다.

**내가 제기한 반대와 그 처분** (기록용): 이 파일의 가치는 **호스트 결합**(JVM 락·arena)이라 이식 가능한
확장이 될 수 없고, 따라서 "확장 형태"는 진입점 이름만 표준이 될 뿐 이식성은 0 이다. 그리고 wasm 안
우리 C 가 0 → 149 줄로 돌아간다. **그럼에도 사용자가 표준 형태를 택했다** — 읽는 사람에게 익숙한
모양이라는 것 자체가 이득이라는 판단이다.

**이 빌드에서 반드시 지켜야 하는 두 가지 (sqlite3.c 실측 — 둘 다 조용히 안 깨지고 크게 깨진다)**
1. **진입점은 `SQLITE_OK`(0)를 반환해야 한다.** `sqlite3AutoLoadExtensions` 가
   `if( xInit && (rc = xInit(db, &zErrmsg, pThunk))!=0 ){ ... 오류 ... }` 로 검사한다.
   VFS 확장의 흔한 관례인 `SQLITE_OK_LOAD_PERMANENTLY`(256, memvfs) 를 돌려주면 **모든 커넥션
   열기가 실패한다** — 그 상수는 `sqlite3_load_extension` 전용이다.
   `VfsAbiSpikeTest.auto_extension 진입점이 커넥션마다 OK 를 낸다` 가 이 규약을 못 박는다.
2. **`SQLITE_OMIT_LOAD_EXTENSION` 에서는 `pThunk` 가 0** 이다(같은 함수). 그래서 `sqlite3_api`
   간접층을 쓰면 안 된다 — **`-DSQLITE_CORE`** 로 컴파일해 `SQLITE_EXTENSION_INIT*` 를 no-op 으로
   만들고 sqlite3 API 를 직접 부른다.

**구성**
- `sqlite3_jvmwasi_init(db, pzErrMsg, pApi)` — 표준 진입점. `gRegistered` 로 VFS 등록은 1회만.
- `jvm_wasi_extension_install()` (export) — 임베더가 부팅 때 1회. ⓐ `sqlite3_auto_extension` 등록
  ⓑ **지금 바로 한 번 호출**. ⓑ 가 없으면 첫 `sqlite3_open` 이 아직 기본인 WASI VFS 로 열린다.
- 콜백 13종은 **C 로 되돌리지 않았다** — `sqlite3_create_function_v2` 에 넘길 함수 포인터를 공급하는
  일에는 "확장" 개념이 없어서 표준화할 대상이 아니고, C 로 되돌리면 wasm import 만 13개 늘어난다.
  [CallbackShim] 의 합성 shim 유지.

**결과**: `import vfs` 7종 복귀(env.memory + wasi.thread-spawn + wasi_snapshot_preview1 45 와 함께).
export 에 `jvm_wasi_extension_install` / `sqlite3_jvmwasi_init` 확인, 종전 `install_jvm_vfs` 없음.
크기 2266886 → 2268679. 두 번 빌드해 md5 일치(자기재현 유지).
회귀 :modules:sqlite + :modules:sqlite-jdbc 464, 실패 0.

**남은 자산**: `VfsAbiSpikeTest` 는 유지한다 — 구조체 ABI(오프셋·`szOsFile`·슬롯 연속성) 실측과
위임 호출 실증은 구현이 C 든 Kotlin 이든 유효한 회귀 그물이다. 아래 두 절(원시기능 실증 / Kotlin
VFS)은 **되돌린 구현의 기록**으로 남긴다 — 다시 Kotlin 으로 갈 때 그대로 쓸 수 있고,
`shared-everything-threads` 로 팬아웃이 접히면 그쪽이 다시 유리해진다.

### (되돌림) os_jvm.c 제거 — wasm 안의 우리 C 가 0 줄이었던 기간 (2026-09-08 ~ 09-11)

`VfsShim` 이 `sqlite3_vfs` / `sqlite3_io_methods` 를 공유 메모리에 조립해 `sqlite3_vfs_register` 로
등록한다. 하는 일은 `os_jvm.c` 와 같다 — 기본(WASI) VFS 를 복사해 파일 I/O 는 **원본 함수 포인터로
위임**하고 락·shm 만 JVM 으로 뺀다.

**구현 요점**
- `SPECS` 17종이 이름·시그니처·본문의 단일 진실 ([CallbackShim] 과 같은 규율).
- `sqlite3_vfs` 는 원본을 **통째로 복사하고 4필드만 교체**한다(`szOsFile`/`pNext`/`zName`/`xOpen`).
  나머지(delete/access/fullPathname/randomness/time…)는 원본 포인터 그대로라 **위임 코드조차 없다** —
  `os_jvm.c` 의 `gJvmVfs = *gOrig` 와 같은 수법이다.
- `Ctx` 가 host 를 캡처한다. 위임은 **그 호스트의 테이블**에서 슬롯을 읽어 **그 호스트의 인스턴스**로
  실행돼야 한다 — 워커에서 main 인스턴스로 `xRead` 를 돌리면 main 의 `__stack_pointer` 를 쓴다(불변식 8).
  런타임 상태는 생성 시점이 아니라 **호출 시점에** 읽는다(`attachTo` 가 `install` 중간에 불리므로).
- VFS 호스트 함수는 **예외를 rc 로 바꾼다.** wasm 한가운데서 Java 예외가 관통하면 sqlite 가 정리를
  못 한다. 조용히 삼키지 않고 `workerErrors` 로 올린다.
- `VfsShim` 은 `JvmVfsRuntime` 이 아니라 **필요한 조각만**(main/exports/mem/locks/arena/errors) 받는다.
  덕분에 `JvmPthreadBootstrapSpikeTest` 가 자기 런타임에서 **프로덕션과 같은 코드**를 쓴다.

**전환 절차** (helpers.c→shim, wat→합성기 때와 같다): ⓐ Kotlin VFS 로 갈아끼우고 **wasm 은 그대로 둔 채**
전체 회귀로 등가성 확인 → ⓑ `os_jvm.c` 를 링크에서 빼고 재빌드 → ⓒ 다시 전체 회귀 → ⓓ 죽은 `vfs.*`
host function 제거. 각 단계가 독립적으로 되돌릴 수 있다.

**결과**: `import vfs` 7종이 산출물에서 사라졌다. 남은 import 는 `env.memory` + `wasi.thread-spawn` +
`wasi_snapshot_preview1` 45 뿐이다. 크기 2268224 → **2266886**. 두 번 빌드해 md5 일치(자기재현 유지),
`sqlite3.wasm`(non-threads, os_jvm 무관)은 종전과 **바이트 동일**이라 툴체인 결정성도 확인됐다.
회귀 :modules:sqlite + :modules:sqlite-jdbc 464, 실패 0 (크래시 복구 4종·WAL 동시성 포함).

**주의**: 이것으로 **wasi-sdk 가 불필요해지지는 않는다** — `sqlite3.c` 는 여전히 컴파일한다.
없어진 것은 "wasm 안의 *우리* C" 다.

### os_jvm.c 제거 타당성 — 원시기능 3종 실증 (2026-09-08, `VfsAbiSpikeTest`)

`os_jvm.c`(99줄)를 Kotlin 으로 옮기려면 셋이 돼야 한다. **전부 실측했다.**

**① 구조체 ABI 를 정확히 읽는가.** 여기가 이 트랙의 최대 위험이다 — `sqlite3_vfs`/`sqlite3_io_methods`
는 공개 ABI 이고 오프셋을 손으로 맞춰야 하는데, 틀리면 컴파일도 링크도 통과하고 **조용히 이상하게
돈다.** 그래서 쓰기 전에 **읽기로 검증**했다: 이미 등록된 `jvmvfs` 를 되읽어 독립적으로 아는 값과 대조.

```
vfs@180528     zName='jvmvfs' szOsFile=12 iVersion=3 mxPathname=512 xOpen(slot)=749
methods@153716 iVersion=2 xClose=750 xRead=751 xShmBarrier=764 xShmUnmap=765
```
`zName`(오프셋 16) = `"jvmvfs"`, `szOsFile`(4) = `sizeof(JvmFile)` = 12 이 동시에 맞는다.
io vtable 은 슬롯 번호가 스스로를 증명한다 — `xClose=750` 이면 `xShmBarrier` 는 15번째라 `750+14=764`,
`xShmUnmap` 은 `765`. 오프셋 4·8·60·64 가 전부 예측대로다. **wasm32 = 전 필드 4바이트** 확정.

**② 위임(호스트 → wasm)이 되는가.** 16 메서드 중 **9개가 위임**이다(`REAL(f)->pMethods->xRead(...)`).
Kotlin 이 그걸 하려면 vtable 의 함수 포인터로 wasm 을 되불러야 한다. `Machine.call(funcIdx, args)` 가
공개 인터페이스이므로 `table.instance(slot)!!.getMachine().call(table.ref(slot), args)` 로 된다.
원본 WASI `xFileSize` 를 그렇게 불러 **4096** 을 받았고 디스크 크기와 일치했다.

**③ 함수 포인터 공급.** [CallbackShim] 의 합성 shim 메커니즘 그대로다 — 이미 프로덕션에서 돈다.

**폐기한 설계 하나**: "원본 WASI io_methods 정적 vtable 의 7개 항목만 전역 패치하면 커스텀 VFS 자체가
불필요하다" — 매력적이지만 **원본 vtable 이 파일 종류마다 다르다**(실측: main=114620,
journal/wal=114544). 변종을 하나라도 놓치면 그 파일만 조용히 락 없이 돈다. 폐기.

**남은 구현**: `sqlite3_io_methods`(17필드×4=68B) + `sqlite3_vfs`(원본 복사 후 4필드 교체) 를 공유
메모리에 조립, 16 메서드를 host function 슬롯으로, `xOpen` 에서 real 핸들 할당 + `xClose` 에서 해제,
락/shm 은 무예외(불변식 3). 슬롯 인덱스는 전 인스턴스 동일해야 한다(CallbackShim 과 같은 불변식).

**비용/이득 (정직하게)**: 이득은 **순정·경계 위생**이지 툴체인 제거가 아니다 — `sqlite3.c` 를 여전히
컴파일하므로 **wasi-sdk 는 어차피 필요하다.** 없어지는 것은 "wasm 안의 *우리* C" 마지막 99줄이다.
반면 대상은 **핵심 데이터 경로**이고 실패 양상이 조용하다. 원시기능은 다 증명됐으니 남은 것은
판단이다.

### VFS 식별을 파일명 → i32 fileId 로 (2026-09-07) — 성능 이득은 **없었다**

`os_jvm` 의 VFS import 가 호출마다 파일명 포인터를 넘겨 JVM 이 매번 `readCString`(UTF-8 디코드 +
String 할당) + `ConcurrentHashMap` 조회를 했다. 경로는 변하지 않는데도 매번이었고 `xShmLock` 은 WAL
트랜잭션마다 도는 경로다. 그래서 **`xOpen` 에서 한 번** `vfs.open(z) → i32 fid` 를 받고 이후 모든
호출(`lock`/`unlock`/`check_reserved`/`shm_*`)은 그 i32 만 넘기도록 바꿨다. JVM 쪽은 두 개의 해시맵을
**append-only 배열 + volatile 스냅샷 인덱싱**으로 대체했다([JvmVfsLocks], [ShmArena]).

**성능: 측정 결과 차이 없음.** `MemstatusBenchTest` A/B, 각 2회 (`-Pbench` 로 켠다):

| | 기준선(파일명) | 신규(fileId) |
|---|---|---|
| bench A — 50000 fine-grained INSERT | 1129 / 1217 ms | 1199 / 1117 ms |
| bench B — 8 reader × 300 GROUP/ORDER | 46556 / 45480 ms | 45572 / 46189 ms |

두 벤치 모두 **범위가 완전히 겹친다**(A 는 회차 간 편차 ±8%). 즉 이 변경으로 처리량이 나아졌다고
말할 수 없다 — §12 의 "지배 비용 = wasm 실행" 이 다시 확인됐다. **처음에 이 작업을 "핫패스 비용 제거"로
제시한 것은 잘못된 프레이밍이었다.**

**그래도 남는 실익 (측정 아닌 구조적 사실)**:
- 호출마다 하던 **String 할당이 사라진다** — `bestOf` 벤치는 GC 압력을 잘 드러내지 않는다.
- `JvmFile` 에서 `zName[1024]` 가 사라져 **`szOsFile` 이 1KB 가까이 줄어든다**(열린 파일 핸들당).
- `os_jvm` 의 import 표면에서 **문자열 포인터가 사라진다** — VFS 를 Kotlin 으로 옮기거나 os_jvm 을
  제거할 때 조립해야 할 표면이 그만큼 작아진다(§14 남은 트랙).
- JVM 상태가 해시맵 2개 → 배열 1개로 단순해진다.

**부수 확인**: 규약 밖 `fid` 는 예외가 아니라 `SQLITE_MISUSE` 로 반환한다(불변식 3 — 호스트 함수에서
예외 금지). 이는 ABI 회귀 감시도 겸한다.

### AOT 메서드에 wasm 함수명 붙이기 (2026-09-08) — 함정 4 진단법 개선

`Config.withMethodPrefixer("run.endive.compiler.NameSectionMethodPrefixer")` 한 줄로 AOT 생성
메서드 이름이 `func_<id>` → **`<wasm 함수명>_<id>`** 가 된다. 실측: `jvm_lock_1`,
`jvm_shm_lock_5`, `sqlite3_mutex_enter_61` … **이름 없는 `func_` 잔여 0개**.

왜 값어치가 있나: §11.3 의 함정 4 진단 절차가 "jcmd VT 덤프 + **wasm-objdump 함수명 역해석**"
이었다. 이제 덤프/스택 트레이스에 이름이 그대로 찍히므로 역해석 단계가 사라진다. (이 세션에서도
`JvmVfsModuleMachineFuncGroup_0.func_2753` 스택을 놓고 무슨 함수인지 몰라 헤맸다.)

동작 근거: **생성기는 name 섹션이 살아 있는 원본 wasm 을 읽는다.** AOT meta wasm(147KB)은 커스텀
섹션을 전부 버리므로 런타임 `module.nameSection()` 은 null 이지만, 이름은 **빌드타임에** 메서드
이름으로 구워진다. `_<funcId>` 접미사는 컴파일러가 보존하므로(`MethodPrefixer` 계약: *"the function
id can always be recovered"*) 기존 규약도 안 깨진다.

### 테이블 공유(`--import-table` / `TableLimits.shared`) — 쓰면 **안 된다** (2026-09-08)

**질문**: `TableLimits` 에 `shared` 가 있고 `wasm-ld` 에 `--import-table` 도 있다. 테이블을 하나로
공유하면 확장 팬아웃과 콜백 shim 배선이 사라지지 않나? (제안: 사용자)

**`shared` 플래그부터**: 기대하는 그것이 아니다. 런타임에서 쓰이는 곳은 `Instance` 의 **import 타입
호환성 검사** 한 곳뿐이고, 파서는 **정의된** 테이블에 `0x00`/`0x01` 만 허용한다(shared 정의 테이블은
거부). `0x03`(shared)은 **import 된** 테이블에만 읽힌다. 실제 공유는 플래그가 아니라 **같은
`TableInstance` 를 import 로 공급**해서 이뤄진다(`Store` 가 하는 일).

**그리고 공유하면 안 된다**: 테이블 슬롯은 `(funcIdx, instance)` **쌍**을 담는다
(`TableInstance.setRef(index, value, instance)`). 그런데 우리 두 기계장치는 **같은 인덱스가 호스트마다
다른 인스턴스로** 디스패치해야 한다 —
- 확장: 그 child 의 side 인스턴스로 (그 child 의 `__stack_pointer`, 불변식 8)
- 콜백 shim: 그 host 를 캡처한 shim 인스턴스로 (`value_*`/`result_*` 를 호출자 인스턴스에서)

테이블이 하나면 슬롯당 인스턴스도 하나다 → 모든 호스트가 같은 인스턴스로 흘러 불변식 1·6·8 을
동시에 깬다. **즉 인스턴스별 테이블은 제거할 오버헤드가 아니라 설계의 전제다.**

*예외 하나*: `CALL_INDIRECT` 는 `requireNonNullElse(table.instance(idx), instance)` 로 **인스턴스가
null 이면 호출자**를 쓴다. 그래서 "같은 모듈의 같은 인덱스" 인 경우(§9 의 child slot 0 트램펄린)에는
공유 테이블에서도 호스트별 디스패치가 된다. 하지만 shim/확장은 **다른 모듈**이라 funcIdx 가 호출자
모듈에서 유효하지 않으므로 이 예외를 쓸 수 없다.

**반론과 결정 실험 (2026-09-08)** — *"`DynamicLinking.md` 스펙을 지켰으면 문제 없는 거 아닌가?
`__stack_pointer` 는 서로 다른 스레드가 아니면 같아야 하잖아"* (사용자). 논증으로 답할 게 아니라
재야 하는 문제라 대역 실험을 만들었다(`sp_probe.wat` / `SharedTableSpikeTest`).

**두 지점을 갈라야 한다.**
1. **스펙은 링킹을 규정하지 스레드를 규정하지 않는다.** `DynamicLinking.md` 의 세계에는 프로그램이
   하나다 — 메모리 하나, 테이블 하나, 글로벌 한 벌. 거기선 "테이블 공유"가 애초에 질문이 아니다
   (하나뿐이니까). 우리가 서 있는 축은 **wasi-threads** 쪽이다: 한 메모리 위에 main 모듈 인스턴스가
   워커 수만큼 있다. 스펙 준수는 필요하지만 이 축에 대해서는 아무 말도 해 주지 않는다.
2. **`__stack_pointer` 는 스레드마다 달라야 한다는 지적은 정확하고, 그게 바로 우리 배치다.**
   우리 설계에서 **인스턴스 ≡ 스레드**다 (main 인스턴스 = 호출 스레드, child 하나 = 워커 하나).
   따라서 인스턴스별 SP = 스레드별 SP 이고, 이건 어겨선 안 되는 쪽이다. 반론이 성립하려면 우리가
   *한 스레드 안에서* 인스턴스를 여럿 만들고 있어야 하는데, 그러고 있지 않다.

**그래서 실측**: `sp_probe` 는 `__stack_pointer` 를 **정의된 mut 글로벌 `$g`** 로 대역한다(정의된
글로벌은 인스턴스마다 사본 — 실제 SP 와 같은 성질). 같은 모듈의 두 인스턴스에 **테이블 하나**를
주고 A.g=111 / B.g=222 로 둔 뒤, **A 가** 슬롯 0 을 심고 **B 가** 그 슬롯을 부른다.

```
[shared-table] A 가 심은 슬롯: A 호출=111, B 호출=111   (A.g=111, B.g=222)
```

**B 가 A 의 글로벌로 돌았다.** 즉 테이블을 공유하면 B 는 곧 **A 의 `__stack_pointer` 로 실행된다** —
스레드별 SP 를 지키려는 바로 그 요구가 공유 때문에 깨진다. 대조군(인스턴스별 테이블)은 111/222 로
각자 자기 글로벌이다.

이건 endive 의 기벽이 아니라 **wasm 스펙 그대로**다: `ref.func` 는 funcaddr 를 내고 그 함수
인스턴스는 자기 **모듈 인스턴스**(=글로벌 한 벌)를 품는다. 다른 런타임으로 바꿔도 같다. 이 제약을
없애려는 것이 `shared-everything-threads` 제안이고(§ 스냅샷의 그 항목), 그게 아직 제안인 이유가 곧
오늘의 모델이 이걸 지원하지 않는다는 뜻이다.

**재검토 (2026-09-08, GOT 구현 후)** — 판정은 그대로이고 **더 강해졌다**.
- GOT 이 붙으면서 "모든 호스트에서 같은 인덱스" 요구가 elem·진입점을 넘어 **GOT.func 슬롯까지**
  확장됐다. 그 슬롯도 호스트마다 값이 달라야 하므로(각자 자기 호스트) 공유 테이블로는 더더욱 안 된다.
- *예외*의 두 번째 사례가 생기긴 했다: **GOT.func 가 호스트 심볼로 풀리는 경우**는 funcIdx 가 호출자
  모듈에서 유효하므로 `instance=null` 로 심어도 된다. 다만 테이블이 어차피 호스트별이라 이득이 없어
  명시적으로 그 호스트를 넣는다(동등하고 더 읽힌다).
- 다시 따져 본 변종 둘 다 여전히 막힌다: ⓐ 단일 side 인스턴스에 자기 스택을 주기 → 글로벌 SP 는
  하나뿐이고 애초에 endive `Instance` 는 동시 호출 안전이 아니다(불변식 8). ⓑ 슬롯을 `instance=null`
  로 두어 호출자 디스패치 → 확장 함수의 funcIdx 는 호출자 모듈에서 무효.

**산문 → 실행 가능한 불변식** (`SideModuleLoaderTest`). 진입점 슬롯에서 세 가지를 동시에 검사한다:
인덱스 같음 / `ref(slot)`(funcIdx) 같음 / **`instance(slot)` 다름**. 슬롯이 `(funcIdx, instance)`
쌍이므로 테이블이 하나면 세 번째를 물리적으로 만족할 수 없다 — 그게 논증의 전부다.
깨지는 방향 둘 다 위험하다: 인덱스가 갈라지면 크로스 호스트 함수 포인터가 깨지고, 인스턴스가
같아지면 남의 `__stack_pointer` 를 밟는다.

**비공유의 대가는 유계다** (실측). 확장마다 모든 호스트 테이블이 `tableSize + 1 + gotFuncCount` 만큼
커지고 워커는 계속 churn 하므로 "새 워커마다 조금씩 자라면 새는 것과 같다". 그런데 `grow` 가 모듈의
`TableLimits` 를 변형해 **다음 인스턴스는 이미 커진 채로** 시작하고(과거 base 드리프트 사고의 그 성질)
`ensureCapacity` 는 부족할 때만 늘린다 → 첫 워커에서 한 번 흡수되고 끝. 워커 5회 반복 측정:
`main 813, 워커 [813, 813, 813, 813, 813]` — 드리프트 0. 회귀 테스트로 고정했다.

### 실물 서드파티 확장 프로브 — sqlite-vec v0.1.9 (2026-09-08)

여태 로더를 검증한 자산은 **전부 우리가 만든 것**이라 "우리가 상정한 모양은 통과한다"만 증명했다.
실물로 그 갭을 쟀다(`VecProbeTest`, `@Disabled`).

**통과한 것**
- `dylink.0`: `mem_size=16428 mem_align=4 table_size=47`, `needed=[libc.so]`(정책대로 무시).
- **GOT 해소**: `GOT.func.sqlite3_free` → main 함수, `GOT.mem.errno` → main 글로벌.
  **첫 실물 확장이 GOT 을 요구한다** — 참고 구현 스펙을 전부 맞춘 것이 투기가 아니었다.
  (반대로, GOT 을 "채택 툴체인이 안 낸다"며 거부한 채로 뒀다면 여기서 막혔다.)
- 진입점 `sqlite3_vec_init` + `__wasm_apply_data_relocs` + `_initialize` 모두 export.

**툴체인 실측 (위 §"빌드 레시피" 표를 정정한다)**

| 조합 | 결과 |
|---|---|
| `wasip1-threads` + `-fPIC -shared` | ❌ **libc 를 쓰면 링크 실패** — threads `libc.a` 가 PIC 가 아니다 |
| `wasip1`(non-threads) + `-fPIC -shared` | ✅ 링크. `libc.so` 로 빠져 GOT 이 나온다. 단 `env.memory` 를 **non-shared** 선언 → 호스트가 거부 |
| non-threads + `-matomics -Wl,--shared-memory` | ❌ `errno` 가 TLS 가 되는데 non-threads `libc.so` 는 non-TLS |

거부 메시지: `UnlinkableException: incompatible import type, non-compatible limits,
import: [1,max], host initial pages: 512, host max pages: 32767, host shared: true on memory: env.memory`.

그래서 프로브 자산은 non-threads 산출물의 **메모리 import limits 만** 바이너리 패치했다
(`flags 0x00 min=1` → `0x03 min=1 max=32767`). wat 왕복과 달리 `dylink.0` 가 보존된다.
패치 후 메모리 관문은 통과한다.

**남은 블로커 하나**: `env.strtod` / `strtol` / `atoi` / `__assert_fail` / `bsearch` — sqlite 가 쓰지
않아 main 에 링크돼 있지 않은 libc 심볼이다. 정공법은 main 을 `-Wl,-u,strtod,...` 로 재빌드하는 것
(= 문서화된 "확장의 libc 심볼은 main 의 export 로 해소" 정책 그대로). 체크인 wasm 이 바뀌므로 별도 결정.

**결론**: 남은 장벽은 **로더가 아니라 툴체인**이다. 로더는 명세를 다 구현했고 실물 확장의 요구
(GOT 포함)를 실제로 만족시킨다. 판단해야 할 것은 "설계가 되는가"가 아니라 "툴체인 비용을 낼
것인가"다 — ⓐ 메모리 import 패처(작다, 위에서 실증) + main 에 libc 심볼 `-u` 추가, 또는
ⓑ wasi-libc 를 PIC threads 로 직접 빌드(정공법이지만 무겁다).

### "어차피 컴포넌트 모델로 가면 바뀔 텐데 dylink 를 구현할 필요가 있나" (2026-09-08)

제기: 사용자. 재논의 방지를 위해 답을 못 박는다 — **CM 은 이 용처의 후계가 아니다.**

- **컴포넌트는 linear memory 를 공유하지 않는다.** sqlite 확장은 `sqlite3*` raw 포인터를 받고,
  sqlite 의 힙에서 할당하고, vtab/UDF 를 **함수 포인터**로 등록한다. 공유 힙이 전제인 물건이라
  컴포넌트 경계로는 표현이 안 된다 (위 "CM/WASI p2·p3 보류" 항의 근거와 같다).
- **CM threading 은 concurrency 이지 parallelism 이 아니다** — 우리 헤드라인이 병렬 WAL 이라 채택
  자체가 다운그레이드다. 이미 그 이유로 보류했다.
- 어떤 언어로 sqlite 확장 호스트를 만들든 **공유 메모리 동적 링킹 모델**을 쓰게 된다. dylink 는
  그 모델의 표준 표현이고, CM 은 다른 문제를 푸는 물건이다.

**정말로 이 코드를 바꿀 제안은 `shared-everything-threads` 다.** 그런데 그것이 와도 사라지는 것은
로더가 아니라 **팬아웃**이다:

| 부품 | shared-everything-threads 이후 |
|---|---|
| `dylink.0` 파싱 / GOT.mem·GOT.func / `__wasm_apply_data_relocs` / 메모리·테이블 base 예약 | **그대로** |
| 불변식 8·9 (child 당 side 인스턴스 + 팬아웃), `SideModuleRegistry` 의 팬아웃 절반 | 단일 인스턴스로 접힐 수 있음 |

즉 그 제안은 이 트랙을 **폐기하는 게 아니라 단순화**한다. 지금 구현해 둔 명세 부분이 그 후에도 남는다.

**그래서 판정: 동결(freeze)이지 철거가 아니다.** 유지 비용이 사실상 0 이기 때문이다 —
dylink 패키지 774줄 + `JvmVfsRuntime` 훅 1줄(`extensions.attachTo(child)`)이고, 확장을 하나도
로드하지 않으면 그 훅은 `liveChildren` 에 넣고 즉시 반환한다(`if (snapshot.isEmpty()) return`).
반대로 철거하면 실측으로 얻은 것(GOT 이 실물 확장에 **필요하다**는 사실, 툴체인 표, 공유 테이블
결정 실험)이 코드와 함께 사라진다. 재개 조건은 **wasi-libc 가 PIC threads 로 빌드되는 것** 하나다.

참고: `CallbackShim` 은 dylink 패키지를 하나도 import 하지 않는다. 철거하든 동결하든 콜백 경로는
영향받지 않는다 — 두 트랙은 이미 독립이다.

### 참고 구현 대조 — toywasm `libdyld` (2026-09-08)

우리 로더를 명세 읽기 + 실측으로 만들었으므로, 유일한 공개 참고 구현
([toywasm `libdyld`](https://github.com/yamt/toywasm/tree/master/libdyld))과 대조했다(제안: 사용자).

**일치한 것 (설계 검증)**
- `__memory_base` / `__table_base` 는 **const** 글로벌, `__stack_pointer` 와 GOT 글로벌은 **mut**.
  우리와 같다(우리는 base 를 const 로 주입하고 SP 는 host 의 `GlobalInstance` 를 그대로 바인딩).
- 초기화 순서: `__wasm_apply_data_relocs` 를 **다른 어떤 함수보다 먼저**(생성자 포함).
- 메모리/테이블 예약과 정렬 올림, 그리고 그 자원을 여러 오브젝트가 공유하는 구조.
- 크로스 모듈 함수 호출을 **호스트 함수 트램펄린**으로 잇는 것(그들의 PLT ≒ 우리 `Store` 의
  `exportAsImport`). README 가 그 방식의 주의점으로 tail-call/예외 전파를 든다 — 우리도 같은 성질이다.

**우리에게 빠져 있던 것 (이번에 메움)**
1. **생성자 진입점 폴백.** libdyld 는 `{"_initialize", "__wasm_call_ctors"}` 를 순서대로 찾는다.
   주석 그대로 — wasi reactor 는 crt1 의 `_initialize` 가 `__wasm_call_ctors` 를 부르고 후자는 보통
   export 되지 않지만, **`-shared` 의 기본 진입점은 `__wasm_call_ctors`** 라 그쪽만 export 되는
   빌드가 있다. 우리는 `_initialize` 만 불렀다 — 그런 모듈이면 **생성자가 조용히 안 돈다**(전역
   초기화 누락). 현재 우리 산출물은 전부 `_initialize` 라 잠복 상태였다. 폴백을 넣었다.
2. **GOT.mem / GOT.func 해소 — 구현했다** (참고 구현 스펙 전부 맞춤). 처음엔 "채택 툴체인이
   하나도 안 낸다"는 실측을 근거로 거부했으나, 그건 우리가 **그런 확장을 아직 안 써 본 것**일 뿐이었다.
   호스트 심볼의 **주소를 취하는** 확장이면 링커가 즉시 GOT 을 낸다. 재현 자산 `ext_got.c`:

   ```c
   /* volatile 이 없으면 -O2 가 주소를 접어 GOT 이 안 나온다 */
   static const char *(*volatile p_ver)(void) = sqlite3_libversion;   /* → GOT.func */
   static char **volatile p_tmp = &sqlite3_temp_directory;            /* → GOT.mem  */
   ```

   해소 절차 (`SideModuleBinder.bind`):
   - **`GOT.func.<n>`** → 심볼당 테이블 슬롯을 **하나 더** 예약하고(`tableSize + 1 + gotFuncCount`,
     슬롯 인덱스는 공간과 함께 **한 번만** 정한다 — 모든 인스턴스에서 같아야 한다),
     `setRef(slot, hostFuncIdx, target)` 으로 채운 뒤 글로벌 값 = 슬롯 번호.
     인스턴스를 **그 호스트**로 넣는 것이 핵심이다(호출이 그 호스트에서 실행돼야 하므로 — 불변식 8).
   - **`GOT.mem.<n>`** → main 은 non-PIC 이라 `--export-all` 로 나온 i32 글로벌 값이 **곧 절대 주소**다
     (`memory_base` = 0). main 은 이런 데이터 심볼 글로벌을 47개 export 한다(실측).
   - **자기 모듈을 가리키는 심볼**은 인스턴스화 전에 풀 수 없다 → 0 으로 두고 **인스턴스화 후 패치**한다.
     명세가 GOT 글로벌을 `mut i32` 로 요구하는 이유가 정확히 이것이다. 이때 side module 이 export 한
     주소는 **재배치 전** 값이라 `+ memoryBase` 해야 한다.

   `ext_got.wasm` 은 우리 자산 중 처음으로 **`__wasm_apply_data_relocs` 를 export** 한다 —
   데이터 재배치 경로도 여기서 처음 실제로 돈다. 검증: `SELECT got_fn()` = `3.53.4`
   (main 의 `sqlite_version()` 과 일치), `SELECT got_mem()` ≠ 0.

**의도적으로 다른 것**
- **`needed` 를 따르지 않는다.** libdyld 는 의존 라이브러리를 로드하지만, 우리가 `libc.so` 를 별도
  side module 로 로드하면 같은 메모리 위에 힙이 둘이 된다(함정 4 의 최악 형태). 확장의 libc 심볼은
  main 의 export 로 해소한다. 채택 툴체인은 `needed` 가 비어 있다.
- **인스턴스별 바인딩.** libdyld 는 단일 인스턴스 프로그램을 링크한다. 우리는 워커마다 인스턴스가
  있어 side module 도 호스트마다 바인딩해야 한다(불변식 8) — 참고 구현에 대응물이 없는 부분이다.

### 그 밖의 실측 메모

- ~~공유메모리 import 패치 필요~~ → **해소**: 확장 툴체인을 sdk 34 threads-PIC 으로 확정하면 산출물이
  이미 shared 로 선언한다(위 표). sdk 33 시절 스파이크 자산(`ext_stack`)은 wat 왕복으로 패치한 것이고
  그 왕복이 `dylink.0` 를 날렸다 — 신규 자산은 그럴 필요가 없다.
- **함정 6 (조건부 — 채택 툴체인에선 소멸)**: **sdk33 non-threads 산출물은 data 세그먼트가 active 라
  매 인스턴스화마다 재적용된다.** 그러나 **sdk34 threads-PIC 산출물은 data 가 passive 이고
  `__wasm_init_memory` 를 start 함수로 갖는다**(공유메모리용 atomic once-only) — 실측: 42 → 99 로
  바꾼 뒤 두 번째 인스턴스화 후에도 **99 유지**. elem 은 양쪽 다 active 라 테이블은 인스턴스마다
  제대로 채워진다(우리가 원하는 동작). → **채택 툴체인(sdk34 threads-PIC)에서는 "data 제거 변종"이
  불필요**하고, 리라이터가 할 일은 **타입 리맵 하나**로 준다. 단 `withStart(true)` 로 인스턴스화해
  `__wasm_init_memory` 를 돌려야 한다. 아래는 sdk33 경로의 기록이다.

  (sdk33 non-threads 경로 기록) **data 세그먼트는 매 인스턴스화마다 재적용된다.** 불변식 8(확장 인스턴스는
  child 당 1개)의 직접적 대가 — 워커가 지연 생성되는 우리 구조에서는 **이미 돌고 있는 확장의 정적
  상태를 새 워커가 붙는 순간 날린다**(조용한 데이터 손실). 실측: 초기값 42 → 99 로 변경 → 두 번째
  인스턴스화 후 다시 42.
  → **로더 요구사항**: 첫 인스턴스만 원본 모듈로 로드(+`__wasm_apply_data_relocs`)하고, 이후 child
  인스턴스는 **data 섹션을 제거한 모듈 변종**으로 만든다. base 가 전 인스턴스 동일이라 재적용 없이도
  메모리 내용은 이미 올바르다. 대안인 "인스턴스화 전후 데이터 영역 저장/복원"은 다른 워커가 동시에
  도는 공유 메모리에서 경합이라 **기각**. (`data 세그먼트는 인스턴스마다 재적용된다` 가 회귀 감시)
  참고: shared 메모리 모듈이면 LLD 가 `__wasm_init_memory`(once-only data init) 를 start 로 달지만,
  우리는 `withStart(false)` 이고 endive 가 active data 세그먼트를 자체 적용하므로 그 경로는 안 탄다.
- 스파이크 자산 `src/test/resources/`: `probe.wasm` = 손으로 쓴 wat(PIC side module 흉내).
  `ext_thr34.wasm` = **채택 툴체인(sdk34 threads-PIC) 산출물, 무패치**. end-to-end 와 교차 SDK 호환
  테스트가 이걸 쓴다. 타입 순서는 맞추지 않은 원본(`vecish` = type[5], main 의 같은 시그니처 = type[1])
  이라 **함정 5 해소의 증거물** 역할도 한다. dylink: mem_size=16, mem_p2align=2, table_size=1.
  `ext_stack.wasm`(sdk33 산출물 + wat 왕복 패치)은 sdk34 main 이 `__wasi_init_tp` 를 더 이상 export
  하지 않아 **붙지 않는다** — 테스트에서 빠졌고, 1.0.1 시절 정렬 변종 `ext_aligned.wasm` 은 삭제했다.
  `probe_data.wasm` = 초기값 42 짜리 data 세그먼트만 가진 최소 모듈(함정 6 재현용).
  `pdata34.wasm` = sdk34 threads-PIC 의 `.data`(42) + `.bss` 모듈 — 함정 6 소멸과 함정 7 재현용.
  로더를 제대로 만들 땐 왕복 대신 바이트 패치라 `dylink.0` 가 보존된다.

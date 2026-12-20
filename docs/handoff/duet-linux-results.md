# 결과: Linux(Duet) 검증 + wasm 재빌드

지시: `docs/handoff/duet-linux.md`. 코드·빌드 결정은 `modules/sqlite/BUILD.md` §47.
브랜치 `duet/linux-verify` 커밋 (56547c1 위):

1. `GuestThreadsTest` NATIVE 매핑 테스트를 PER_CONNECTION 으로 고정 (A 에서 찾은 실패)
2. SQLite 3.53.1 → 3.55.0 아말감
3. wasm 재빌드 (wasi-sdk 35): 정적 링크 확장·sqlite-vec·gc_collect 중첩
4. 이 문서 + BUILD §47
5. sqlite-vec 제거 (사용자 결정) + wasm 재빌드 — 아래 수치는 이 최종 상태 기준

`native-locking` 은 233ea2c 에서 움직이지 않았다 (2026-12-20 12:25 UTC 확인). Windows 쪽 jdbc 작업이 올라오면 그 위로 rebase 필요 —
겹칠 곳: `SqliteOptions.kt` (extensions 필드 추가), `SqliteDataSource.openRuntimeHandle` (인자 하나 추가), 그리고 jdbc 쪽에 옮겨 둔
"중첩 queryGc" 테스트가 있다면 `@Disabled` 를 풀 것 (이 브랜치는 코어에 `GcCollectReentryTest` 로 같은 시나리오를 넣었다).

## 환경

| 항목 | 값 |
|---|---|
| 배포판 | Ubuntu 24.04.5 LTS (Firecracker VM, 4 vCPU Xeon 2.30GHz, 15 GiB, ext4) |
| 커널 | 6.18.44 |
| JDK | OpenJDK 25.0.5.1 / 21.0.13.1 (Ubuntu 패키지, 툴체인 자동 감지) |
| sqlite3 CLI | 3.45.1 (Ubuntu, A 의 상호운용 테스트) · 3.55.0 (아말감에서 직접 빌드, B 의 상호운용 재확인) |
| wasm 툴체인 | wasi-sdk 35 (clang 23.1.6) · binaryen 134 (`version_134.a`) · wasm-tools 1.264.0 |
| Gradle | 9.5.1 (wrapper) |

주의: 로캘이 `POSIX` 이면 Kotlin 컴파일이 한글 테스트 이름 클래스 파일에서 `InvalidPathException` 으로 죽는다 → `LANG=C.UTF-8 LC_ALL=C.UTF-8` 로 돌렸다.
컨테이너가 root 라 jdbc `ConnectionTest.failsOpenDatabaseNoCreateUnavailablePath` 는 매번 실패한다 (root 는 `/NON-EXISTENT9123` 을 만들 수 있다) — 아래 표에서 "root" 로 표시.

## A. Linux 검증 (재빌드 전, 커밋된 3.53.1 wasm)

| 세트 | sqlite (JDK 25) | sqlite (JDK 21) | jdbc (JDK 25) | jdbc (JDK 21) | Spring |
|---|---|---|---|---|---|
| 기본 | 201, skip 18, 실패 0 | 201, skip 20, 실패 0 | 473, skip 23, 실패 1 (root) | 473, skip 23, 실패 1 (root) | 3 통과 |
| `-Dsqlol.locking=NATIVE` | 201, skip 18, 실패 0 | — | 473, skip 23, 실패 1 (root) | — | — |
| `-Dsqlol.memoryMode=SHARED` | 201, skip 18, **실패 1** | — | 473, skip 23, 실패 1 (root) | — | — |

- Windows 기준과의 차이: sqlite 건너뜀 18 (Windows 17), JDK 21 은 20 (Windows 19). 하나 더 건너뛰는 것은
  `HostFilesTest` "fileKey 없는 FS 에서도 shared 사이드카는 정체성을 확인한다" — fileKey 가 없는 Windows 전용 경로라 POSIX 에선 건너뛰는 게 맞다.
- SHARED 실패 1: `GuestThreadsTest` "NATIVE 락 - -shm 매핑은 넘긴 실행기에서 돌고, 매핑 도중 인터럽트돼도 공유 채널은 살아남는다" —
  "새 커넥션이 매핑했어야 함". 원인: wal-index 매핑은 런타임마다 하나라 SHARED 에선 두 번째 커넥션이 매핑하지 않는다 (POSIX 문제 아님,
  테스트 전제). 테스트를 `memoryMode = PER_CONNECTION` 으로 고정해 고쳤다 (BUILD §47). 재빌드 뒤 SHARED 세트에서 통과.
  Windows 에서도 SHARED 로 돌리면 같은 실패가 날 것으로 본다 (Windows 에서 확인은 안 함).
- 특히 볼 것으로 지정된 POSIX 경로는 전부 통과 (기본·NATIVE·JDK 21 각각):
  `HostFilesTest` 17 (1 건너뜀, 위), `NativeLockingIoTest` 12, `NativeLockingInteropTest` 11 (네이티브 sqlite3 3.45.1 과 같은 DB 동시 사용),
  `NativeLockingOptionsTest` 4, `CrashRecoveryTest` 4, `GuestThreadsTest` 4, `WalIndexShmTest` 2. JDK 21 의 `-shm` 해제(`invokeCleaner`) 경로도 test21 에서 통과.

### 벤치 (`MemoryModeBenchTest`, 3회 중앙값, JDK 25)

| 락 | 셀 | 열기 ms | 힙 MiB (커넥션 20) | 점 조회 µs | 정렬 20만 ms | 4w+4r tx/s | 4w+4r q/s | 1w+8r tx/s | 1w+8r q/s |
|---|---|---|---|---|---|---|---|---|---|
| JVM | SHARED + DIRECT_BUFFER | 3.2 | 5 | 13.9 | 976 | 1,888 | 53,199 | 620 | 52,768 |
| JVM | SHARED + HEAP | 2.0 | 5 | 14.5 | 1086 | 2,191 | 54,834 | 707 | 56,754 |
| JVM | PER_CONNECTION + HEAP | 5.7 | 88 | 13.7 | 1007 | 9,690 | 61,240 | 8,844 | 54,273 |
| NATIVE | SHARED + DIRECT_BUFFER | 2.5 | 5 | 15.2 | 941 | 2,061 | 48,197 | 697 | 56,190 |
| NATIVE | SHARED + HEAP | 2.0 | 5 | 15.7 | 1037 | 2,102 | 40,641 | 723 | 51,272 |
| NATIVE | PER_CONNECTION + HEAP | 7.4 | 88 | 21.8 | 1151 | 5,249 | 42,871 | 2,555 | 53,357 |

§44 (Windows) 와 비교:
- **쓰기 순위는 같다**: PER_CONNECTION 이 1위. 차이는 Linux 쪽이 훨씬 크다 — JVM 락 4w+4r 에서 PER_CONNECTION 이 SHARED 의 4.4~5.1배
  (Windows 2.2~2.8배), 1w+8r 은 12~14배. SHARED 의 쓰기가 Windows 의 1/3 수준(1.9~2.2k vs 5.2~6.6k)이고, 1w+8r 에서 writer 가
  700 tx/s 안팎으로 굶는다 (읽기 8개가 캐리어를 차지 — §23 의 `yieldEveryOps` 를 켜지 않은 상태).
- **읽기는 순위가 흐려진다**: 세 셀 모두 41~61k q/s 로 비슷하다 (Windows 는 PER_CONNECTION 205k 대 SHARED 118~142k). 이 VM 의 4 vCPU 에서
  읽기가 CPU 에 묶여 메모리 모드 차이가 드러나지 않는 것으로 보인다 (추정, 프로파일은 안 함). 절대값은 Windows 의 1/3~1/4.
- SHARED 에서 DIRECT_BUFFER 와 HEAP 는 회차 편차 안쪽 (점 조회 13.9 vs 14.5µs).
- NATIVE 락은 Windows 와 같이 PER_CONNECTION 의 이점을 깎는다 (쓰기 9.7k → 5.2k, 1w+8r 8.8k → 2.6k). 그래도 쓰기는 PER_CONNECTION 이 가장 빠르다.
- 회차 편차가 크다 (같은 셀 쓰기 5.7k~10.7k). 기본값(§44) 을 바꿀 근거는 없다.

## B. wasm 재빌드

전부 이 브랜치에 커밋 (`chicory-aot/sqlite3-jvm.wasm` 포함).

| 항목 | 상태 |
|---|---|
| 툴체인 최신화 | wasi-sdk 34 → **35**, binaryen 134, wasm-tools 1.264 |
| SQLite 최신화 | 3.53.1 → **3.55.0** (2026-12-07). sqlite.org 가 이 환경에서 막혀 있어 공식 GitHub 미러 태그 `version-3.55.0` 에서 아말감 생성 — `SQLITE_SOURCE_ID` 는 공식과 같음 |
| 정적 링크 확장 | 이식 완료: regexp·decimal·ieee754·sha3·sha1·uint·base64·base85·series·uuid (기본 켬), csv (기본 끔). `SqliteOptions.extensions` |
| 수학 함수 | `SQLITE_ENABLE_MATH_FUNCTIONS` 는 이미 켜져 있었다. jdbc 의 수학 관련 건너뜀(`square`·`cot`·`coth`·`atn2`·`logAsLn`)과 `extFunctions`(`reverse`)·`DBMetaDataTest.version` 은 전부 xerial 의 `JDBC_EXTENSIONS`(extension-functions.c) 를 요구 — 비표준이고 `log` 뜻이 SQLite 와 달라 넣지 않음 |
| 중첩 queryGc | WasmGC 브리지에 누적기 스택 + `gc_abort` (archive 6a201bc). 코어 `GcCollectReentryTest` 통과 |
| Wasm 벡터 확장 | sqlite-vec v0.1.9 는 정적 링크로 동작을 확인했지만 사용자 결정으로 뺐다 (wasm −115 KB). Wasm SIMD128 은 켜지 않음 (아래) |
| jar 크기 | 코어 1,696,561 → **1,796,688 B** (+98 KiB, +5.9%). sqlite-vec 를 넣었을 땐 1,864,101 B. jdbc jar 그대로 (394,216 B) |

### 재빌드 뒤 테스트 (A 와 같은 세 세트)

| 세트 | sqlite (JDK 25) | sqlite (JDK 21) | jdbc (JDK 25) | jdbc (JDK 21) | Spring |
|---|---|---|---|---|---|
| 기본 | 206, skip 18, 실패 0 | 206, skip 20, 실패 0 | 473, skip 23, 실패 1 (root) | 473, skip 23, 실패 1 (root) | 3 통과 |
| NATIVE | 206, skip 18, 실패 0 | — | 473, skip 23, 실패 1 (root) | — | — |
| SHARED | 206, skip 18, 실패 0 | — | 473, skip 23, 실패 1 (root) | — | — |

sqlite 201 → 206 = `StaticExtensionsTest` 4 + `GcCollectReentryTest` 1 (sqlite-vec 를 뺀 최종 wasm 으로 세 세트 다시 돌린 수).
sqlite-vec 를 넣었던 빌드에서는 207 (VEC 테스트 1 포함) 모두 통과했다. 그 빌드 첫 실행에서 `SqliteBuildFeaturesTest` 의 버전 기대값(3.53.1)만
실패해 3.55.0 으로 고쳤다. `NativeLocking*` 27개는 sqlite3 3.55.0 CLI 로도 다시 돌려 통과.

### Wasm SIMD128 검토

- endive 1.3.1 은 SIMD 명령을 받지만 v128 을 `long` 두 개로 들고 레인 연산을 SWAR/스칼라로 푼다 (`run.endive.runtime.internal.V128Words`,
  AOT 는 `V128Emitter` 가 그 정적 메서드를 호출). `jdk.incubator.vector` 는 쓰지 않는다.
- `-msimd128` 빌드도 AOT 생성은 된다 (인터프리터 폴백 없음). clang 이 내는 SIMD 는 대부분 구조체 0 채우기·복사 (`v128.store` 1,423개).
- `MemoryModeBenchTest` JVM 락 3회씩 번갈아 (중앙값):

| 셀 | 빌드 | 점 조회 µs | 정렬 20만 ms | 4w+4r tx/s | 4w+4r q/s | 1w+8r tx/s | 1w+8r q/s |
|---|---|---|---|---|---|---|---|
| PER_CONNECTION + HEAP | 스칼라 | 13.9 | 1013 | 7,962 | 63,298 | 9,303 | 50,514 |
| PER_CONNECTION + HEAP | SIMD128 | 17.4 | 1093 | 6,636 | 55,910 | 7,885 | 47,886 |
| SHARED + HEAP | 스칼라 | 17.1 | 1081 | 1,721 | 53,645 | 729 | 60,559 |
| SHARED + HEAP | SIMD128 | 16.5 | 1060 | 2,083 | 52,584 | 793 | 57,341 |
| SHARED + DIRECT_BUFFER | 스칼라 | 13.5 | 962 | 1,726 | 65,493 | 763 | 62,281 |
| SHARED + DIRECT_BUFFER | SIMD128 | 14.9 | 967 | 1,838 | 54,288 | 614 | 57,374 |

  이득 없음 — 기본 셀(PER_CONNECTION)은 점 조회·쓰기 모두 느린 쪽. 켜지 않았다. JDK Vector API 가 정식이 되고 endive 가 v128 을 그걸로 내리면 다시 잴 것.
- 이 표의 "스칼라" 행은 재빌드한 3.55.0 wasm (sqlite-vec 를 넣었던 때, 벤치 경로에선 안 쓰임) 의 수치이기도 하다 — A 표(3.53.1)와 회차 편차 안쪽에서 같다 (회귀 없음).

## 남은 것 / 판단이 필요한 것

- jdbc `WorkerDB.version()` 이 아직 `"3.53.0"` 을 돌려준다 — jdbc 쪽 작업과 겹치지 않게 손대지 않았다. 3.55.0 으로 바꿀 것.
- `SqliteExtension` 을 JDBC URL/Properties 로 고르게 하는 것은 Windows 쪽 jdbc 옵션 작업 몫 (지금은 코어 기본 = CSV·VEC 를 뺀 전부).
- 커밋된 wasm 에 wasi-libc 의 `.debug_*` 섹션(~140 KB)이 그대로 들어 있다. AOT 는 쓰지 않으므로 jar 크기와는 무관하지만,
  `wasm-tools strip` 을 build.sh 끝에 넣으면 저장소의 wasm 이 줄고 빌드 경로에 따른 바이트 차이도 없어진다 (안 함).

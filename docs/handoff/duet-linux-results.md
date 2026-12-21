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

- ~~jdbc `WorkerDB.version()` 이 `"3.53.0"`~~ → §48 에서 `"3.55.0"` 으로 바뀌었다.
- `SqliteExtension` 을 JDBC URL/Properties 로 고르게 하는 것은 Windows 쪽 jdbc 옵션 작업 몫 (지금은 코어 기본 = CSV 를 뺀 전부) → §48 의 `sqlol.*` 옵션으로 처리됐다.
- ~~커밋된 wasm 에 `.debug_*` 섹션(~140 KB)이 들어 있다~~ → 2차 D 에서 처리. 실제 크기는 ~350 KB 였다 (BUILD §50).

---

# 2차 (2026-12-20) — §48·§49 검증 + wasm strip

기준: `duet/linux-verify` 45b4bc1 (`native-locking` 의 §48 회귀 수정·JDBC `sqlol.*` 옵션 + §49 인터럽트). 환경은 1차와 같다
(Ubuntu 24.04.5 · 커널 6.18.44 · JDK 25.0.5.1 / 21.0.13.1 · sqlite3 3.45.1 · `LANG=C.UTF-8` · root).
멈춤 감시: 테스트 JVM(`Gradle Test Executor`)이 15분을 넘기면 `jcmd Thread.print` + `Thread.dump_to_file` 을 5분마다 남기는 감시를 두고 돌렸다.

## C. §48·§49 Linux 검증 (45b4bc1, 커밋된 wasm 그대로)

| 세트 | sqlite (JDK 25) | sqlite (JDK 21) | jdbc (JDK 25) | jdbc (JDK 21) | Spring |
|---|---|---|---|---|---|
| 기본 | 219, skip 18, 실패 0 | 219, skip 20, 실패 0 | 484, skip 23, 실패 1 (root) | 484, skip 23, 실패 1 (root) | 3 통과 |
| NATIVE | 219, skip 18, 실패 0 | — | 484, skip 23, 실패 1 (root) | — | — |
| SHARED | 219, skip 18, 실패 0 | — | 484, skip 23, 실패 1 (root) | — | — |

- Windows 수(sqlite 219 · jdbc 484 · Spring 3)와 같다. 실패는 1차와 같은 root 환경 1건뿐.
- **멈춤 없음** — 세 세트 모두 감시가 한 번도 덤프를 뜨지 않았다 (기본 세트 gradle 전체 7분 44초).
- 지정한 테스트 (세 세트 모두 통과): `BusyRetryTest` 2 · `MemoryWaitNotifyTest` 3 · `WalIndexReuseTest` 4 · `JvmPageCacheTest` 2 ·
  `FixedHeapTest` 3 · `InterruptTest` 4 · `GuestThreadsTest` 4 · jdbc `FileUriTest` 2 · `SqlolOptionsTest` 5 · `InterruptJdbcTest` 2.
- `JvmPageCacheTest`·`FixedHeapTest` 의 "일관성" 테스트는 세 세트 모두 통과. 테스트의 BUSY 재시도 루프는 횟수를 찍지 않아 Linux 에서 몇 번
  다시 했는지는 셀 수 없었다. 코어의 재시도가 소진될 때 나는 `BUSY/PROTOCOL 지속` 예외는 한 번도 없었다. 걸린 시간: JvmPageCacheTest 5.6~10.7초, FixedHeapTest 12.3~18.9초.

## D. wasm strip (BUILD §50)

- `build.sh` 끝에 `wasm-tools strip` (기본: 사용자 정의 섹션 제거, `name` 유지). 1차에 "~140 KB" 라고 적은 디버그 섹션은 실제 ~350 KB 였다.
- strip 만의 효과: 커밋본 wasm 과 그걸 strip 한 wasm 으로 만든 코어 jar 를 풀어 비교 — **차이 없음** (둘 다 1,801,579 B).
- strip 뒤에도 빌드 디렉터리에 따라 바이트가 달랐다. 원인은 ext/misc 의 `assert` 가 켜져 있어 데이터 섹션에 `ext_misc.c` 의 절대 경로가 들어간 것.
  `ext_misc.o` 를 `-DNDEBUG` 로 빌드해 없앴다. 서로 다른 두 경로에서 빌드한 결과의 md5 가 같다.
- 크기: wasm 2,262,272 → **1,896,268 B** · 코어 jar 1,801,579 → **1,784,479 B** (−17 KB, assert 를 뺀 몫).
- §49 `disableInterruptPolling`: 재생성한 머신 클래스에서도 통과 (`checkInterruption()V` 1개를 찾아 비움, `javap` 로 본문이 `return` 인 것 확인).

### D 뒤 테스트 (재빌드 wasm)

| 세트 | sqlite (JDK 25) | sqlite (JDK 21) | jdbc (JDK 25) | jdbc (JDK 21) | Spring |
|---|---|---|---|---|---|
| 기본 | 219, skip 18, 실패 0 | 219, skip 20, 실패 0 | 484, skip 23, 실패 1 (root) | 484, skip 23, 실패 1 (root) | 3 통과 |
| NATIVE | 219, skip 18, 실패 0 | — | 484, skip 23, 실패 1 (root) | — | — |
| SHARED | 219, skip 18, 실패 0 | — | 484, skip 23, 실패 1 (root) | — | — |

C 와 같은 수, 멈춤 없음 (감시 덤프 0).

---

# 3차 (2026-12-20) — §51 검증 + SHARED 쓰기 굶음 자료

기준: `duet/linux-verify` 84e9682 (`native-locking` e97832a = §51 + 2차 merge, fast-forward 로 받음 — rebase 없음). 환경은 1·2차와 같다.
코드는 바꾸지 않았다. 자료 수집용 테스트 두 개는 저장소에 넣지 않고 원문만 `docs/handoff/duet-probes/*.kt.txt` 에 남겼다
(`modules/sqlite/src/test/kotlin/org/example/sqlite/core/` 에 `.kt` 로 두고 `-Dsqlol.bench=true` 로 돌린다).

## F. §51 Linux 검증

| 세트 | sqlite (JDK 25) | sqlite (JDK 21) | jdbc (JDK 25) | jdbc (JDK 21) | Spring |
|---|---|---|---|---|---|
| 기본 | 221, skip 18, 실패 0 | 221, skip 20, 실패 0 | 484, skip 23, 실패 1 (root) | 484, skip 23, 실패 1 (root) | 3 통과 |
| NATIVE | 221, skip 18, 실패 0 | — | 484, skip 23, 실패 1 (root) | — | — |
| SHARED | 221, skip 18, 실패 0 | — | 484, skip 23, 실패 1 (root) | — | — |

- Windows 수(sqlite 221 · jdbc 484 · Spring 3)와 같다. 멈춤 없음 (15분 감시, 덤프 0). jdbc `SqlolOptionsTest` 5개 세 세트 모두 통과.
- **`MixedRuntimeTest` 반복**: `-Dsqlol.locking=NATIVE` 로 `--rerun` 10회, `JVM` 3회 — 전부 통과 (두 테스트, 본 테스트 0.83~0.95초).
- **fd 확인**: NATIVE 실행 중 테스트 JVM 의 `/proc/<pid>/fd` 를 0.5초마다 봤다. 네 설정의 런타임이 동시에 떠 있어도
  `m.db` fd 는 5개(쓰기 1 + 읽기 줄 4 로 보임), `m.db-shm` fd 는 **1개**로 일정 — 런타임마다 따로 열지 않고 파일 엔트리 하나를 같이 쓴다.
  (fd 가 런타임별로 따로 있었다면 어느 런타임이 자기 fd 를 닫는 순간 그 프로세스의 fcntl 락이 전부 풀렸을 것.)
- **더 센 변형** (`MixedNativeStressProbeTest`, 커밋 안 함): NATIVE 로 네 설정이 커넥션을 각각 20번(쓰기)·40번(읽기) **열고 닫으며**
  이체 1,600건 + 합계 확인 1,600회를 하는 동안, **네이티브 sqlite3 3.55.0 CLI 프로세스**가 같은 DB 에 이체 1,500건과 합계 확인 30회.
  3회 모두 통과: 양쪽 합계가 한 번도 50,000 에서 벗어나지 않았고 `integrity_check` ok. 락이 fd 닫힘으로 풀렸다면 여기서 합계가 깨졌을 것.
- 벤치 (`MemoryModeBenchTest`, JVM 락, 3회 중앙값) — 1차(3.53.1)와 회차 편차 안쪽, 순위 그대로 (공유 모드가 SharedVfs 를 거쳐도 회귀 없음):

| 셀 | 1차 4w+4r tx/s / q/s | 3차 4w+4r tx/s / q/s | 1차 1w+8r tx/s / q/s | 3차 1w+8r tx/s / q/s | 3차 점 조회 µs |
|---|---|---|---|---|---|
| SHARED + DIRECT_BUFFER | 1,888 / 53,199 | 2,006 / 60,195 | 620 / 52,768 | 857 / 59,181 | 12.4 |
| SHARED + HEAP | 2,191 / 54,834 | 1,458 / 59,678 | 707 / 56,754 | 764 / 60,211 | 13.5 |
| PER_CONNECTION + HEAP | 9,690 / 61,240 | 7,731 / 67,530 | 8,844 / 54,273 | 7,478 / 66,307 | 17.6 |

## G. SHARED 1w+8r 쓰기 굶음 — 자료 (고치지 않음)

방법: `StarveProbeTest` (커밋 안 함) — 벤치와 같은 표·같은 쿼리로 writer 1(자동 커밋 INSERT 를 쉬지 않고) + reader N 을
이름 붙인 플랫폼 스레드로 8초 돌리며, 5ms 마다 `ThreadMXBean` 으로 writer(와 reader-0) 스택을 뜬다. 원자 대기 중인 표본은
`memoryAtomicWait32` 아래의 생성 함수 번호(`func_N`)를 링크 산출물(`out/sqlite3-jvmvfs.wasm`)의 `name` 섹션으로 C 함수 이름에 맞췄다
(merge 뒤 번호는 import 하나만큼 +1).

**writer 처리량 (tx/s, 8초)**

| reader 수 | SHARED | PER_CONNECTION | SHARED, `-DSQLITE_ENABLE_MEMORY_MANAGEMENT` 뺀 실험 빌드 |
|---|---|---|---|
| 0 | 6,398 | 6,467 | 6,488 |
| 1 | 3,752 | 5,280 | 6,095 |
| 4 | 520 | 1,422 | 1,546 |
| 8 | **271** | 1,455 | **1,451** |

**SHARED r=8 에서 writer 가 있는 곳** (표본 330)
- 상태: `WAITING` (AQS Condition) 78.8% · `RUNNABLE` 18.2% · `ReentrantLock` 대기 3.0%.
- 맨 위 sqlol 프레임: `PagedMemory.await` 83% — 즉 wasm `memory.atomic.wait32` (게스트 pthread 뮤텍스의 futex 대기).
  `JvmVfsLocks`·`dbGate` 쪽 대기는 거의 없다 (`JvmVfsLocks.shmLock` < 1%).
- 원자 대기의 C 호출 사슬 (`__pthread_mutex_lock`/`pthreadMutexEnter` 아래):
  - `pcache1Fetch < getPageNormal < btreeBeginTrans < sqlite3BtreeBeginTrans` 39.7%
  - `pcache1Fetch < getPageNormal < getAndInitPage < moveToRoot` 19.4%
  - `pcache1Unpin < sqlite3PcacheCleanAll < sqlite3PagerCommitPhaseOne` 8.2%
  - `pcache1Unpin < sqlite3PcacheRelease < btreeReleaseAllCursorPages` 7.3%
  - `pcache1Unpin < … < vdbeCommit` 2.7%, `pcache1Truncate < … pager_end_transaction` 등
- reader-0 도 63~79% 를 같은 곳(`pcache1Unpin`·`pcache1Fetch`·`pcache1Truncate`)에서 기다린다.

**결론 후보 (검증된 사실 + 해석)**
- 사실: writer 는 **pcache1 의 뮤텍스**에서 굶는다. SQLite 는 `SQLITE_ENABLE_MEMORY_MANAGEMENT` 가 정의되면 pcache1 을 무조건
  "통합 캐시(mode-2)" 로 쓴다 (`sqlite3.c` `pcache1Init`: `#if defined(SQLITE_ENABLE_MEMORY_MANAGEMENT) pcache1.separateCache = 0;`).
  그러면 한 SQLite 인스턴스(= SHARED 런타임 하나)의 모든 커넥션이 페이지 캐시 그룹 하나와 그 뮤텍스(LRU) 하나를 같이 쓴다.
  읽기 8개가 점 조회마다 Fetch/Unpin 으로 그 뮤텍스를 잡고 놓으니, 트랜잭션마다 여러 번 잡아야 하는 writer 가 밀린다.
- 실험: build.sh 에서 `-DSQLITE_ENABLE_MEMORY_MANAGEMENT` 만 빼고 다시 빌드하면 (실험용 사본, 저장소엔 안 올림)
  SHARED r=8 writer 가 271 → **1,451 tx/s** 로 PER_CONNECTION(1,455~1,734)과 같아지고, writer 의 원자 대기가 0 이 된다.
  읽기도 15.4k → 16.8k q/s 로 줄지 않는다. PER_CONNECTION 은 인스턴스가 커넥션마다 따로라 원래 이 뮤텍스를 나누지 않는다.
- 그 뒤에 남는 것 (두 모드 같음): writer 의 ~20% 가 `ReentrantLock` 대기 — `JvmVfsLocks.shmLock:115` 와
  `JvmPageCache$CachedFile.write:74` 쪽, 그리고 `HostFiles.sync` (fsync) 22~30%. 1w+8r 이 1w+0r 의 1/4 인 건 이쪽 몫.
- 판단할 것 (Windows 쪽): `ENABLE_MEMORY_MANAGEMENT` 를 빼면 `sqlite3_release_memory()` 가 아무것도 안 한다.
  §17 고정 C 힙(memsys5)의 soft heap limit 이 페이지 캐시를 줄이는 동작이 그 함수·통합 캐시에 기대는지 확인이 필요하다
  (`sqlite3_soft_heap_limit64` 자체는 이 옵션 없이도 동작한다). 다른 길은 옵션은 두고 SHARED 에서만 `SQLITE_CONFIG_PCACHE2` 로 갈라 쓰기 등.
- 1·3차 벤치의 SHARED 1w+8r (620~860 tx/s) 와 이 프로브 수치가 다른 건 writer 부하 모양 차이 (벤치는 INSERT 1,000건을 끝까지, 프로브는 8초간 쉬지 않고).

---

# 4차 (2026-12-21) — `SQLITE_ENABLE_MEMORY_MANAGEMENT` 빼고 재빌드

기준: `duet/linux-verify` d8f14e3 (fast-forward). 이 커밋: build.sh·BUILD.md(§2 목록·§17·**§52**)·wasm·이 절, `JvmVfsRuntime` 주석 한 줄.
결정과 표는 BUILD §52 에 두고, 여기는 검증 기록.

## H2. 재빌드
- 서로 다른 두 경로에서 빌드한 md5 가 같다: `01137d9936cec56b85dc1594200ba1a7` (3차 G 실험 빌드와도 같은 바이트).
- wasm 1,896,268 → 1,894,840 B · 코어 jar 1,788,587 → 1,787,958 B (같은 커밋에서 옛·새 wasm 으로 각각 빌드).
- `disableInterruptPolling` 통과 (생성 클래스의 `checkInterruption()` 본문이 `return`).

## H3. 세 세트 + JDK 21

| 세트 | sqlite (JDK 25) | sqlite (JDK 21) | jdbc (JDK 25) | jdbc (JDK 21) | Spring |
|---|---|---|---|---|---|
| 기본 | 221, skip 18, **실패 1** | 221, skip 20, **실패 1** | 484, skip 23, 실패 1 (root) | 484, skip 23, 실패 1 (root) | 3 통과 |
| NATIVE | 221, skip 18, **실패 1** | — | 484, skip 23, 실패 1 (root) | — | — |
| SHARED | 221, skip 18, **실패 1** | — | 484, skip 23, 실패 1 (root) | — | — |

- **새 실패 (모든 세트·두 JDK)**: `FixedHeapTest` "선형 메모리 - 커넥션 24개 기본 cache_size 동시 스캔·정렬, 고정 풀은 시작 뒤로 커지지 않는다" —
  `query rc=7 (out of memory): SELECT k FROM (SELECT k, b FROM t ORDER BY k) LIMIT 1`. 3차(옛 wasm)에서는 통과했다.
  원인과 경계(풀 16MiB 부터 통과 등)는 BUILD §52. **이 브랜치는 지금 이 테스트 하나가 실패한 상태다** — 고칠 방향은 Windows 쪽 판단.
- 나머지 지정 테스트는 통과: `FixedHeapTest` 의 일관성·큰 할당 2개, `JvmPageCacheTest` 2, `HeapTempStoreTest` 5, `MixedRuntimeTest` 2.
  (`MemoryModeTest` 라는 이름의 테스트는 없다 — 비슷한 이름은 `MemoryModeBenchTest` 뿐이라 H4 에서 돌렸다.)
- 멈춤 없음 (15분 감시, 덤프 0).

## H4. 벤치 — 3차와 나란히

`MemoryModeBenchTest` (JVM 락, 3회 중앙값):

| 셀 | 점 조회 µs 3차 → 4차 | 정렬 20만 ms | 4w+4r tx/s | 4w+4r q/s | 1w+8r tx/s | 1w+8r q/s |
|---|---|---|---|---|---|---|
| SHARED + DIRECT_BUFFER | 12.4 → 11.7 | 963 → 948 | 2,006 → **9,334** | 60,195 → 77,200 | 857 → **10,590** | 59,181 → 73,232 |
| SHARED + HEAP | 13.5 → 13.0 | 1059 → 1040 | 1,458 → **11,775** | 59,678 → 68,644 | 764 → **10,625** | 60,211 → 70,105 |
| PER_CONNECTION + HEAP | 17.6 → 14.6 | 1057 → 1032 | 7,731 → 7,197 | 67,530 → 68,203 | 7,478 → 7,422 | 66,307 → 68,959 |

`StarveProbeTest` (writer 1 + reader N, 8초, 옛·새 wasm 을 같은 때 번갈아 — 3차 표 수치도 함께):

| 설정 | 3차 (옛) | 4차 옛 wasm | 4차 새 wasm |
|---|---|---|---|
| SHARED r=0 | 6,398 | 9,589 | 7,063 |
| SHARED r=1 | 3,752 | 5,269 | 4,832 |
| SHARED r=4 | 520 | 450 | **1,444** |
| SHARED r=8 | 271 | 230 | **1,303** |
| PER_CONNECTION r=0 | 6,467 | 7,368 | 7,336 |
| PER_CONNECTION r=1 | 5,280 | 6,341 | 5,918 |
| PER_CONNECTION r=4 | 1,422 | 2,573 | 2,574 |
| PER_CONNECTION r=8 | 1,455 | 2,469 | 1,641 |
| SHARED 고정 힙 8MiB r=0 | — | 8,247 | 7,848 |
| SHARED 고정 힙 8MiB r=8 | — | 258 | **1,787** |
| PER_CONNECTION 고정 힙 8MiB r=0 | — | 8,058 | 7,965 |
| PER_CONNECTION 고정 힙 8MiB r=8 | — | 2,599 | 2,679 |

- 새 wasm 에서 SHARED writer 의 pcache1 원자 대기가 사라졌다 (고정 힙 r=8 에서 `sqlite3Malloc < sqlite3WalCheckpoint` 0.3% 만).
- 고정 힙 프로브는 NOMEM 없이 끝났다 (writer 재시도 0, 읽기 오류 0) — 커넥션 9개·풀 8MiB 는 견딘다. NOMEM 은 24 커넥션 정렬 부하에서만.
- 회차 편차가 크다 (같은 셀 r=0 이 3차 6,398 / 4차 옛 9,589). 비교는 같은 줄의 옛·새 쌍으로.

프로브 원문: `docs/handoff/duet-probes/StarveProbeTest.kt.txt` (4차판: 고정 힙 셀·오류 집계 추가), `FixedHeapProbeTest.kt.txt` (풀 크기 경계).

# 5차 (2026-12-21) — 3번 실험: 커넥션별 잠금 페이지 캐시 + 고정 힙 캐시 간 회수

기준: `duet/linux-verify` 9624050 (Windows 의 §53·§17 풀 크기 규칙 포함). 브랜치 `duet/pcache2-exp` (실험 — 1번과 비교해 채택 여부 결정).
설계·표는 BUILD §54. 여기는 검증 기록. 모든 측정은 Linux 컨테이너 (CPU 4, JDK 25, JVM 락).

## I1. 판단 순서
1. **실현 가능성**: 가능. 페이지 버퍼는 선형 메모리에 고정(§16 불변식 유지), 다른 캐시에서 푸는 건 pcache.c 가 이미 놓은(clean, nRef 0) 페이지뿐.
2. **MM 복원**: 하지 않았다. 맞춤 pcache 에선 `sqlite3_release_memory` 가 pcache1 그룹만 훑어 아무것도 못 푼다. 같은 일을 할당기 래퍼가 한다.
3. **설계 제약 (Windows 메모)**: 다른 캐시를 비우는 경로는 db 락을 잡지 않는다. 할당기 래퍼는 `mem0.mutex` 를 놓은 뒤에만 회수하고,
   등록부와 다른 캐시는 tryLock 만 쓴다 (기다리는 곳 없음).

## I2. 확인 1 — 24 커넥션 · 풀 8MiB
`FixedHeapProbeTest` (FixedHeapTest 부하, 96 문장), 같은 wasm 에서 `-Dsqlol.pcache=builtin` 으로 pcache1 과 A/B:

| 셀 | pcache1 | 맞춤 캐시 |
|---|---|---|
| SHARED 8MiB 기본 cache_size | 82~91 성공 (4회) | **96/0** (2회) |
| SHARED 8MiB cache 256KiB | 75~96 (4회) | 96/0 |
| SHARED 8MiB cache **64KiB** | **96/0 (3회)** | 96/0 |
| SHARED 12 / 16MiB | 90~96 / 96 | 96 / 96 |
| PER_CONNECTION 8MiB | 96 | 96 |

- **64KiB 재측정 (Windows 요청)**: pcache1 도 3회 모두 통과 → NOMEM 원인은 정렬 버퍼가 아니라 **커넥션들이 쥔 페이지 캐시**.
  그러니 3번(캐시 비우기)으로 이 실패는 다 풀린다. 256KiB × 24 = 6MiB 는 soft limit 과 같아 경계에 걸린다.
- 맞춤 캐시의 회수 통계 (8MiB 한 회): 다른 캐시에서 ~700~930 페이지, ~380~500 회, memsys5 가 NULL 을 준 뒤 재시도로 살린 할당 0
  (전부 soft limit 근처의 선제 회수에서 끝).
- `FixedHeapTest` (이 브랜치에서 8MiB 로 되돌림): 세 세트·JDK 21 모두 "선형 메모리 - 커넥션 24개…" 통과.

## I3. 확인 2 — 성능 (같은 wasm, pcache1 과 번갈아)
`MemoryModeBenchTest` 3회 중앙값 (맞춤 / pcache1):

| 셀 | 4w+4r 쓰기 | 4w+4r 읽기 | 1w+8r 쓰기 | 1w+8r 읽기 | 점 조회 µs |
|---|---|---|---|---|---|
| SHARED + DIRECT_BUFFER | 6,236 / 6,097 | 95,396 / 100,202 | 2,392 / 2,172 | 100,022 / 67,781 | 13.6 / 12.8 |
| SHARED + HEAP | 5,240 / 6,323 | 94,267 / 108,400 | 2,343 / 2,307 | 92,390 / 86,846 | 13.4 / 13.6 |
| PER_CONNECTION + HEAP | 7,144 / 6,867 | 99,577 / 82,024 | 2,611 / 3,086 | 96,429 / 91,382 | 15.3 / 13.4 |

- 첫 판(빈 버퍼 목록 없음)은 SHARED 4w+4r 쓰기가 ~30% 낮았다 (4,967/5,418 vs 7,884/7,666). 버린 페이지 버퍼를 캐시마다 다시 쓰게 한
  뒤로는 회차 편차(같은 셀 4.8~8.0k) 안.
- **"지금 수준" 비교**: SHARED 1w+8r 쓰기는 두 캐시 모두 ~2.3k 로 같다. 4차 표(3ee628b)의 10.6k 와 다른 건 캐시 때문이 아니다 —
  같은 시간에 3ee628b 와 이 브랜치를 번갈아 2회씩 재면:

| 셀 | 3ee628b 1w+8r 쓰기 / 읽기 | 이 브랜치 (9624050 기반) |
|---|---|---|
| SHARED + DIRECT_BUFFER | 8,452 / 40,127 | 2,128 / 85,274 |
| SHARED + HEAP | 6,068 / 43,231 | 1,952 / 86,398 |
| PER_CONNECTION + HEAP | 5,696 / 51,736 | 2,545 / 89,692 |

  §53(JvmPageCache 적중 읽기 무잠금) 뒤 이 기계에서 읽기는 두 배, 쓰기는 1/3~1/4. writer 표본의 ~65% 가 `JvmVfsLocks.shmLock`.

`StarveProbeTest` 쓰기 tx/s 중앙값 (맞춤 3회 / pcache1 4회):

| 설정 | 맞춤 | pcache1 |
|---|---|---|
| SHARED r=0 / 1 / 4 / 8 | 8,451 / 5,627 / 1,989 / 563 | 10,058 / 6,017 / 1,901 / 585 |
| PER_CONNECTION r=0 / 1 / 4 / 8 | 7,804 / 6,765 / 2,434 / 622 | 7,844 / 7,264 / 2,759 / 770 |
| SHARED 고정 8MiB r=0 / 8 | 7,698 / 646 | 8,832 / 668 |
| PER_CONNECTION 고정 8MiB r=0 / 8 | 8,766 / 895 | 8,152 / 908 |

- 회차 편차가 크다 (같은 셀 SHARED r=0 이 7.1~10.6k). 첫 판은 SHARED 고정 8MiB r=8 에서 1,599·1,766 이 나왔지만 최종판에선 재현되지 않았다.
- 고정 힙 셀에서 회수 경로가 쓰기를 깎지 않는다. 쓰기 대기는 두 캐시 모두 shm 락 (pcache 대기는 표본에 없음).

## I4. 확인 3 — 세 세트 + JDK 21

| 세트 | sqlite (JDK 25) | sqlite (JDK 21) | jdbc (JDK 25) | jdbc (JDK 21) | Spring |
|---|---|---|---|---|---|
| 기본 | 221, skip 18, 실패 1 | 221, skip 20, 실패 1 | 484, skip 23, 실패 1 (root) | 484, skip 23, 실패 1 (root) | 3 통과 |
| NATIVE | 221, skip 18, 실패 1 | — | 484, skip 23, 실패 1 (root) | — | — |
| SHARED | 221, skip 18, 실패 1 | — | 484, skip 23, 실패 1 (root) | — | — |

sqlite 의 실패 1 은 모두 `FixedHeapTest` "일관성 - 작은 고정 풀에서 동시 쓰기와 읽기, 체크포인트 반복" 의 5분 시간 초과 — 아래 I5.
캐리어 24개로 주면 이 브랜치에서도 기본 5.8초·SHARED 1.2초에 통과 (3개 테스트 모두). 멈춤 감시(15분) 덤프 0.

## I5. 9624050 의 일관성 테스트 멈춤 (Linux, 3번과 무관) — Windows 에 넘길 자료
- **재현**: 손대지 않은 9624050 에서 그 테스트 하나만 돌려도 5분 시간 초과 (기본 세트 JDK 25·21, NATIVE, SHARED, pcache1·맞춤 캐시 전부).
  3ee628b 에서는 3.8초에 통과. 둘 사이 코드 차이는 §53 (JvmPageCache) 뿐.
- **멈춘 모습** (시작 100초 뒤 가상 스레드 덤프 `duet-probes/5차-consistency-hang-9624050.txt`): 읽기 4개는 RUNNABLE (`sqlite3_step` 안),
  쓰기 하나는 `wal_checkpoint(RESTART)` → `sqlite3WalCheckpoint` → `btreeInvokeBusyHandler` → `sqliteDefaultBusyCallback` 에서 sleep,
  다른 쓰기는 `BEGIN IMMEDIATE` → `btreeBeginTrans` 에서 같은 busy sleep. 다른 표본에선 쓰기가 `JvmVfsLocks.shmLock` 파일별 락에서 대기.
- **yield 로는 안 풀린다**: 그 테스트만 `yieldEveryOps = 1000` 으로 바꿔도 시간 초과.
- **캐리어 수로는 풀린다**: `-Djdk.virtualThreadScheduler.parallelism=24` (Windows 기계의 스레드 수) 면 yield 없이 11초에 통과.
- **추정 원인** (덤프와 위 두 실험에서 나온 것, 코드로 증명하지 않음): 이 기계는 CPU 4 → 캐리어 4. RESTART 체크포인트는 읽기 슬롯이
  한꺼번에 비는 순간이 있어야 끝나는데, 캐리어가 모자라면 읽기가 트랜잭션 중간에 내려간 채(읽기 슬롯을 쥔 채) 기다린다. yield 는
  그런 상태를 더 만들 뿐이다. §53 전에는 읽기가 페이지 캐시 락에서 짧게 막혔다 금방 트랜잭션을 끝내 틈이 났던 것으로 보인다.
  Windows(24 스레드)에서 안 드러난 이유도 캐리어 수로 설명된다.
- 고치지 않았다 (shm 락·§53 은 Windows 쪽). 테스트 기대를 바꿀지(예: RESTART 대신 PASSIVE, 또는 읽기 루프에 쉼), 라이브러리를 바꿀지는 그쪽 판단.

## I6. 남은 것
- **채택됨 (사용자 선택, 3번)**: §17 풀 크기 규칙과 `SqliteOptions` KDoc 을 8MiB 기준으로 되돌리고 `-Dsqlol.pcache=builtin` 스위치를 뺐다.
  다시 돌린 기본 세트: sqlite 221 (JDK 25·21), jdbc 484 (25·21), Spring 3 — 실패는 위와 같은 일관성 시간 초과·root 전용뿐.
- 프로브 원문: `duet-probes/FixedHeapProbeTest.kt.txt` (5차판: 64KiB 셀, 회수 통계), `StarveProbeTest.kt.txt` (그대로).

# 6차 (2026-12-21) — §55·§56 Linux 재확인 (4 vCPU, 기본 캐리어)

기준: `duet/linux-verify` 3506544. 코드는 그대로, 자료만. 컨테이너 CPU 4 → 가상 스레드 캐리어 4 (옵션 안 줌).

## J1. 세 세트 + JDK 21 — I5 해소

| 세트 | sqlite (JDK 25) | sqlite (JDK 21) | jdbc (JDK 25) | jdbc (JDK 21) | Spring |
|---|---|---|---|---|---|
| 기본 | 221, skip 18, **실패 0** | 221, skip 20, **실패 0** | 484, skip 23, 실패 1 (root) | 484, skip 23, 실패 1 (root) | 3 통과 |
| NATIVE | 221, skip 18, **실패 0** | — | 484, skip 23, 실패 1 (root) | — | — |
| SHARED | 221, skip 18, **실패 0** | — | 484, skip 23, 실패 1 (root) | — | — |

- `FixedHeapTest` 일관성 테스트가 **옵션 없이** 통과: 기본 10.9초 (JDK 21 5.7초), NATIVE 10.7초, SHARED 0.9초 (5차: 5분 시간 초과).
  24 커넥션 8MiB 테스트도 5.5~8.6초에 통과. 멈춤 감시(15분) 덤프 0.
- jdbc 실패 1 은 이전과 같은 root 전용 `ConnectionTest.failsOpenDatabaseNoCreateUnavailablePath`.

## J2. `VtYieldBenchTest` (`-Dsqlol.bench=true`, 캐리어 4) — 2회씩

| | JDK 25 1회 | JDK 25 2회 | JDK 21 1회 | JDK 21 2회 |
|---|---|---|---|---|
| N=0 writer 1200건 | 20.5초 | **30초에 300건** | **30초에 433건** | **30초에 586건** |
| N=10000 | 369ms | 530ms | 363ms | 309ms |
| N=1000 | 405ms | 263ms | 294ms | 174ms |
| N=100 | 346ms | 270ms | 196ms | 355ms |

10만 행 스캔 1건 (플랫폼 / 가상, ms):

| N | JDK 25 1회 | JDK 25 2회 | JDK 21 1회 | JDK 21 2회 |
|---|---|---|---|---|
| 0 | 255 / 246 | 227 / 261 | 216 / 204 | 220 / 224 |
| 10000 | 239 / 246 | 232 / 284 | 211 / 233 | 205 / 215 |
| 1000 | 229 / **312** | 238 / **294** | 214 / **251** | 214 / 225 |
| 100 | 223 / 476 | 264 / 509 | 215 / 390 | 200 / 369 |

- N=0 은 4 vCPU 에서 writer 가 멈추고 (JDK 21 도 기본값 0 이면 멈춘다), N=1000 이면 0.2~0.4초에 끝난다 — Windows 재현과 같은 결과.
- **비용은 Windows 의 ±4% 보다 크게 나온 회차가 있다**: 가상 스레드 스캔이 N=1000 에서 N=0 대비 JDK 25 +27% / +13%, JDK 21 +23% / +0%.
  회차 편차가 커서 한 줄 측정으로는 확정 못 함. 플랫폼 스레드 줄은 N 과 무관 (예상대로). N=100 은 +60~85%.
- 출력의 "양보 N회" 가 모든 줄에서 0 이다 — 양보는 분명히 일어나는데(N=0 대비 writer 가 풀림) 계수가 안 오르는 것으로 보여,
  진단 계수기가 연결이 안 된 것 같다 (코드는 안 봄, Windows 쪽 확인 거리).

## J3. `MemoryModeBenchTest` (JVM 락, 3회 중앙값) — 기본 `yieldEveryOps` 1000

| 셀 | 점 조회 µs 5차 → 6차 | 정렬 20만 ms | 4w+4r 쓰기 tx/s | 4w+4r 읽기 q/s | 1w+8r 쓰기 tx/s | 1w+8r 읽기 q/s |
|---|---|---|---|---|---|---|
| SHARED + DIRECT_BUFFER | 13.6 → 12.5 | 969 → 960 | 6,236 → 6,374 | 95,396 → 73,144 | 2,392 → 2,529 | 100,022 → 76,199 |
| SHARED + HEAP | 13.4 → 12.7 | 1067 → 1035 | 5,240 → 6,412 | 94,267 → 103,254 | 2,343 → 2,436 | 92,390 → 92,669 |
| PER_CONNECTION + HEAP | 15.3 → 13.9 | 1019 → 1038 | 7,144 → 6,932 | 99,577 → 97,070 | 2,611 → 2,640 | 96,429 → 100,454 |

(5차 열 = 5차 I3 의 "맞춤 캐시" 열, 같은 9624050 계열.) 기본값 1000 이 처리량을 깎지 않는다 — 전부 회차 편차 안.
1w+8r 쓰기는 여전히 ~2.5k 로, 3ee628b(§53 전)의 6~8.5k 로 돌아오지는 않는다 (그 차이는 이번 고침의 대상이 아님 — 5차 I3 참고).

# 7차 (2026-12-21) — 09e6267 (`yieldEveryOps` 기본 10000) Linux 재확인

기준: `duet/linux-verify` 09e6267. 코드는 그대로, 자료만. CPU 4 → 캐리어 4 (옵션 안 줌).

## K1. 세 세트 + JDK 21

| 세트 | sqlite (JDK 25) | sqlite (JDK 21) | jdbc (JDK 25) | jdbc (JDK 21) | Spring |
|---|---|---|---|---|---|
| 기본 | 221, skip 18, 실패 0 | 221, skip 20, **실패 1** | 484, skip 23, 실패 1 (root) | 484, skip 23, 실패 1 (root) | 3 통과 |
| NATIVE | 221, skip 18, 실패 0 | — | 484, skip 23, 실패 1 (root) | — | — |
| SHARED | 221, skip 18, 실패 0 | — | 484, skip 23, 실패 1 (root) | — | — |

- **JDK 21 에서 `FixedHeapTest` 일관성 테스트가 다시 5분 시간 초과.** 그 테스트만 따로 반복: JDK 21 3회 중 2회 시간 초과
  (통과 1회 1.7초) → 세트 포함 **4회 중 3회**. JDK 25 는 세트 3회 + 따로 3회 모두 통과 (2.0·17.7·7.0초, 세트에선 6.1초 등).
- 6차(기본 1000)에선 JDK 21 도 통과했다 (5.7초). 10000 으로 올리며 JDK 21 의 `Thread.yield()` 경로로는 이 부하를 못 풀게 된 것으로 보인다.
  이 테스트의 읽기는 `SELECT sum(bal)` (2000행) 라 쿼리당 VM 명령이 1만 안팎 → 10000 이면 쿼리당 양보가 0~1회뿐.
- 덤프 (`duet-probes/7차-consistency-hang-jdk21-09e6267.txt`, JDK 21.0.13, 시작 232초 뒤): 5차 I5 와 같은 모습 —
  쓰기 하나는 `wal_checkpoint(RESTART)` → `sqliteDefaultBusyCallback` 에서, 다른 하나는 `BEGIN IMMEDIATE` → busy 잠
  (`VirtualThread.sleepNanos`), 읽기 4개는 `sqlite3_step` 안에서 실행 중.

## K2. `VtYieldBenchTest` (`-Dsqlol.bench=true`) — 양보 계수 고친 판

| | JDK 25 | JDK 21 |
|---|---|---|
| N=0 writer 1200건 | 30초에 301건 | 961ms (이번 회차는 풀림 — 6차 2회는 30초에 433·586건) |
| N=10000 | 373ms, 양보 28회 | 376ms, 양보 38회 |
| N=1000 | 221ms, 양보 225회 | 258ms, 양보 368회 |
| N=100 | 315ms, 양보 2,743회 | 399ms, 양보 4,990회 |

10만 행 스캔 1건 (플랫폼 / 가상 ms, 양보 회/건): N=0 219/218 (0) · 226/218 (0), **N=10000 219/228 (53) · 205/213 (53)**,
N=1000 226/261 (536) · 213/247 (536), N=100 216/482 (5,363) · 233/402 (5,363) — 왼쪽 JDK 25, 오른쪽 JDK 21.
- N=10000 스캔 비용: JDK 25 **+4%**, JDK 21 **−2%** (노이즈 안). 계수는 이제 오른다.
- 이 벤치(읽기 4 + 쓰기 4)에선 10000 으로도 writer 가 두 JDK 모두 풀린다 — 일관성 테스트와 다른 점은 읽기 쿼리 하나의 길이.

# 8차 (2026-12-21) — 5a84240 (§57: 모든 JDK 에서 `parkNanos(1)` 양보) Linux 재확인

기준: `duet/linux-verify` 5a84240. 코드는 그대로, 자료만. CPU 4 → 캐리어 4 (옵션 안 줌), `yieldEveryOps` 기본 10000.

## L1. 세 세트 + JDK 21 — 7차의 JDK 21 멈춤 해소

| 세트 | sqlite (JDK 25) | sqlite (JDK 21) | jdbc (JDK 25) | jdbc (JDK 21) | Spring |
|---|---|---|---|---|---|
| 기본 | 221, skip 18, 실패 0 | 221, skip 20, **실패 0** | 484, skip 23, 실패 1 (root) | 484, skip 23, 실패 1 (root) | 3 통과 |
| NATIVE | 221, skip 18, 실패 0 | — | 484, skip 23, 실패 1 (root) | — | — |
| SHARED | 221, skip 18, 실패 0 | — | 484, skip 23, 실패 1 (root) | — | — |

- `FixedHeapTest` 일관성 테스트: 세트 안에서 JDK 25 6.2초 · JDK 21 18.0초 · NATIVE 6.4초 · SHARED 1.1초.
  따로 반복: **JDK 21 5회 모두 통과** (1.9 · 8.1 · 13.9 · 18.5 · 7.9초 — 7차는 4회 중 3회 시간 초과), JDK 25 3회 모두 통과 (2.1 · 2.3 · 7.5초).
- 멈춤 감시(15분) 덤프 0. jdbc 실패 1 은 이전과 같은 root 전용 테스트.

## L2. `VtYieldBenchTest` (`-Dsqlol.bench=true`)

| | JDK 25 | JDK 21 |
|---|---|---|
| N=0 writer 1200건 | 2,279ms (이번 회차는 풀림) | 811ms (이번 회차는 풀림) |
| N=10000 | 445ms, 양보 29회 | 499ms, 양보 38회 |
| N=1000 | 332ms, 양보 298회 | 423ms, 양보 387회 |
| N=100 | 366ms, 양보 2,793회 | 379ms, 양보 2,883회 |

10만 행 스캔 1건 (플랫폼 / 가상 ms, 양보 회/건) — 왼쪽 JDK 25, 오른쪽 JDK 21:
N=0 271/255 (0) · 240/224 (0), **N=10000 263/263 (53) · 240/241 (53)**, N=1000 263/329 (536) · 246/286 (536), N=100 266/536 (5,363) · 239/500 (5,363).
- N=10000 가상 스레드 스캔 비용 (N=0 대비): JDK 25 **+3%**, JDK 21 **+8%** (7차 JDK 21 은 `Thread.yield()` 로 −2% — `parkNanos(1)` 로 바꾸며 조금 늘었다, 한 회차).
- N=0 이 이번엔 두 JDK 모두 끝까지 갔다 — 6·7차에선 30초에 300~586건으로 멈췄다. 회차마다 갈리는 부분이라 기본값 10000 의 근거는 그대로.

# 인계: Linux(Duet) 검증 + wasm 재빌드 작업

- 브랜치: `duet/linux-verify` (`native-locking` 에서 땀). 결과는 이 브랜치에 커밋·푸시.
- Windows 쪽(원 세션)은 같은 시기에 `native-locking` 에서 **jdbc 모듈**(리뷰 수정 이식, URL 옵션)을 고친다 —
  아래 B 는 코어(`SqliteOptions`·`JvmVfsRuntime`·`SqliteDataSource`)를 건드리므로 끝나면 `native-locking` 위로 rebase.
- 배경: `modules/sqlite/BUILD.md` §38–§46. 핵심만:
  - 기본값 = `MemoryMode.PER_CONNECTION` + `LinearMemory.HEAP` (§44, Windows 벤치 근거)
  - `Locking.JVM`(기본) / `Locking.NATIVE`(네이티브 sqlite3 와 같은 DB 를 같이 씀, fcntl 바이트·`-shm` 매핑) (§32, §41, §43)
  - Java 21 지원: 코어 = Multi-Release jar (21 기본본 + `META-INF/versions/22`), jdbc 도 바이트코드 21 (§39, §46)
  - `SqliteOptions.executor` — 정렬 보조 스레드 + NATIVE `-shm` 매핑 (§45)

## A. Linux 검증 (우선)

Windows 11 에서는 전부 통과했다. POSIX 고유 경로를 Linux 에서 확인하는 것이 목적.

```sh
./gradlew :modules:sqlite:test :modules:sqlite:test21 :modules:sqlite-jdbc:test :modules:sqlite-jdbc:test21 :test --continue
./gradlew :modules:sqlite:test :modules:sqlite-jdbc:test --rerun --continue -Dsqlol.locking=NATIVE
./gradlew :modules:sqlite:test :modules:sqlite-jdbc:test --rerun --continue -Dsqlol.memoryMode=SHARED
```

- JDK 21·25 툴체인 필요 (foojay 자동 받기 가능). 네이티브 상호운용 테스트는 `sqlite3` CLI 가 PATH 에 있거나 `-Dsqlol.sqlite3=/path/sqlite3`.
- Windows 기준 수: sqlite 201 (skip 17, JDK 21 은 19) / jdbc 473 (skip 23, JDK 21 동일) / Spring 앱 3. NATIVE 도 같은 수.
- 특히 볼 것 (POSIX 에서만 다른 길):
  - `HostFilesTest`, `NativeLocking*Test` — fcntl 락 (fd 하나만 닫혀도 프로세스 락 전부 해제되는 함정을 피하는 구조인지), DMS 절단(`setLength(0)`)
  - `DbOwnerLock` — POSIX 는 `fileKey`(inode) 재검증 경로 (Windows 는 토큰 왕복이라 이 길을 못 탔다)
  - `CrashRecoveryTest` — kill -9 후 재오픈 (Windows 는 락이 비동기로 풀려 재시도 루프가 있음)
  - JDK 21 의 `-shm` 매핑 해제 = `sun.misc.Unsafe.invokeCleaner` (`ShmMapping.immediateRelease()`)
  - `GuestThreadsTest` NATIVE 매핑·인터럽트 테스트
- 벤치 (§44 표와 순위가 같은지):
  ```sh
  for i in 1 2 3; do for lk in JVM NATIVE; do
    ./gradlew :modules:sqlite:test --tests '*MemoryModeBenchTest*' --rerun -Dsqlol.bench=true \
      -Dsqlol.benchCells=SHARED:DIRECT_BUFFER,SHARED:HEAP,PER_CONNECTION:HEAP -Dsqlol.locking=$lk
  done; done
  ```
  결과 줄은 테스트 XML 의 system-out 에 `[mode ...]` 로 찍힌다. 3회 중앙값.
- 실패하면: 고칠 수 있으면 고치고(BUILD.md 에 §47 로 기록), 판단이 필요하면 원인·재현만 남긴다.

## B. wasm 재빌드가 필요한 일 (wasi-sdk 가 있는 Linux 에서)

Windows 에는 wasi-sdk 가 없어 못 한다. `modules/sqlite/wasm-lib/build.sh` (WASI_SDK = wasi-sdk 34, WASM_MERGE = binaryen 134, §30).

1. **정적 링크 확장 이식** — 보관 태그 `archive/wasmgc-bridge` 의 커밋 `bcba2d7`
   (`git show bcba2d7`): `wasm-lib/ext/{csv.c,uuid.c,jvm_ext.c,gen_ext_misc.sh}` (gen_ext_misc.sh 가 `sqlite-amalgamation/shell.c` 에서
   ext/misc — regexp·decimal·ieee754·sha3·sha1·uint·base64·base85·series — 를 뽑는다), `SqliteOptions.extensions`, `StaticExtensionsTest`.
   그 뒤 HEAD 는 스레드 빌드 하나로 통합(§36)·전문화 모듈 제거·wal-index 교체(§41)가 있었으니 그대로 cherry-pick 되지 않는다 — 의도만 옮길 것.
   `259a0be` 의 "정적 확장을 전문화 모듈에도 링크" 부분은 전문화 모듈이 없어졌으니 불필요.
2. **수학 함수 등 컴파일 옵션** — jdbc 테스트 중 `assumeMathFunctions`·`getCompileOptions` 로 건너뛰는 것들이 무엇을 요구하는지 보고
   (`SQLITE_ENABLE_MATH_FUNCTIONS` 등) 켤 만하면 켠다. jar 크기 변화(현재 코어 1.70MB)를 BUILD.md 에 기록.
3. 재빌드한 `chicory-aot/sqlite3-jvm.wasm` 을 커밋하고 A 의 테스트를 다시.

## 결과 보고

`docs/handoff/duet-linux-results.md` 에 환경(배포판·커널·JDK·sqlite3 버전), A 의 테스트 수·실패, 벤치 중앙값 표, B 진행 상황을 적어 이 브랜치에 푸시.

---

# 2차 (2026-12-20) — `native-locking` 최신 기준 (§48 + §49)

1차 결과(§47)는 `native-locking` 에 merge 됐다 (`100a553`, §48 = Windows 쪽 6a201bc 회귀 수정 + JDBC `sqlol.*` 옵션).
`duet/linux-verify` 를 그 커밋으로 맞춰 두었다 — `git pull` 하면 된다. 결과는 `duet-linux-results.md` 에 "2차" 절로.

## C. §48 Linux 검증

A 와 같은 세 세트(기본·`-Dsqlol.locking=NATIVE`·`-Dsqlol.memoryMode=SHARED`) + JDK 21. Windows 수: sqlite 215 · jdbc 482 · Spring 3, 실패 0.
특히 볼 것 (§48 에서 바뀐 곳, Windows 에서만 돌려 봤다):
- `BusyRetryTest` (BUSY 재시도가 1초 창) · `MemoryWaitNotifyTest` (wait/notify generation) · `WalIndexReuseTest`
- `JvmPageCacheTest`·`FixedHeapTest` "일관성 …" — Windows 에서 RESTART 체크포인트가 busy_timeout(5초)을 넘겨 BUSY 가 났던 테스트.
  지금은 테스트가 BUSY 에서 다시 한다. Linux 에서 몇 번 다시 하는지 궁금하면 `BUSY/PROTOCOL 지속` 메시지에 시도 수·경과 시간이 찍힌다.
- jdbc `FileUriTest` (POSIX `file:///tmp/...`·퍼센트 인코딩) · `SqlolOptionsTest` (NATIVE 는 `-shm` 파일이 디스크에 생기는지로 확인)
- 멈춤 주의: 테스트가 실패한 뒤 풀의 `shutdownNow()` 가 wasm 안의 스레드를 인터럽트하면 `close()` 가 영원히 기다릴 수 있다
  (Windows 에서 두 번 겪음, BUILD §48 "BUSY 창이 드러낸 것"). 테스트 태스크마다 시간 제한을 두고, 멈추면 `jcmd <pid> Thread.dump_to_file`
  을 남겨 달라. 이 문제는 Windows 쪽이 지금 고치는 중 (아래 E).

## D. wasm 다듬기 (1차 결과의 "남은 것")

1. `build.sh` 끝에 `wasm-tools strip` — 저장소 wasm 의 `.debug_*`(~140 KB) 제거, 빌드 경로에 따른 바이트 차이 없애기.
   AOT 결과(코어 jar)는 그대로여야 한다 — 전후 jar 크기·테스트 수 기록.
2. 재빌드한 wasm 커밋 후 C 를 다시.

## E. 인터럽트 (§49, 올라왔다 — 이 브랜치에 포함)

스레드 인터럽트가 wasm 을 중간에 끊지 않는다: 생성 코드의 `checkInterruption()` 을 빌드 때 비우고(`generateWasmAot` 의
`disableInterruptPolling`), progress handler 가 인터럽트를 보면 문장을 `SQLITE_INTERRUPT` 로 끝낸다. 자세한 건 BUILD §49.
- C 의 세 세트에 `InterruptTest` (SHARED·PER_CONNECTION) · jdbc `InterruptJdbcTest` · `GuestThreadsTest` 가 들어 있다.
  이제 C 에서 말한 멈춤은 나오지 않아야 한다 — 나오면 스레드 덤프를 남겨 달라 (그게 가장 중요한 결과).
- D 로 wasm 을 재빌드하면 생성 클래스가 다시 만들어지므로 `disableInterruptPolling` 이 그대로 통과하는지(빌드 실패 없이) 확인.
- Windows 수: sqlite 219 · jdbc 484 · Spring 3 (JDK 25·21, NATIVE), 실패 0.

---

# 3차 (2026-12-20) — §51 (파일마다 조정 상태 하나, 런타임은 커넥션 옵션대로)

2차(9b0d4da, §50 strip·재현 빌드)는 `native-locking` 에 merge 됐다 (`e97832a`) — rebase 는 필요 없다. `duet/linux-verify` 를
그 커밋으로 맞춰 두었으니 `git pull` (fast-forward) 하면 된다. 결과는 `duet-linux-results.md` 에 "3차" 절로.

## F. §51 Linux 검증

세 세트(기본·NATIVE·SHARED) + JDK 21. Windows 수: sqlite 221 · jdbc 484 · Spring 3, 실패 0 (merge 뒤 strip 된 wasm 으로).
§51 에서 바뀐 것: `SharedVfs` 가 모든 메모리 모드에서 파일마다 하나가 되고, 공유 모드 런타임도 그것을 쓴다. 특히 볼 것:
- `MixedRuntimeTest` — 공유/커넥션별 × HEAP/DIRECT 네 설정이 한 파일에 동시에 쓰고 읽는다 (합계 불변·integrity_check).
  NATIVE 락에서는 POSIX fcntl 의 "fd 하나 닫으면 그 프로세스의 락이 다 풀림" 규칙과 부딪히지 않는지가 핵심 —
  런타임이 여럿이어도 락은 `SharedVfs.locks` 하나(+`ProcessLocks` 하나)를 거쳐야 한다. 반복해서(`--rerun` 10회 정도) 돌려 달라.
- jdbc `SqlolOptionsTest` "같은 파일 - 런타임 옵션은 커넥션마다 달라도 되고…"
- 기본 모드의 벤치 1~2개를 2차와 비교 (공유 모드 런타임의 락·wal-index 가 이제 SharedVfs 를 거친다 — 회귀가 없어야 한다).

## G. (선택) SHARED 1w+8r 쓰기 굶음

1차에서 본 SHARED 모드 1 writer + 8 readers 의 쓰기 ~700 tx/s 굶음 — 원인 후보를 좁힐 자료: writer 가 기다리는 곳
(스레드 덤프 몇 장 — `PagedMemory.await`/`JvmVfsLocks`/`dbGate` 중 어디인지), PER_CONNECTION 같은 조건과의 비교.
고치지는 말고 자료만 — Windows 쪽에서 본다.

---

# 4차 (2026-12-21) — SHARED 쓰기 굶음 고치기: `SQLITE_ENABLE_MEMORY_MANAGEMENT` 빼기

3차 G 의 결론을 받아들인다 (Windows 쪽 판단). 이 옵션이 하는 일은 둘이다:
1. pcache1 을 통합 캐시(mode-2)로 고정 → SHARED 런타임의 모든 커넥션이 LRU 뮤텍스 하나를 같이 씀 (굶음의 원인).
2. `sqlite3_release_memory()` 를 켠다 → soft heap limit 을 넘을 때 malloc 알람이 **다른 커넥션의** 캐시 페이지까지 풀어 준다.

우리가 기대는 건 §17 고정 C 힙(memsys5)의 soft limit 뿐인데, 그 핵심 동작은 옵션 없이도 남는다:
`sqlite3_soft_heap_limit64` → `mem0.nearlyFull` → `pcache1UnderMemoryPressure()` 가 `sqlite3HeapNearlyFull()` 를 보고
**자기 캐시의** LRU 페이지를 재활용한다 (`pcache1FetchStage2`). 잃는 건 2 (다른 커넥션 캐시를 비워 주기) 뿐이고, 커넥션별 캐시는
`cache_size` 로 묶여 있으며 풀이 진짜로 차면 지금처럼 그 문장만 SQLITE_NOMEM. 네이티브 SQLite 기본 빌드도 이 옵션이 없다.
Windows 에는 wasi-sdk 가 없어 재빌드를 Duet 이 맡는다.

## H. 재빌드와 확인

1. `build.sh` 의 `-DSQLITE_ENABLE_MEMORY_MANAGEMENT` 삭제, BUILD.md 144행 근처 플래그 목록과 1056행(§17 "압박 시 동작")의
   "`ENABLE_MEMORY_MANAGEMENT` 의 `sqlite3_release_memory`" 를 위 설명대로 고친다. 새 절은 **§52** (Windows 쪽은 §53 부터 쓴다).
2. 재빌드 → 재현 빌드 md5·wasm/jar 크기 기록, `disableInterruptPolling` 통과 확인.
3. 세 세트 + JDK 21 전체. 특히 `FixedHeapTest`·`JvmPageCacheTest` (고정 힙 압박 — NOMEM 이 새로 나오면 그게 가장 중요한 결과),
   `MemoryModeTest`, `MixedRuntimeTest`.
4. 벤치: `StarveProbeTest` r=0/1/4/8 (SHARED·PER_CONNECTION) 과 `MemoryModeBenchTest` 3회 중앙값 — 3차 표와 나란히.
   고정 힙 셀(`fixedHeapMiB`)이 있으면 그것도 (캐시 재활용이 커넥션 안에서만 일어나도 처리량이 버티는지).
5. 결과 문서 "4차" 절, wasm·build.sh·BUILD.md 를 한 커밋으로 `duet/linux-verify` 에 푸시.

남은 ~20% (`JvmVfsLocks.shmLock`·`JvmPageCache$CachedFile.write` 의 ReentrantLock, fsync) 는 Windows 쪽에서 본다 — 손대지 말 것.

---

# 6차 (2026-12-21) — 5차 I5 멈춤: 원인과 고침 (§55·§56), Linux 재확인

5차 결과 잘 받았다. 맞춤 페이지 캐시(§54)는 `39849b6` 그대로 기본이 됐다. I5(일관성 테스트 4 vCPU 멈춤)는 Windows 에서
`-Djdk.virtualThreadScheduler.parallelism=4` 로 재현해 원인을 잡았다.

- 원인: 가상 스레드 캐리어 굶음. 쉬지 않는 읽기 가상 스레드 4개가 캐리어 4개를 다 쥐고, busy handler 에서 잠든 쓰기가 깨어나도
  올라탈 캐리어가 없다 (busy_timeout 도 그 잠이 끝나야 센다). §53 은 원인이 아니고 원래 있던 걸 드러냈을 뿐.
- `yieldEveryOps = 1000` 도 안 풀렸던 이유: **JDK 25+ 에서 `Thread.yield()`/`sleep(0)` 은 타이머로 깬 가상 스레드에 차례를 안 넘긴다.**
  `LockSupport.parkNanos(1)` 은 넘긴다 (순수 Java 재현: 캐리어 4 + 회전 4, sleep(10) 깨어남 3초 — JDK 21 yield 190 / JDK 25·26 yield 0 /
  parkNanos(1) 295). JDK 21 은 yield 로 된다.
- 고침 (§55, `6618371`): `JvmVfsRuntime.vtYield()` — JDK 25+ `parkNanos(1)`, 21 `Thread.yield()`.
  gradle test 가 `-Djdk.virtualThreadScheduler.parallelism` 을 테스트 JVM 에 넘긴다.
- 기본값 (§56, 이번 커밋): `SqliteOptions.yieldEveryOps` 기본 **0 → 1000**. 진행 콜백은 원래도 인터럽트 확인(§49)으로 1000 명령마다
  불렸으므로 플랫폼 스레드 비용은 없음 (양보는 `isVirtual` 일 때만). Windows `VtYieldBenchTest`: JDK 25 캐리어 4 에서 N=0 은
  writer 30초에 135/1200, N=1000 은 450ms. 10만 행 스캔 비용은 ±4% (노이즈). 일관성 테스트는 이제 옵션 지정 없이 기본값으로 돈다.
- Windows 결과: sqlite 221 (25·21)·jdbc 484 (25·21)·Spring 3·NATIVE 221/484 모두 실패 0. 캐리어 4 로 `FixedHeapTest` 3/0 (28초).

## I. Linux 재확인 (4 vCPU 그대로, 기본 캐리어)

1. `git pull` (이번 커밋 포함).
2. 세 세트 + JDK 21 전체 — 특히 `FixedHeapTest` 일관성 테스트가 **아무 옵션 없이** 통과하는지 (I5 해소 확인).
3. 벤치: `VtYieldBenchTest` (`-Dsqlol.bench=true`) JDK 25·21 각 1회 — 4 vCPU 에서 N=0 이 멈추고 N=1000 이 풀리는지, 비용 줄.
   가능하면 `MemoryModeBenchTest` 3회 중앙값을 5차 표와 나란히 (기본값 1000 이 처리량을 깎지 않는지).
4. 결과 문서 "6차" 절로 `duet/linux-verify` 에 푸시. 코드는 고치지 말고 자료만.

---

# 9차 (2026-12-21) — §58 WAL 프레임 쓰기 합치기, Linux 재측정

8차 결과 잘 받았다 (JDK 21 멈춤 해소 확인). 그 뒤 Windows 에서 SHARED 1w+8r 쓰기(~2.5k tx/s)를 조사했다 — BUILD §58.

- `StarveProbeTest` 의 5ms 스택 표본(ThreadMXBean)이 CPU 가 모자랄 때 결과를 크게 왜곡한다 (CPU 4개에 묶어 재현: 5ms 표본이면
  쓰기 120~535 tx/s·쓰기 CPU 4~6%, 1초 표본이면 2.1~3.7k·31~42%). 그래서 5차의 "writer 표본 65% 가 `shmLock`" 은 근거로 쓰기 어렵다.
- 실제로는 쓰기가 CPU 몫(바쁜 스레드 9개 / CPU 4개 ≈ 44%)을 받고, 처리량은 트랜잭션당 CPU 가 가른다. §53 전에 빨랐던 건 읽기가 락에서
  멈춰 CPU 를 덜 썼기 때문. 네이티브(Python sqlite3, 프로세스 9개 CPU 4개 고정)는 같은 부하에서 쓰기 ~10k tx/s.
- 고침: `HostFiles.write` 가 `-wal` 의 페이지 쓰기를 들고 있다가 바로 앞 헤더(24B)와 한 번에 쓴다 (프레임당 seek+write 4번 → 2번).
  Windows 트랜잭션당 CPU 34µs → 30µs (~-11%).

## M. Linux 재측정 (4 vCPU, 기본 캐리어)

WAL 프레임 쓰기 합치기(17cd950)는 SQLite 쓰기 순서(페이지 먼저, 헤더 나중)를 어겨 `native-locking` 에서 되돌렸다 (BUILD §58).
코드는 `wal-frame-combine` 브랜치에 따로 있다. 이 브랜치 HEAD 의 `HostFiles` 는 4a388ad 와 같다.

1. `git pull`.
2. 세 세트 + JDK 21 전체.
3. (선택) `WriterProfileBenchTest` (`-Dsqlol.bench=true`) — 이 브랜치 HEAD 와 `origin/wal-frame-combine` 을 같은 때 번갈아 2회씩:
   tx/s, **트랜잭션당 CPU**, "자기 시간(분류)" 줄. Linux 에서 합치기 효과가 얼마인지 기록용 (채택 여부와 무관).
   **함수 쪼개기 비교 (BUILD §59, 이번에 가장 알고 싶은 것)**: `WriterProfileBenchTest` 와 `MemoryModeBenchTest` 를
   `-Psqlol.methodSplitting=false` 와 기본(켬, 6600)으로 번갈아 2회씩, JDK 25 와 21 (`test21`) 에서. 값을 바꿀 때마다 `./gradlew --stop`.
   트랜잭션당 CPU, "인터프리터로 돈 몫", 점 조회, 정렬을 적는다. 빌드 로그에 "JIT 한도" 경고가 없어야 한다.
4. `MemoryModeBenchTest` 3회 중앙값 — 8차 표와 나란히 (특히 SHARED 1w+8r 쓰기).
5. 스택 표본이 필요하면 간격을 1초 이상으로 (5ms 는 BUILD §58 이유로 쓰지 말 것) — 대신 스레드별 CPU 시간(`ThreadMXBean.getThreadCpuTime`)을 같이.
6. 결과 문서 "9차" 절로 `duet/linux-verify` 에 푸시. 코드는 고치지 말고 자료만.

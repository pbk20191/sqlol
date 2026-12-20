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

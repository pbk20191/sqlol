# 네이티브 호환 락 (opt-in) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** `SqliteOptions(nativeLocking = true)` 로 sqlol 이 네이티브 SQLite(unix VFS)와 같은 `-shm` 파일·같은 fcntl 바이트 락을 써서 다른 프로세스와 같은 WAL DB 를 동시에 쓰게 한다.

**Architecture:** opt-in 일 때만: 메인 DB·WAL 파일 I/O 를 WASI 대신 프로세스 전역 `HostFiles`(경로당 FileChannel 하나 + 참조 카운트)로, 락은 기존 `JvmVfsLocks`(JVM 안) 위에 프로세스 수준 `FileChannel.tryLock` 바이트 락을 얹는 2단, wal-index 는 arena 페이지를 `-shm` 매핑 페이지로 교체. 기본 모드는 코드 경로·성능 무변화.

**Tech Stack:** Kotlin/Java (JDK 25), C (wasi-sdk-34, `os_jvm.c`), binaryen 134, endive AOT, JUnit 5, 자식 JVM 프로세스 테스트, `/usr/bin/sqlite3`.

**Spec:** `docs/superpowers/specs/2026-12-20-native-locking-design.md`

## Global Constraints

- 바이트: `PENDING_BYTE = 0x40000000`, `RESERVED_BYTE = 0x40000001`, `SHARED_FIRST = 0x40000002`, `SHARED_SIZE = 510`; `-shm`: 슬롯 i = `120 + i` (i=0..7), `DMS = 128`. region = 32768 바이트, 매핑 단위 = 65536 (region 쌍).
- 모든 락은 non-blocking `tryLock`. 실패 = `SQLITE_BUSY`(5). 예상 밖 예외(`OverlappingFileLockException`, `IOException`) = `SQLITE_IOERR_LOCK`(3850) / I/O 는 `SQLITE_IOERR_*` — 호스트 함수는 절대 예외를 wasm 으로 던지지 않는다.
- opt-in 거부 조건: Windows → `UnsupportedOperationException`; `MemoryMode.PER_CONNECTION_NO_THREADS` → `IllegalArgumentException` (SqliteOptions/DataSource 생성 시).
- opt-in 이면: `JvmPageCache` 끔, `ShmReplica`/`ShmHub` 경로 안 씀, arena = 8MiB(64KiB 정렬) 모든 모드, 사이드카 `<db>.jvmlock` 은 **shared** 락 (기본 모드는 exclusive 그대로; 스펙 §1 첫 줄의 "사이드카 안 잡음" 은 같은 절 아래 판단(shared)으로 대체), 열 때 `journal_mode=WAL` 이 "wal" 이 아니면 열기 실패.
- 기본 모드(옵션 꺼짐): 기존 동작·테스트 무변화.
- 옵션 기본값은 시스템 속성 `sqlol.nativeLocking` (테스트 전체를 opt-in 으로 돌리기), 없으면 false. `build.gradle.kts` `tasks.test` 에 pass-through.
- wasm 재빌드: `cd modules/sqlite/wasm-lib && WASI_SDK=$HOME/Downloads/wasi-sdk-34.0-arm64-macos WASM_MERGE=/opt/homebrew/bin/wasm-merge ./build.sh` (산출물 `chicory-aot/sqlite3-jvm.wasm`, `sqlite3-jvm-st.wasm` 둘 다, git 추적).
- 커밋 메시지 끝: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Review Focus

1. 같은 프로세스의 한 커넥션이 DB/WAL 을 닫는 동안 다른 커넥션이 락을 쥐고 있음 → 채널·락 유지 (POSIX close 함정 재발 금지). → Task 2·3 테스트.
2. EXCLUSIVE 승격 실패(다른 프로세스가 SHARED) → `SQLITE_BUSY` 이고 우리 SHARED 는 복구돼 있어야 한다. → Task 2 테스트.
3. 네이티브 피어의 체크포인트(`wal_checkpoint(TRUNCATE)`)가 WAL 을 자르는 동안 sqlol 읽기 → 일관된 결과. → Task 7 테스트.
4. 크래시 뒤 디스크의 오래된 `-shm` 을 sqlol 이 먼저 열 때 → DMS 절단 → 복구. → Task 7 테스트.
5. arena(256 region) 소진 → `SQLITE_IOERR_SHMMAP` 오류, 크래시·손상 없음. → Task 5 테스트(테스트용 작은 arena).

---

### Task 1: 옵션·가드 (브랜치 생성 포함)

**Files:**
- Modify: `src/main/kotlin/org/example/sqlite/core/SqliteOptions.kt` (필드 + KDoc + init 검사), `SqliteDataSource.kt` (전달), `JvmVfsRuntime.kt` (생성자 `nativeLocking: Boolean = false`), `build.gradle.kts` (`sqlol.nativeLocking` pass-through)
- Test: `src/test/kotlin/org/example/sqlite/core/NativeLockingOptionsTest.kt`

**Interfaces:**
- Produces: `SqliteOptions.nativeLocking: Boolean` (기본 `java.lang.Boolean.getBoolean("sqlol.nativeLocking")`), `JvmVfsRuntime.nativeLocking: Boolean` (val).

- [ ] **Step 1:** `git switch -c native-locking` (HEAD `cf6b186` 위).
- [ ] **Step 2: 실패하는 테스트** — `NativeLockingOptionsTest`:
  - `NO_THREADS 와 같이 켜면 거부`: `assertFailsWith<IllegalArgumentException> { SqliteOptions(nativeLocking = true, memoryMode = MemoryMode.PER_CONNECTION_NO_THREADS) }`
  - `켜면 JVM 페이지 캐시 꺼짐`: `SqliteDataSource(tmp, "a.db", SqliteOptions(nativeLocking = true, memoryMode = SHARED)).use { assertFalse(it.rt.pageCache.enabled); assertTrue(it.rt.nativeLocking) }`
  - `기본은 꺼짐`: `SqliteOptions().nativeLocking == java.lang.Boolean.getBoolean("sqlol.nativeLocking")`
- [ ] **Step 3:** Run `./gradlew :modules:sqlite:test --tests 'org.example.sqlite.core.NativeLockingOptionsTest'` — Expected: 컴파일 실패.
- [ ] **Step 4:** 구현. Windows 검사는 `System.getProperty("os.name").startsWith("Windows")` → `UnsupportedOperationException` (DataSource 열 때).
- [ ] **Step 5:** 같은 명령 — Expected: PASS.
- [ ] **Step 6:** `git commit -m "네이티브 락 1/8: 옵션·가드"`

---

### Task 2: `HostFiles` — 프로세스 전역 채널 + 바이트 락 (순수 JVM)

**Files:**
- Create: `src/main/kotlin/org/example/sqlite/core/HostFiles.kt`
- Create (test): `src/test/kotlin/org/example/sqlite/core/LockProbe.kt` (자식 JVM `main` — stdin 명령으로 락을 잡고 결과를 stdout 한 줄씩), `HostFilesTest.kt`

**Interfaces:**
- Produces:
  ```kotlin
  internal object HostFiles {
      class Handle internal constructor(...)                       // 경로당 Entry 를 가리킴
      fun open(path: Path): Handle                                 // 같은 정규 경로 = 같은 채널, refs+1 (CREATE|READ|WRITE)
      fun close(h: Handle)                                         // refs-1; 0 이고 그 파일의 락이 없으면 채널 닫음
      fun read(h: Handle, dst: ByteBuffer, pos: Long): Int         // 위치 지정, 끝이면 -1
      fun write(h: Handle, src: ByteBuffer, pos: Long)
      fun size(h: Handle): Long; fun truncate(h: Handle, size: Long); fun sync(h: Handle, metadata: Boolean)
      fun isOpen(path: Path): Boolean                              // 테스트용
      // DB 파일 락 — 프로세스 수준 레벨 (0 NONE, 1 SHARED, 2 RESERVED, 3 PENDING, 4 EXCLUSIVE)
      fun dbLockTo(h: Handle, level: Int): Int                     // SQLite rc. 올리기만 (os_unix.c unixLock 순서)
      fun dbUnlockTo(h: Handle, level: Int): Int                   // 0 또는 1 로 내리기
      fun dbOtherReserved(h: Handle): Boolean                      // RESERVED_BYTE 를 다른 프로세스가 쥐었나
      // -shm 파일 락
      fun shmLock(h: Handle, slot: Int, exclusive: Boolean): Int   // 프로세스 수준 슬롯 상태가 바뀔 때만 실제 락
      fun shmUnlock(h: Handle, slot: Int)
      fun dmsAttach(h: Handle): Int                                // 프로세스 첫 사용자면 DMS 절차 (첫 프로세스면 0 바이트 절단). rc
      fun dmsDetach(h: Handle)
      fun sidecarShared(db: Path): AutoCloseable                   // <db>.jvmlock shared 락 (프로세스당 하나, 참조 카운트) — Task 6
  }
  ```
  slot 상태는 프로세스 안 shared 카운트 + exclusive 여부. 안쪽(커넥션 간) 상태기계는 `JvmVfsLocks` 가 계속 맡는다 — `HostFiles` 는 **프로세스 수준 전이** 만 받는다.
- EXCLUSIVE: SHARED 범위 shared 락을 풀고 exclusive tryLock; 실패하면 shared 를 다시 잡고 `SQLITE_BUSY` (재획득 실패 = `SQLITE_IOERR_LOCK`). DMS 강등도 해제→shared (스펙 §4 논증).

- [ ] **Step 1: 실패하는 테스트** (`HostFilesTest`, 자식 = `ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "org.example.sqlite.core.LockProbeKt", path)`; 명령 `shared|reserved|pending|exclusive|unlock N|rawx START LEN|shm S x|shm S s|shmun S|dms|close` (`rawx` = 그 범위 exclusive tryLock 후 즉시 해제) → 응답 `ok`/`busy`):
  - `SHARED 공존`: 부모 `dbLockTo(1)`=0, 자식 `shared` → ok.
  - `RESERVED 배타`: 자식 `reserved` ok → 부모 `dbLockTo(1)` 0, `dbLockTo(2)` = 5; `dbOtherReserved` = true.
  - `PENDING 이 새 SHARED 를 막음`: 자식 `shared`,`reserved`,`pending` → 부모 `dbLockTo(1)` = 5.
  - `EXCLUSIVE 승격 - 남이 SHARED 면 BUSY 이고 우리 SHARED 유지`: 부모 1→2→3, 자식 `shared` 먼저 → 부모 `dbLockTo(4)` = 5; 자식(두 번째) `rawx 1073741826 510` → busy (우리 SHARED 가 복구돼 있음), 첫 자식 `unlock 0` 후 부모 `dbLockTo(4)` = 0.
  - `shm 슬롯`: 자식 `shm 3 s` → 부모 `shmLock(3, true)` = 5, `shmLock(3, false)` = 0; 자식 `shmun 3` 후 부모 shared→해제→exclusive = 0.
  - `DMS 첫 사용자 절단`: `-shm` 에 100 바이트 써 둠 → 부모 `dmsAttach` = 0 → 파일 크기 0; 자식 `dms` → ok 이고 크기 그대로(절단 안 함, 부모가 shared 로 쥠).
  - `close 함정 없음`: 같은 경로 `open` 두 번 → 첫 핸들로 `dbLockTo(2)` → 두 번째 핸들 `close` → 자식 `reserved` = busy (락 유지). 첫 핸들 unlock 0 + close 후 `isOpen` = false.
- [ ] **Step 2:** `--tests 'org.example.sqlite.core.HostFilesTest'` — Expected: 컴파일 실패.
- [ ] **Step 3:** 구현 (`FileChannel.open(path, CREATE, READ, WRITE)`, 프로세스 수준 `FileLock` 핸들 보관, 모든 연산은 Entry 단위 `ReentrantLock` 아래).
- [ ] **Step 4:** 같은 명령 — Expected: PASS.
- [ ] **Step 5:** `git commit -m "네이티브 락 2/8: HostFiles 채널 공유·바이트 락"`

---

### Task 3: 호스트 파일 I/O 배선 (C + wasm 재빌드)

**Files:**
- Modify: `wasm-lib/os_jvm.c` — import `f_open(z, flags) -> i32`(>0 핸들, <0 = -rc), `f_read(h, buf, n, off:i64) -> i32 rc`, `f_write`, `f_sync(h, flags)`, `f_size(h) -> i64`(<0 오류), `f_truncate(h, size:i64)`, `f_close(h)`; export `jvm_set_native_locking(int)`; `JvmFile.hf` (0 = WASI). `jOpen`: `gNative && zName && (MAIN_DB|WAL) && !DELETEONCLOSE` 면 `real` 없이 호스트 핸들. 짧은 읽기는 os_unix 와 같이 나머지 0 채움 + `SQLITE_IOERR_SHORT_READ`. `jFileControl/jSectorSize/jDeviceChar` 는 hf 파일이면 `SQLITE_NOTFOUND`/4096/0.
- Modify: `chicory-aot/sqlite3-jvm.wasm`, `sqlite3-jvm-st.wasm` (재빌드)
- Modify: `JvmVfsRuntime.kt` — `vfsImports` 에 `f_*` (guest 경로 → `hostPathOf` → `HostFiles`; linear memory ↔ `ByteBuffer` 복사는 `mem.readBytes`/`mem.write` + `ByteBuffer.wrap`), `nativeLocking` 이면 `_initialize` 후 `jvm_set_native_locking(1)`.
- Modify: `src/test/kotlin/.../JvmPthreadBootstrapSpikeTest.kt` — 새 import 스텁 (§30 때와 같은 방식)
- Test: `src/test/kotlin/org/example/sqlite/core/NativeLockingIoTest.kt`

- [ ] **Step 1: 실패하는 테스트**: `nativeLocking 이면 DB·WAL 이 HostFiles 경유`: `SqliteDataSource(tmp, "a.db", SqliteOptions(nativeLocking = true))` 에서 테이블·1000행·`integrity_check` = ok, 열린 동안 `HostFiles.isOpen(tmp/"a.db")` 와 `HostFiles.isOpen(tmp/"a.db-wal")` = true, ds 닫은 뒤 둘 다 false. 그리고 `기본 모드는 HostFiles 를 안 쓴다`: 옵션 끄고 같은 작업 → `isOpen` = false.
- [ ] **Step 2:** `--tests '...NativeLockingIoTest'` — Expected: FAIL (`isOpen` false).
- [ ] **Step 3:** C 수정 → wasm 재빌드 (Global Constraints 명령) → Kotlin 배선 → 스파이크 스텁.
- [ ] **Step 4:** 같은 명령 — Expected: PASS. 그리고 `./gradlew :modules:sqlite:test --rerun` (기본 모드) 실패 0.
- [ ] **Step 5:** `git commit -m "네이티브 락 3/8: 메인 DB·WAL 호스트 파일 I/O"` (wasm 산출물 포함)

---

### Task 4: 2단 락 배선 (DB 파일 + shm)

**Files:**
- Modify: `JvmVfsLocks.kt` — `fun processLevel(name: String): Int` (그 파일에 대해 이 런타임(묶음) 커넥션들 중 최고 레벨), `fun shmProcessState(name: String, slot: Int): Int` (0 없음 / 1 shared / 2 exclusive)
- Modify: `JvmVfsRuntime.kt` — `nativeLocking` 이면 `lock/unlock/check_reserved/shm_lock` 호스트 함수가: 안쪽 `locks.*` 성공 후 프로세스 수준이 바뀌면 `HostFiles.dbLockTo/dbUnlockTo/shmLock/shmUnlock`; 바깥 실패면 안쪽을 되돌리고 `SQLITE_BUSY`. `check_reserved` = 안쪽 결과 || `HostFiles.dbOtherReserved`. 락 대상 핸들 = 그 파일의 `HostFiles` 핸들(Task 3 의 open 이 만든 것; `-shm` 핸들은 Task 5 가 연다 — 이 태스크에선 shm 바깥 락을 `-shm` 핸들이 있을 때만).
- Test: `NativeLockingIoTest.kt` 에 추가

- [ ] **Step 1: 실패하는 테스트** (`LockProbe` 자식 재사용):
  - `다른 프로세스 EXCLUSIVE 면 열기 BUSY`: 자식 `shared,reserved,pending,exclusive` → nativeLocking DS 에서 `SELECT count(*) FROM sqlite_master` 가 `SQLITE_BUSY`/"database is locked" (busy_timeout 0). 자식 `unlock 0` → 성공.
  - `다른 프로세스 RESERVED 를 check_reserved 가 본다`: 자식 `shared,reserved` → `rt.checkReserved("<db 절대 경로>")` = 1; 자식 `unlock 0` → 0. (`internal fun JvmVfsRuntime.checkReserved(name: String): Int` — `check_reserved` 호스트 함수가 부르는 그 함수.)
- [ ] **Step 2:** Expected: FAIL (자식 EXCLUSIVE 를 무시하고 읽기 성공).
- [ ] **Step 3:** 구현.
- [ ] **Step 4:** Expected: PASS + `NativeLockingOptionsTest`, `HostFilesTest` 그대로 PASS.
- [ ] **Step 5:** `git commit -m "네이티브 락 4/8: JvmVfsLocks 위 프로세스 수준 fcntl 락"`

---

### Task 5: mapped `-shm` + DMS

**Files:**
- Create: `src/main/kotlin/org/example/sqlite/core/MappedShm.kt` — 런타임 하나의 wal-index 매핑: `map(name: String, iRegion: Int, szRegion: Int, bExtend: Int): Int`(포인터 또는 0), `unmap(name: String, deleteFlag: Boolean)`. 첫 map 때 `HostFiles.open(<db>-shm)` + `dmsAttach`; region 쌍마다 arena 의 64KiB 페이지 하나, `PagedMemory.replacePage(addr ushr 16, page)` 로 교체; DIRECT 메모리 → `BufferPage(channel.map(READ_WRITE, pair*65536, 65536))`, HEAP → `SegmentPage(channel.map(READ_WRITE, pair*65536, 65536, Arena.ofShared()))`. 파일이 `(pair+1)*65536` 보다 작으면: 파일이 0 바이트이고 `bExtend == 0` 이면 0 반환, 아니면 0 으로 늘린 뒤 매핑. unmap = 슬롯을 `allocator().allocate()` 로 되돌림 + 세그먼트 arena close + `dmsDetach` + 마지막이고 deleteFlag 면 `Files.deleteIfExists(-shm)`.
- Modify: `ShmArena.kt` — 정렬된 base (호출측이 `malloc(bytes + 65536)` 후 올림). `JvmVfsRuntime.kt` — nativeLocking 이면 arena 8MiB, `shm_map/shm_unmap` 이 `MappedShm`, `jvm_set_shm_sync` 호출 안 함, `ShmReplica` 만들지 않음. 테스트용 `internal var arenaBytesOverride: Int?` (Review Focus 5).
- Modify: `PagedMemory.java` — `replacePage` 주석을 "내부 API (MappedShm, 테스트)" 로; 공유 메모리 원자 검사는 그대로.
- Test: `NativeLockingIoTest.kt` 에 추가

- [ ] **Step 1: 실패하는 테스트**:
  - `-shm 파일이 디스크에 있고 wal-index 헤더가 보인다`: nativeLocking DS, 쓰기 1건 후 (연결 열린 채) `tmp/"a.db-shm"` 존재, 크기 ≥ 65536, 처음 4바이트 LE int = 3007000 (WAL index 버전).
  - `커넥션별 모드 두 커넥션이 서로의 커밋을 본다`: `MemoryMode.PER_CONNECTION` + nativeLocking, 커넥션 A insert → B count 반영, 반대도. `rt.shmDiag()` = "-" (사본 안 씀).
  - `arena 소진은 SHMMAP 오류`: `arenaBytesOverride = 2 * 65536` (region 4개) 로 WAL 을 체크포인트 없이(`wal_autocheckpoint=0`) 4096*5 프레임 넘게 키우면 SQLException 메시지에 "disk I/O error"/SHMMAP, 이후 DB 는 다시 열어 `integrity_check` ok.
  - `마지막 연결이 닫히면 -shm 삭제`: ds 닫은 뒤 `-shm` 없음.
- [ ] **Step 2:** Expected: FAIL (`-shm` 없음).
- [ ] **Step 3:** 구현.
- [ ] **Step 4:** Expected: PASS. `./gradlew :modules:sqlite:test --rerun` (기본 모드) 실패 0.
- [ ] **Step 5:** `git commit -m "네이티브 락 5/8: mapped -shm·DMS"`

---

### Task 6: 모드 혼용 차단 + WAL 강제

**Files:**
- Modify: `HostFileOwners.kt` / `DbOwnerLock.kt` — nativeLocking 이면 사이드카를 `HostFiles.sidecarShared` 로 (기본 모드는 exclusive 그대로). 실패 시 메시지 "DB 'x' 는 다른 프로세스가 기본(단독 소유) 모드로 쓰는 중" / 반대는 기존 메시지에 "네이티브 락 모드 프로세스가 사용 중" 포함.
- Modify: `SqliteDataSource.kt`, `SqliteWorker.kt`, `IsolatedWal.kt` — nativeLocking 이면 `PRAGMA journal_mode=WAL` 결과가 "wal" 아니면 `IllegalStateException("nativeLocking 은 WAL 전용: journal_mode=...")`.
- Create (test): `src/test/kotlin/org/example/sqlite/core/SqlolChild.kt` (자식 JVM `main(dir, file, mode, cmd...)`: `open`, `insert N`, `hold` (stdin 닫힐 때까지 연결 유지), 결과 stdout), `NativeLockingInteropTest.kt`

- [ ] **Step 1: 실패하는 테스트**:
  - `기본 모드 프로세스가 쓰면 opt-in 열기 거부`: 자식 `SqlolChild(default, open, hold)` → 부모 nativeLocking DS 열기 = `IllegalStateException` 메시지에 "기본(단독 소유)".
  - `opt-in 프로세스가 쓰면 기본 모드 열기 거부`: 반대.
  - `두 opt-in 프로세스는 같이 연다`: 자식 nativeLocking `open, hold` + 부모 nativeLocking 열기 성공.
  - `롤백 저널 DB 를 WAL 로 바꾼다`: `/usr/bin/sqlite3` 로 `CREATE TABLE t(x); INSERT ...` (기본 delete 모드) → 부모 nativeLocking 열기 → `sqlite3 db 'PRAGMA journal_mode'` = "wal". (`sqlite3` 없으면 assumeTrue skip.)
- [ ] **Step 2:** Expected: FAIL.
- [ ] **Step 3:** 구현.
- [ ] **Step 4:** Expected: PASS.
- [ ] **Step 5:** `git commit -m "네이티브 락 6/8: 모드 혼용 차단·WAL 강제"`

---

### Task 7: 네이티브 `sqlite3`·두 JVM·크래시 통합

**Files:** Modify `NativeLockingInteropTest.kt` (`assumeTrue(Files.isExecutable(Path.of("/usr/bin/sqlite3")))`; Linux 는 `which sqlite3`)

- [ ] **Step 1: 테스트** (구현은 Task 2~6 — 실패하면 그 원인을 systematic-debugging 으로):
  - `sqlite3 와 번갈아 쓰기`: 부모 스레드가 nativeLocking 으로 300 행 개별 커밋(busy_timeout 5000), 동시에 `sqlite3` 프로세스가 `.timeout 5000` + 300 개 `INSERT` (각 autocommit) + 중간에 `PRAGMA wal_checkpoint(TRUNCATE);` 3회 → 끝나면 부모 `count(*)` = 600, `sqlite3 'PRAGMA integrity_check'` = ok, 부모 `integrity_check` = ok. 부모가 자식 행을 새 읽기 트랜잭션에서 본다 (자식 끝난 직후 count 확인).
  - `두 JVM 동시 쓰기`: 자식 `SqlolChild(native, insert 300)` + 부모 300 동시 → 600, ok.
  - `크래시 뒤 열기 - sqlol 먼저`: 자식 nativeLocking 이 `wal_autocheckpoint=0` 으로 커밋마다 stdout 에 번호 → 200 이후 `destroyForcibly()` → `-wal`·`-shm` 존재 확인 → 부모 nativeLocking 열기 → `count(*)` ≥ 마지막 출력 번호, ok → 닫고 `sqlite3` 로도 ok.
  - `크래시 뒤 열기 - sqlite3 먼저`: 같은 크래시 후 `sqlite3` 가 먼저 count·ok → 부모 nativeLocking 도 같은 count.
- [ ] **Step 2:** Run `--tests '...NativeLockingInteropTest'` — Expected: PASS (실패 시 원인 수정, 수정마다 그 태스크 테스트 재실행).
- [ ] **Step 3:** `git commit -m "네이티브 락 7/8: sqlite3·두 JVM·크래시 통합 테스트"`

---

### Task 8: 전체 스위트 (기본·opt-in) + 문서

- [ ] **Step 1:** 기본 모드: `./gradlew :modules:sqlite:test --rerun -Dsqlol.memoryMode=X` (SHARED, PER_CONNECTION, PER_CONNECTION_NO_THREADS) + `:modules:sqlite-jdbc:test --rerun` — Expected: 실패 0.
- [ ] **Step 2:** opt-in 전체: `./gradlew :modules:sqlite:test --rerun -Dsqlol.nativeLocking=true -Dsqlol.memoryMode=SHARED` 와 `PER_CONNECTION`, `:modules:sqlite-jdbc:test --rerun -Dsqlol.nativeLocking=true` — Expected: 실패 0, 또는 opt-in 에서 의미상 맞지 않는 테스트(페이지 캐시 통계·`DbOwnerLock` 단독 소유·인메모리 파일시스템 등)는 `assumeFalse(nativeLocking)` 로 건너뛰고 목록을 BUILD.md 에 기록 (`Ruling:`).
- [ ] **Step 3:** 성능 기록 (게이트 없음): `MemoryBackendBenchTest` 기본 모드 1회 → 기준선 표(DIRECT/HEAP × C=8/24/64)와 비교, `-Dsqlol.nativeLocking=true` 1회 → 수치만.
- [ ] **Step 4:** `modules/sqlite/BUILD.md` §32 (구조, 바이트 표, 2단 락·승격 틈 논증, DMS 강등 틈 논증, 성능 수치, mapped -shm, 제약: Windows·NO_THREADS·같은 JVM 두 런타임·WAL 전용·arena 한도·`-shm` 64KiB 단위, 테스트 목록, 건너뛴 테스트) + 상태 스냅샷 한 줄. 스펙·계획 문서 포함.
- [ ] **Step 5:** `git commit -m "네이티브 락 8/8: 전체 스위트·BUILD.md §32"`

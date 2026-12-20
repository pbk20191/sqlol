# 네이티브 호환 락 (opt-in) — mapped `-shm` + fcntl 바이트 락 + 호스트 파일 I/O — 설계

상태: 초안 (2026-12-20). 브랜치: `per-conn-memory` HEAD(`cf6b186`)에서 새 브랜치 `native-locking`.

## 의도와 이유

지금 sqlol 은 "런타임이 DB 파일을 독점한다" 가 전제다 (BUILD §24 `DbOwnerLock`/`HostFileOwners`, §13 크래시 불변식).
db·`-wal` 파일 포맷은 이미 네이티브와 같지만, wal-index 는 프로세스 메모리(`ShmArena`/`ShmHub`)에만 있고 락은 JVM 안(`JvmVfsLocks`)에만 있어서
**다른 프로세스(네이티브 `sqlite3` CLI, 다른 언어 프로그램, 다른 JVM)와 같은 WAL DB 를 동시에 쓸 수 없다** — "공유가 아니라 배제가 상한" (BUILD §24).

사용자 목표: 파일 구조와 락까지 네이티브 SQLite(unix VFS)와 같게 해서, 다른 프로세스와 같은 DB 를 동시에 쓸 수 있게. 사용자 결정:
- 락은 **Java `FileChannel.lock`/`tryLock`** 으로 (FFM 직접 `fcntl` 은 보류).
- 파일 닫기 함정(POSIX: 프로세스가 그 파일의 아무 fd 나 닫으면 락이 전부 풀림)은 **커스텀 파일 I/O** 로 푼다.
- **opt-in** 옵션 — 기본 동작(단독 소유 + JVM 힙 페이지 캐시)과 성능은 그대로.

## 목표

- 새 옵션 (가칭) `SqliteOptions.nativeLocking: Boolean = false`. 켜면:
  1. **mapped `-shm`**: wal-index region 을 `<db>-shm` 파일을 매핑한 페이지로 — linear memory 의 arena 페이지 슬롯을 매핑 페이지로 교체
     (§31 `PagedMemory` 의 페이지 교체). 네이티브와 같은 파일, 같은 바이트, 같은 region 크기(32KiB).
  2. **fcntl 바이트 락** (Java `FileChannel` 경유 = Linux/macOS 에선 POSIX `fcntl` 레코드 락): os_unix.c 와 같은 바이트 오프셋·같은 프로토콜.
  3. **호스트 파일 I/O**: 메인 DB 와 `-wal` 의 열기·읽기·쓰기·sync·크기·절단·닫기를 WASI 대신 JVM 호스트 함수로. 프로세스 전체에서
     파일(정규 경로)당 `FileChannel` 하나 + 참조 카운트 — guest 의 close 는 카운트만 줄인다. 락도 같은 채널로 잡는다.
- 네이티브 `sqlite3`(macOS `/usr/bin/sqlite3` 3.54.0, Linux 배포판 sqlite3)와 같은 WAL DB 를 동시에 읽고 써도 `PRAGMA integrity_check` = ok,
  서로의 커밋이 보인다.
- 두 JVM 프로세스(각자 sqlol)가 같은 DB 를 동시에 써도 같은 결과.
- 크래시 뒤 디스크에 남은 오래된 `-shm` 을 네이티브와 같은 DMS 프로토콜로 무효화.
- 메모리 모드 SHARED / PER_CONNECTION / PER_CONNECTION_NO_THREADS 전부에서 동작. 커넥션별 모드에선 모든 런타임이 같은 `-shm` 파일을
  매핑하므로 `ShmReplica`/`ShmHub` 사본·동기화를 쓰지 않는다 (opt-in 일 때만; 기본 모드에선 그대로).

## 비목표

- FFM `fcntl`, Linux OFD 락 (보류).
- Windows 네이티브 호환 (win VFS 는 락 프로토콜이 다르다). Windows 에서 `nativeLocking=true` → 열 때 명확한 예외.
- 기본 모드 변경, 기본 모드 성능 변화.
- 저널·임시 파일·`-journal` 의 호스트 I/O (WASI 그대로) — 롤백 저널 모드 + 다중 프로세스는 범위 밖, opt-in 은 **WAL 전용**
  (다른 journal_mode 로 바꾸려 하면 SQLite 가 하던 대로 동작하되 다중 프로세스 정확성은 보장하지 않음 — 문서에 명시).
- 네트워크 파일시스템.

## 반목표 (돌아가도 실패)

- 다른 프로세스와 같이 쓸 때 DB 손상·커밋 유실·오래된 읽기 (JVM 힙 페이지 캐시 `JvmPageCache` 가 남의 쓰기를 못 보는 것 포함).
- 기본 모드(옵션 꺼짐)의 동작·성능 변화.
- Java 예외가 wasm 프레임을 넘는 것 (BUILD 불변식) — 호스트 함수는 실패를 SQLite rc 로 돌려준다.
- 락을 쥔 채 guest close 로 락이 조용히 풀리는 것.

## 접근 (검토한 것)

| | 내용 | 결정 |
|---|---|---|
| **A (선택)** | Java `FileChannel.lock/tryLock` + 프로세스 수준 락 집계 + 호스트 파일 I/O(채널 공유·close 지연) | 사용자 선택 |
| B | FFM 으로 `fcntl` 직접 (원자적 승격, `F_GETLK`, Linux OFD) | 보류 (사용자) |
| 파일 닫기: WASI `FileSystemProvider` 감싸기 | C 무변경이지만 provider 범위 넓고 통제 약함 | 기각 — VFS 단 호스트 I/O 가 명시적 |

## 설계

### 1. 옵션과 범위
- `SqliteOptions(nativeLocking = true)` → `JvmVfsRuntime` 에 전달. 켜지면: `JvmPageCache` 끔 (pc_open 이 0), `DbOwnerLock` 사이드카 안 잡음
  (`HostFileOwners` 의 같은 JVM 안 런타임 간 배제는 유지 — 같은 JVM 의 여러 커넥션은 한 런타임(SHARED) 또는 `SharedVfs`(커넥션별) 로 공유).
- Windows 면 생성 시 `UnsupportedOperationException`.
- **`PER_CONNECTION_NO_THREADS` 와 같이 켜면 거부** (설계자 판단). 이 모드의 `sqlite3-jvm-st.wasm` 은 원자 연산 없는 wasip1 빌드라(BUILD §27)
  wal.c 의 `AtomicLoad/Store` 와 `jShmBarrier` 의 펜스가 일반 접근·무(無)가 된다 — 다른 프로세스와 wal-index 를 공유하면 ARM64 에서
  해시 테이블·헤더 쓰기 순서가 보장되지 않는다. 지원하려면 barrier 호스트 펜스 + wal.c 원자 지점 전수 점검이 필요해 범위 밖.
- **기본 모드 프로세스와 섞이지 않게** (설계자 판단): 기본 모드는 사이드카 `<db>.jvmlock` 에 exclusive 락을 잡는다(그대로). opt-in 모드는 같은
  사이드카에 **shared** 락을 잡는다 (프로세스당 하나, `HostFiles` 가 관리) → 기본 모드 프로세스가 있으면 opt-in 이 열기 거부, opt-in 프로세스가
  있으면 기본 모드가 열기 거부 (명확한 예외). 네이티브 CLI 는 사이드카를 안 보므로 기본 모드와 CLI 의 혼용은 지금처럼 막지 못한다 (기존 한계).
- **같은 JVM 안 두 런타임의 공유는 범위 밖** (설계자 판단): `HostFileOwners` 의 런타임 간 배제를 유지 — 같은 JVM 에서 한 DB 를 여러 커넥션이
  쓰려면 지금처럼 DataSource 하나(SHARED 런타임 또는 커넥션별 `SharedVfs`)를 공유한다. 프로세스 간 공유가 목표다.
- **WAL 전용** (설계자 판단): opt-in 연결은 열 때 `journal_mode=WAL` 로 전환한다 (WAL 은 DB 헤더에 영속이라 이후 네이티브도 WAL 로 연다).
  전환이 실패하면(다른 프로세스가 롤백 저널 모드로 쓰는 중 등) 명확한 예외로 열기 실패.

### 2. 호스트 파일 I/O (`os_jvm.c` + 새 Kotlin `HostFiles`)
- `os_jvm.c` `jOpen`: 옵션이 켜졌고(`jvm_set_native_locking(1)` export 로 설정) 파일이 메인 DB 또는 WAL 이면 `REAL(f)` 대신 호스트 핸들:
  새 import `vfs.f_open(z, flags) -> handle(>0) | -rc`, `f_read(h, buf, n, off) -> rc`(짧은 읽기는 0 채움 + `SQLITE_IOERR_SHORT_READ`),
  `f_write`, `f_sync(h, flags)`, `f_size(h) -> i64`, `f_truncate(h, size)`, `f_close(h)`. xDelete/xAccess 는 기존 위임 그대로.
- `HostFiles` (프로세스 전역 `object`): 정규 경로 → `Entry(FileChannel, refs, 락 상태)`. `f_open` 은 같은 경로면 같은 채널, refs+1.
  `f_close` 는 refs-1; 0 이고 이 프로세스가 그 파일에 쥔 락이 없을 때만 채널을 닫는다 (락이 남아 있으면 마지막 락 해제 때 닫는다).
- 읽기·쓰기는 위치 지정 `FileChannel.read/write(ByteBuffer, pos)` — linear memory ↔ 채널 복사 방식은 빌더 재량
  (예: `Memory.readBytes`/`write` + `ByteBuffer.wrap`, 또는 페이지 단위). 시제품은 단순 복사로 시작.

### 3. 파일 락 (메인 DB) — os_unix.c 프로토콜
- 바이트: `PENDING_BYTE = 0x40000000`, `RESERVED_BYTE = PENDING_BYTE+1`, `SHARED_FIRST = PENDING_BYTE+2`, `SHARED_SIZE = 510`.
- 2단: 안쪽 = 기존 `JvmVfsLocks` (JVM 안 커넥션 간 상태기계, 그대로). 바깥 = 프로세스 수준 (`HostFiles.Entry`): 프로세스 전체의 최고 레벨이
  바뀔 때만 `FileChannel` 락을 잡고 푼다 (os_unix.c `unixInodeInfo` 의 eFileLock/nShared 와 같은 역할).
  - SHARED 획득: `PENDING_BYTE` 에 shared tryLock → `SHARED_FIRST..+SHARED_SIZE` 에 shared tryLock → PENDING 해제. 실패 = `SQLITE_BUSY`.
  - RESERVED: `RESERVED_BYTE` exclusive tryLock. PENDING: `PENDING_BYTE` exclusive tryLock.
  - EXCLUSIVE: SHARED 범위의 shared 락을 **풀고** exclusive tryLock (Java 는 승격 불가). 안전 논증: 이때 우리는 PENDING 을 exclusive 로 쥐고 있어
    새 프로세스는 SHARED 를 얻지 못한다(SHARED 획득이 PENDING shared 를 먼저 거침). exclusive 가 실패하면 shared 를 다시 잡고 `SQLITE_BUSY`
    — 다시 잡기도 실패할 수는 없다(같은 이유). 실패하면 `SQLITE_IOERR_LOCK`.
  - 내리기(EXCLUSIVE→SHARED 등): exclusive 를 풀고 shared 를 다시 잡는다 (같은 논증: PENDING/RESERVED 를 아직 쥔 순서로 푼다).
  - `check_reserved`: 이 프로세스가 RESERVED 이상이면 1. 아니면 `RESERVED_BYTE` shared tryLock 이 실패하면 1 (성공하면 즉시 해제, 0).
- 모든 tryLock 은 non-blocking (`tryLock`). `OverlappingFileLockException` 은 2단 구조상 나면 버그 → `SQLITE_IOERR_LOCK` 으로 바꾸고 기록.

### 4. shm 락 + DMS (`-shm` 파일)
- 바이트: `UNIX_SHM_BASE = 120`, 슬롯 i = `120 + i` (i = 0..7), `UNIX_SHM_DMS = 128`.
- 2단: 안쪽 = `JvmVfsLocks.shmLock` (그대로), 바깥 = 슬롯별 프로세스 수준 (shared 카운트 / exclusive 여부) — 프로세스 상태가 0↔양수 또는
  shared↔exclusive 로 바뀔 때만 `-shm` 채널의 1바이트 락. wal.c 는 shm 락을 제자리 승격하지 않는다 (os_unix.c `unixShmLock` 과 같은 가정).
- DMS (프로세스가 그 `-shm` 을 처음 매핑할 때): `DMS` exclusive tryLock 성공 → 우리가 유일한 사용자 → `-shm` 을 0 바이트로 절단(오래된 wal-index
  무효화) → exclusive 해제 → shared 락. 실패 → 다른 프로세스 사용 중 → shared 락 (실패하면 `SQLITE_BUSY`). shared 는 프로세스가 그 `-shm` 을
  마지막으로 unmap 할 때까지 쥔다. Java 는 강등이 불가라 exclusive→shared 사이에 틈이 있다: 그 틈에 들어온 프로세스도 "자기가 첫 번째" 로 보고
  절단하지만, 아직 아무도 wal-index 를 쓰지 않은 시점이라 결과가 같다 (빌더는 이 논증을 테스트·문서로 남길 것).

### 5. mapped `-shm` (wal-index region)
- 옵션이 켜지면 `shm_map(name, iRegion, szRegion=32768, bExtend)` 는 arena 대신: region 쌍(`iRegion/2`)마다 arena 의 64KiB 정렬 페이지 하나를
  배정하고, `-shm` 파일의 `[iRegion/2 * 65536, +65536)` 를 매핑한 페이지로 그 슬롯을 교체한 뒤 페이지 주소 + `(iRegion%2)*32768` 을 돌려준다.
  - 파일이 필요한 크기보다 작고 `bExtend == 0` 이면 0 (os_unix.c 와 같음). 확장은 매핑 전에 파일 크기를 늘린다.
  - 페이지 종류: DIRECT_BUFFER 메모리 → `BufferPage`(MappedByteBuffer), HEAP → `SegmentPage`(`FileChannel.map(..., Arena.ofShared())`) — 메모리당 Page
    클래스 하나 유지. `BufferPage`/`SegmentPage` 의 패키지 생성자가 이미 외부 버퍼·세그먼트를 받는다 (정렬 검사 포함).
  - `PagedMemory` 에 페이지 교체 API (지금 테스트 전용 `replacePage` 를 내부 API 로): 교체는 그 주소를 guest 에 알려주기 **전** 에 끝나므로
    경합 없음. 공유 메모리면 원자 페이지만 (기존 검사).
- arena: 64KiB 정렬로 확보 (지금은 `malloc(ARENA_BYTES)` — 정렬되게 바꿀 것). opt-in 이면 모든 모드에서 8MiB (= 128 페이지 = 256 region
  ≈ 100만 WAL 프레임; 커넥션별 기본 512KiB = 16 region 은 네이티브 피어가 체크포인트 없이 WAL 을 키우면 부족) (설계자 판단).
  넘치면 `SQLITE_IOERR_SHMMAP` — 한계로 문서화. arena 의 원래 페이지는 매핑으로 교체되며 버려진다.
- **`-shm` 은 64KiB 단위로 키운다** (설계자 판단): 페이지가 64KiB 라 region 쌍을 한 번에 매핑한다. 파일이 그보다 작으면(네이티브가 region 0
  = 32KiB 만 만든 경우 포함) `bExtend` 와 상관없이 0 으로 늘린 뒤 매핑한다 — 늘어난 0 바이트는 네이티브에 무해(네이티브도 필요할 때 늘리고
  내용은 wal.c 가 락 아래에서 쓴다). 바이트 단위 파일 크기 동일성은 포기, `readonly_shm` 은 범위 밖. 단 파일이 아예 없거나 비었고 `bExtend == 0`
  이면 0 (os_unix.c 와 같음).
- unmap(`shm_unmap`, 마지막 사용자): 페이지 슬롯을 새 힙/direct 페이지로 되돌리고, 매핑 해제(세그먼트는 arena close, ByteBuffer 는 GC),
  `deleteFlag` 이고 이 프로세스의 마지막 사용자면 os_unix.c 처럼 `-shm` 을 unlink 한다 (wal.c 는 DB EXCLUSIVE 를 얻은 = 전체 마지막 연결일 때만
  deleteFlag 를 준다).
- 커넥션별 모드: 런타임마다 자기 arena 페이지에 같은 파일 구간을 매핑 → OS 페이지 캐시로 공유. `ShmReplica` 경로 우회 (opt-in 일 때).
  `xShmBarrier` 는 `atomicFence` (이미 os_jvm.c 의 `gShmSync` 가 0 이면 C 쪽 `__sync_synchronize`).

### 6. 페이지 캐시
- opt-in 이면 `pc_open` 이 0 (캐시 안 함). SQLite 자체 pcache 는 WAL 프로토콜로 스스로 무효화한다.

## 검증

- 단위: 바이트 락 프로토콜 (Kotlin 테스트에서 **별도 JVM 프로세스**를 띄워 같은 파일에 락 — 같은 JVM 에서는 FileLock 이 겹침 예외라 프로세스 간이어야 함):
  SHARED 공존, RESERVED 배타, PENDING 이 새 SHARED 를 막음, EXCLUSIVE 승격의 틈 안전, `check_reserved`, shm 슬롯 shared/exclusive, DMS 첫 사용자 절단.
- 통합 (`/usr/bin/sqlite3` 있으면; 없으면 skip): sqlol 쓰기 1 + `sqlite3` 프로세스 쓰기 1 + 양쪽 읽기, WAL, 번갈아 수백 커밋 →
  행 수 = 합, `integrity_check` ok, 서로의 커밋이 다음 읽기 트랜잭션에 보임. 체크포인트(`sqlite3` 쪽 `PRAGMA wal_checkpoint`) 섞기.
- 두 JVM 프로세스 동시 쓰기 (자식 JVM 으로 sqlol 실행).
- 크래시: 자식 JVM 이 쓰는 중 kill -9 → 디스크에 `-shm`/`-wal` 남음 → 새 프로세스(sqlol 과 `sqlite3` 각각) 열기 → DMS 절단 → 복구, integrity ok.
- 기존 전체 스위트(3 모드 + jdbc) 그대로 그린 — 기본 모드 무변화. 같은 스위트의 일부(WAL 다중 커넥션 테스트)를 `nativeLocking=true` 로도.
- 성능: 기본 모드는 `MemoryBackendBenchTest` 무변화 확인 (게이트 없음, 비교만). opt-in 모드 수치는 BUILD 에 기록만.

## 빌더에게 맡기는 것

- 옵션 이름, `HostFiles`/락 집계 클래스 구성, 호스트 I/O 의 복사 방식.
- 프로세스 간 락 테스트용 자식 JVM 하네스 구성.
- BUILD.md 새 절 (§32) 구성.

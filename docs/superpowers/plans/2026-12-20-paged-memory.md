# PagedMemory (페이지 단위 linear memory 통합) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** `NioBufferMemory` 와 `SegmentMemory` 의 중복을 단일 `PagedMemory` + 64KiB `Page` 추상(구현 `ArrayPage`/`BufferPage`/`SegmentPage`)으로 합친다.

**Architecture:** `Page` = 페이지 안 오프셋만 다루는 추상 클래스(경계 검사 없음). `PagedMemory` = endive `Memory` 구현, `Page[]` 페이지 표와
경계 검사·페이지 걸친 조립·grow·좁은 원자 CAS·wait/notify·데이터 세그먼트·C 문자열 일반 경로를 한 곳에. 백엔드는 `PageAllocator` 로 고른다.
기존 두 클래스는 성능 게이트를 통과한 뒤에만 지운다.

**Tech Stack:** Java (compat 소스셋 `--release 11`, main JDK 25), Kotlin 테스트(JUnit 5, kotlin.test), endive runtime 1.1.0, Gradle.

**Spec:** `docs/superpowers/specs/2026-12-20-paged-memory-design.md`

## Global Constraints

- `PagedMemory`, `Page`, `PageAllocator`, `ArrayPage`, `BufferPage` → `modules/sqlite/src/compat/java/org/example/sqlite/core/` (`--release 11`: Java 14+ 문법(switch 식, instanceof 패턴, record) 금지, JDK 12+ API 정적 참조 금지).
- `SegmentPage` → `modules/sqlite/src/main/java/org/example/sqlite/core/` (JDK 22+ FFM).
- `Page` 는 `public abstract class`, 생성자 package-private. `sealed` 쓰지 않음. 구현은 Java.
- 바이트 순서 LE, 일반 접근 정렬 무관, 어긋난 원자 연산 → `WasmRuntimeException("unaligned atomic")` 계열 (기존 메시지 유지),
  경계 밖 → `WasmRuntimeException("out of bounds memory access: attempted to access address: " + addr + " but limit is: " + size + " and size: " + n)`.
- 벌크는 position/limit 을 절대 쓰지 않는다 (공유 메모리 스레드 안전).
- `limits.shared() && !allocator.atomic()` → 생성자에서 `UnsupportedOperationException`.
- endive default 메서드 중 `synchronized(lock(addr))` 로 가는 것은 전부 덮는다. `lock(int)` 의 현재 동작(SegmentMemory: 비공유면 UOE, 공유면 주소별 ReentrantLock)을 유지.
- 바깥 API(`LinearMemory.DIRECT_BUFFER`/`HEAP`, 기본값) 불변. sqlite-jdbc 는 메모리 클래스를 쓰지 않음.
- 커밋은 계획의 커밋 단계에서만, 메시지 끝에 `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Review Focus

1. 서로 다른 Page 종류 사이의 겹치는 `copy` (같은 메모리, dest > src, 걸친 경계) — memmove 의미 유지. → Task 4 테스트.
2. 공유 메모리에서 grow 와 동시 접근 — 새 페이지가 `nPages` 공개보다 먼저 `pages[]` 에 들어가야 한다. → Task 2 테스트.
3. 페이지를 걸치는 C 문자열이 다른 종류 페이지로 넘어가거나 메모리 끝에서 NUL 없이 끝남 → 앞은 정확, 뒤는 out of bounds. → Task 4 테스트.
4. 원자 불가 JVM(22+)의 heap `BufferPage`/`ArrayPage`: 공유면 생성 거부, 비공유면 원자 연산 = 일반 접근으로 정확. → Task 2·3 테스트.
5. 페이지 마지막 정렬 워드(오프셋 65532 int / 65528 long)의 원자 연산과 좁은 원자 연산 — 이웃 바이트 보존. → Task 2 테스트.

---

### Task 1: 브랜치 + 성능 기준선

**Files:** 없음 (측정 기록은 ledger 와 Task 6 의 BUILD.md 에).

- [ ] **Step 1: 브랜치**

Run: `cd /Users/bagbyeong-gwan/IDE/IdeaProjects/sqlol && git switch -c paged-memory` (HEAD = `7ba1933`)
Expected: `Switched to a new branch 'paged-memory'`

- [ ] **Step 2: 기준선 3회** (각 실행은 단독 JVM)

Run (3번 반복): `./gradlew :modules:sqlite:test --tests 'org.example.sqlite.core.MemoryBackendBenchTest' -Dsqlol.bench=true -Dsqlol.benchHeap=2g --rerun -i 2>&1 | grep '\[mem '`
Expected: 실행마다 `[mem DIRECT_BUFFER C=8]`, `[mem HEAP C=8]`, `C=24`, `C=64` 줄 (6셀; C=8 은 워밍업 줄이지만 셀로 쓴다) + grow·micro 줄.
6셀 각각 3회 ms 와 중앙값, micro 줄을 ledger 에 `Task 1: baseline ...` 로 기록.

---

### Task 2: `Page`, `PageAllocator`, `BufferPage`, `PagedMemory`

**Files:**
- Create: `src/compat/java/org/example/sqlite/core/Page.java`, `PageAllocator.java`, `BufferPage.java`, `PagedMemory.java`
- Test: `src/test/kotlin/org/example/sqlite/core/PagedMemoryTest.kt`

**Interfaces:**
- Produces:
  ```java
  public abstract class Page {
      Page() {}                                  // package-private
      public static final int SIZE = 65536;
      abstract byte get8(int off);   abstract void set8(int off, byte v);
      abstract short get16(int off); abstract void set16(int off, short v);
      abstract int get32(int off);   abstract void set32(int off, int v);
      abstract long get64(int off);  abstract void set64(int off, long v);
      // 원자 (off 정렬 보장됨): 32 와 64 각각
      abstract int getVolatile32(int off); abstract void setVolatile32(int off, int v);
      abstract int getAndAdd32(int off, int d); abstract int getAndAnd32(int off, int m);
      abstract int getAndOr32(int off, int m);  abstract int getAndXor32(int off, int m);
      abstract int getAndSet32(int off, int v); abstract int compareAndExchange32(int off, int e, int r);
      // ...64 판: getVolatile64, setVolatile64, getAndAdd64, getAndAnd64, getAndOr64, getAndXor64, getAndSet64, compareAndExchange64 (long)
      abstract void read(int off, byte[] dst, int dOff, int len);
      abstract void write(int off, byte[] src, int sOff, int len);
      abstract void fill(int off, int len, byte v);
      void copyTo(int off, Page dst, int dstOff, int len);        // 기본: byte[] 경유 (같은 페이지 겹침 안전). 같은 타입이면 서브클래스가 덮음
      int indexOfZero(int off);                                     // 기본: 정렬 워드 SWAR (get64), 없으면 -1
      String readCString(int off, Charset cs) { return null; }      // 페이지 안에서 못 끝내면 null
      boolean writeCString(int off, String s, Charset cs) { return false; }
      abstract boolean atomic();
  }
  public interface PageAllocator { Page allocate(); boolean atomic(); }
  public final class BufferPage extends Page {
      public static PageAllocator direct();  public static PageAllocator heap();
      public static final boolean HEAP_ATOMICS;  public static String capabilities();
  }
  public final class PagedMemory implements Memory {
      public PagedMemory(MemoryLimits limits, PageAllocator alloc);
      public PageAllocator allocator();
      void replacePage(int index, Page p);   // package-private, 테스트 전용 (Task 4 혼합 테스트)
  }
  ```

- [ ] **Step 1: 실패하는 테스트** — `PagedMemoryTest` 에 `allocs = listOf("direct" to BufferPage.direct()) + (if (BufferPage.HEAP_ATOMICS) heap)` 로 돌리는 테스트들.
  기존 `NioBufferMemoryTest` 의 `bulkRace`, `narrowAtomics`, 경계·trap·LE 검사를 복사해 `PagedMemory(lim(), alloc)` 로:
  - `병렬 벌크 접근 정확` — `assertEquals(0, bulkRace(m))`
  - `좁은·넓은 원자 연산 이웃 보존` — `narrowAtomics(m)` + 페이지 끝: `m.atomicWriteInt(65532, -1); m.atomicCmpxchgByte(65535, 0xFF.toByte(), 1); assertEquals(0x01FFFFFF, m.atomicReadInt(65532))`, `m.atomicAddLong(65528, 5)` 후 `readLong(65528)` 확인
  - `어긋난 원자·경계 밖 trap, 페이지 걸친 일반 접근 LE` — `assertFailsWith<WasmRuntimeException> { m.atomicAddInt(2, 1) }`, `{ m.readInt(4 * 65536 - 2) }`; `m.writeLong(65532, 0x0807060504030201)` → `read(65532..65539)` 가 1..8
  - `heap 페이지 - 원자 불가 JVM 은 공유 거부, 비공유는 일반 접근` — 기존 테스트의 단언 그대로 (`BufferPage.heap()`, `MemoryLimits(4,64,false)`)
  - `grow 중 동시 접근` — 공유 메모리(4→64)에서 스레드 1이 `grow(1)` 60회, 스레드 4개가 `pages()*65536-8` 주소에 writeLong/readLong 반복 → 예외 0 (NPE/oob 없음)
  - `copy 겹침 양방향·페이지 걸침` — 64KiB 경계를 걸친 src/dest 로 `copy(65536-100, 65536-150, 300)` 과 역방향, 기대값은 사전 복사한 ByteArray 로 계산
  - `데이터 세그먼트 initialize` 는 기존 실DB 테스트가 덮으므로 생략.
- [ ] **Step 2:** Run `./gradlew :modules:sqlite:test --tests 'org.example.sqlite.core.PagedMemoryTest'` — Expected: 컴파일 실패 (`PagedMemory` 없음).
- [ ] **Step 3: 구현** — `PagedMemory` 는 `SegmentMemory.java` 를 거의 그대로 옮기되 세그먼트 접근을 `Page` 호출로: 페이지 걸친 단일 값은 바이트 조립,
  `narrowRmw/narrowCmpxchg/narrowRead` 는 `Page.getVolatile32/compareAndExchange32` 로, `strlen` 은 `indexOfZero` 를 페이지마다,
  wait/notify·grow·initialize·`lock(int)` 는 그대로. grow 는 `pages[i] = alloc.allocate()` 를 모두 쓴 뒤 `nPages` 대입.
  `BufferPage` 는 `NioBufferMemory.java` 의 페이지 접근(절대 인덱스, `ABS_GET/ABS_PUT/ABS_PUT_BUF` MethodHandle, `HEAP_ATOMICS` 탐지,
  heap+원자불가면 원자 메서드를 일반 접근으로)을 옮긴다. `copyTo` 는 `dst instanceof BufferPage` 면 `ABS_PUT_BUF`(없으면 duplicate 뷰).
  heap 페이지의 `atomic()` = `HEAP_ATOMICS`, direct = true.
- [ ] **Step 4:** 같은 명령 — Expected: PASS (direct, 그리고 이 JVM 에서 되면 heap).
- [ ] **Step 5: 커밋** — `git add` 위 파일들; `git commit -m "PagedMemory 1/6: Page·BufferPage·PagedMemory"`

---

### Task 3: `ArrayPage`

**Files:** Create `src/compat/java/org/example/sqlite/core/ArrayPage.java`; Modify `PagedMemoryTest.kt`

**Interfaces:**
- Produces: `public final class ArrayPage extends Page { public static PageAllocator allocator(); public static final boolean ATOMICS; }`
  — `byte[65536]` + `MethodHandles.byteArrayViewVarHandle(int[]/long[], LE)`. `ATOMICS` = 클래스 초기화 때 `getAndAdd` 시도로 탐지 (`BufferPage.HEAP_ATOMICS` 와 같은 방식). 불가면 원자 메서드 = 일반 접근, `atomic()=false`.
  `copyTo` 는 `dst instanceof ArrayPage` 면 `System.arraycopy`.

- [ ] **Step 1: 실패하는 테스트** — `allocs` 에 `ArrayPage` 추가 (`ATOMICS` 면 공유 테스트 전부, 아니면 비공유 테스트만) +
  `ArrayPage - 원자 불가 JVM 은 공유 거부, 비공유는 일반 접근` (heap BufferPage 테스트와 같은 단언, `ArrayPage.allocator()`).
- [ ] **Step 2:** `--tests 'org.example.sqlite.core.PagedMemoryTest'` — Expected: 컴파일 실패.
- [ ] **Step 3:** `ArrayPage` 구현.
- [ ] **Step 4:** 같은 명령 — Expected: PASS.
- [ ] **Step 5:** `git commit -m "PagedMemory 2/6: ArrayPage"`

---

### Task 4: `SegmentPage` + C 문자열 + 혼합 페이지

**Files:** Create `src/main/java/org/example/sqlite/core/SegmentPage.java`; Modify `PagedMemoryTest.kt`

**Interfaces:**
- Consumes: `Page`, `PagedMemory.replacePage`.
- Produces: `public final class SegmentPage extends Page { public static PageAllocator heap(); SegmentPage(MemorySegment seg); }`
  — `heap()` 은 `MemorySegment.ofArray(new long[8192])`. 패키지 생성자는 `seg.byteSize() == 65536` 와 `seg.maxByteAlignment() >= 8` 아니면 `IllegalArgumentException`.
  레이아웃/VarHandle·`*_UNALIGNED` LE 는 `SegmentMemory.java` 그대로. `copyTo`: `dst instanceof SegmentPage` 면 `MemorySegment.copy`.
  `readCString/writeCString` 은 `SegmentMemory` 의 getString/setString 경로(UTF-8/ASCII/Latin-1 만, 최악 길이가 페이지 안일 때만)를 페이지 안으로 옮김.

- [ ] **Step 1: 실패하는 테스트**
  - `allocs` 에 `"segment" to SegmentPage.heap()` 추가 (모든 Task 2 테스트가 세 번째 백엔드로도 돈다).
  - `C 문자열 - 페이지 안·걸침·메모리 끝·charset·endive 기본과 같은 결과` — 기존 `NioBufferMemoryTest` 의 SegmentMemory C 문자열 테스트를 각 alloc 으로.
  - `혼합 페이지` — `PagedMemory(MemoryLimits(4,64,false), SegmentPage.heap())` 에 `replacePage(1, BufferPage.direct().allocate())`, `replacePage(2, ArrayPage.allocator().allocate())` 후:
    페이지 0/1, 1/2 경계 걸친 `writeLong/readLong`, 걸친 `readCString`(NUL 이 다음 종류 페이지에 있음), `copy(65536-100, 2*65536-150, 300)` 과 역방향 겹침 copy
    (`copy(65536-50, 65536-100, 200)`), `fill(65536-10, 2*65536+10, 7)` — 기대값은 같은 연산을 ByteArray 에서 한 결과와 `readBytes` 비교.
    메모리 끝에서 NUL 없는 C 문자열은 `WasmRuntimeException`.
  - `SegmentPage - 크기·정렬 위반 거부` — `SegmentPage(MemorySegment.ofArray(ByteArray(65536)))` (정렬 1) 와 `ofArray(LongArray(10))` → `IllegalArgumentException`.
- [ ] **Step 2:** `--tests 'org.example.sqlite.core.PagedMemoryTest'` — Expected: 컴파일 실패.
- [ ] **Step 3:** `SegmentPage` 구현.
- [ ] **Step 4:** 같은 명령 — Expected: PASS.
- [ ] **Step 5:** `git commit -m "PagedMemory 3/6: SegmentPage·C 문자열·혼합 페이지"`

---

### Task 5: 배선 전환

**Files:**
- Modify: `src/main/kotlin/org/example/sqlite/core/JvmVfsRuntime.kt:119-120` → `DIRECT_BUFFER -> PagedMemory(it, BufferPage.direct())`, `HEAP -> PagedMemory(it, SegmentPage.heap())`
- Modify: `src/main/kotlin/org/example/sqlite/core/CStrings.kt:44-46` — `is SegmentMemory -> readCString(p)` 를 `is PagedMemory -> readCString(p)` 로
- Modify: `src/main/kotlin/org/example/sqlite/core/SqliteOptions.kt:6,8` KDoc 의 클래스 이름
- Modify: `src/test/kotlin/org/example/sqlite/core/MemoryBackendBenchTest.kt:97-98` micro impls → `PagedMemory(MemoryLimits(256, 8192, true), BufferPage.direct())` / `SegmentPage.heap()`

- [ ] **Step 1:** 위 수정.
- [ ] **Step 2: 전체 그린** — 4번 실행:
  `./gradlew :modules:sqlite:test --rerun` (SHARED), `... -Dsqlol.memoryMode=PER_CONNECTION`, `... -Dsqlol.memoryMode=PER_CONNECTION_NO_THREADS`, `./gradlew :modules:sqlite-jdbc:test --rerun`
  Expected: 실패 0. 수는 sqlite 142 + PagedMemoryTest 추가분 (모드별 같음), jdbc 473.
- [ ] **Step 3:** `git commit -m "PagedMemory 4/6: LinearMemory 배선을 PagedMemory 로"`

---

### Task 6: 성능 게이트

- [ ] **Step 1:** Task 1 Step 2 와 같은 명령 3회. 6셀 중앙값 / 기준선 중앙값 비율, 기하평균 계산.
- [ ] **Step 2: 판정** — 기하평균 ≤ 1.05 이고 모든 셀 ≤ 1.10 이면 통과 → Task 7. 아니면 **멈추고** 표(셀별 기준선·변경 후·비율, micro 줄)를 사용자에게 보고. 기존 클래스는 남아 있다.
  ledger 에 `Task 6: gate PASS|FAIL geomean=…, max=…` 기록.

---

### Task 7: 기존 클래스 삭제 + 문서

**Files:**
- Delete: `src/compat/java/org/example/sqlite/core/NioBufferMemory.java`, `src/main/java/org/example/sqlite/core/SegmentMemory.java`, `src/test/kotlin/org/example/sqlite/core/NioBufferMemoryTest.kt`
  (그 안의 `realDb(DIRECT_BUFFER/HEAP)` 실DB 동시 쓰기 테스트는 `PagedMemoryTest` 로 옮긴다; endive `ByteBufferMemory` 비교 출력은 버린다)
- Modify: `build.gradle.kts:137` 주석의 클래스 이름, `MemoryBackendBenchTest.kt:14` KDoc
- Modify: `modules/sqlite/BUILD.md` — §29 뒤 새 절 `§31. PagedMemory — 페이지 단위 통합`: 구조(Page 3종·닫힌 계층·sealed 안 쓴 이유), 줄 수 전후, 기준선 vs 변경 후 표, 게이트 결과. 상태 스냅샷에 §31 한 줄.

- [ ] **Step 1:** 삭제·이동. `grep -rn "NioBufferMemory\|SegmentMemory" modules/` → Expected: BUILD.md 의 과거 절 외 0건.
- [ ] **Step 2:** Task 5 Step 2 의 4개 실행 — Expected: 실패 0.
- [ ] **Step 3:** BUILD.md.
- [ ] **Step 4:** `git commit -m "PagedMemory 5/6: 기존 메모리 클래스 삭제"` 후 문서는 `git commit -m "PagedMemory 6/6: BUILD.md §31"` (스펙·계획 문서도 이 커밋에 포함).

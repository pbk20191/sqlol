# 페이지 단위 linear memory 통합 (PagedMemory + Page) — 설계

상태: 초안 (2026-12-20). 브랜치: 현재 HEAD(`7ba1933`, = `jvm-virtual-tables`)에서 새 브랜치 `paged-memory` (설계자 판단).

## 의도와 이유

`modules/sqlite` 의 endive `Memory` 구현 두 개 — `NioBufferMemory` (compat, `--release 11`, 618줄) 와
`SegmentMemory` (main, JDK 22+, 531줄) — 는 둘 다 "64KiB 페이지 배열" 이고, 페이지 저장소만 다르다
(`ByteBuffer[]` vs `MemorySegment[]`). 경계 검사, 페이지 경계 분할(단일 값·벌크·copy·fill), grow, 데이터 세그먼트 초기화,
좁은(byte/short) 원자 연산 CAS 루프, wait/notify, C 문자열 SWAR 가 거의 같은 코드로 두 번 있다.

**목표 = 코드 중복 제거** (사용자). 방법 = 페이지 하나를 추상화한 `Page` 와, 페이지 표·공통 로직을 가진 단일 `PagedMemory`.
페이지 백엔드는 세 가지: `byte[]`, `ByteBuffer`(heap/direct/mapped), `MemorySegment`(힙 `long[]`/네이티브/mapped).

부수 효과 (목표 아님): 한 메모리 안에 서로 다른 종류의 페이지를 둘 수 있는 구조가 된다 — 나중에 `-shm` 파일 매핑 페이지나
커넥션 간 공유 페이지를 꽂는 기반 (이번 범위 밖).

## 목표

- 공통 로직은 `PagedMemory` 한 곳에만 있다. 페이지 백엔드 클래스에는 "64KiB 안에서의 접근" 만 있다.
- 기존 동작 보존: LE, 정렬 안 된 일반 접근, 어긋난 원자 연산 trap (`WasmRuntimeException("unaligned atomic")`),
  경계 밖 = `WasmRuntimeException("out of bounds memory access: ...")` (같은 메시지 형식), 벌크가 position 을 안 쓰는 스레드 안전성,
  JDK 22+ heap ByteBuffer 공유 거부·비공유 시 원자=일반 접근, SegmentMemory 의 C 문자열 특화 경로와 같은 결과.
- `LinearMemory.DIRECT_BUFFER` / `HEAP` 의 의미·기본값 그대로 (`SqliteOptions.kt:13,36`). 바깥 API 변화 없음.
- JDK 11 최저 유지: `PagedMemory`, `Page`, `ArrayPage`, `BufferPage` 는 compat 소스셋(`--release 11`, Java 14+ 문법 금지).
  `SegmentPage` 만 main (22+).

## 비목표

- `-shm` 매핑, 커넥션 간 페이지 공유, 페이지 교체 공개 API — 구조만 허용하고 만들지 않는다.
- 새 `LinearMemory` 옵션 추가 (§29 에서 5→2 로 줄였다).
- endive 의 `ByteArrayMemory`/`ByteBufferMemory` 대체나 수정.

## 반목표 (돌아가도 실패)

- **성능 후퇴 > 5%**: `MemoryBackendBenchTest` (`-Dsqlol.bench=true -Dsqlol.benchHeap=2g`, 동시 커넥션 C=8/24/64, 두 옵션 각각)
  에서 변경 전 기준 대비 5% 넘게 느려지면 실패 → 설계 A(템플릿 메서드: `PagedMemory<P>` 추상 부모 + 메모리 클래스별 특화)로 후퇴.
  기준선은 변경 전 같은 머신에서 먼저 측정해 기록한다 (BUILD.md §29 수치는 참고용, 재측정이 기준).
  **판정 규칙 (설계자 판단)**: 셀 = (C, 옵션) 6개. 셀마다 3회 실행의 중앙값. 6셀 중앙값 비율의 기하평균이 1.05 초과면 실패,
  또는 어느 한 셀이라도 1.10 초과면 실패. 벤치는 다른 테스트와 같은 JVM 에서 돌리지 않는다
  (`--tests MemoryBackendBenchTest` 단독 실행 — 테스트용 Page 종류가 프로파일을 오염시키지 않게).
  **실패 시 (설계자 판단)**: A 를 이번 작업에서 만들지 않는다 — 멈추고 수치와 함께 보고, 사용자가 다음을 정한다.
  그래서 커밋 순서는: 기준선 측정 → 새 클래스 추가(기존 클래스 유지) → 배선 전환 → 게이트 측정 → 통과 시에만 기존 클래스 삭제.
- 공유 메모리인데 원자 연산이 안 되는 페이지가 섞여 들어가 조용히 비원자로 동작하는 것.

## 접근 (검토한 것)

| | 내용 | 득 | 실 |
|---|---|---|---|
| **B (선택)** | `Page` 추상 클래스 + 단일 `final PagedMemory` (`Page[]`) | 중복 최대 제거, 페이지 혼합 가능 | 모든 접근이 `Page` 가상 호출. JVM 에 살아 있는 Page 타입 ≤2 면 bimorphic 인라인, 3이면 megamorphic |
| A | `abstract PagedMemory<P>` + 백엔드별 `final` 서브클래스 | 메모리당 단일 타입 → 인라인 안정 | 페이지 혼합 불가, 공통 메서드 안 추상 호출 지점은 JVM 전체에서 프로파일 공유 |
| C | static 유틸 + 람다 | — | 중복 제거가 약하고 람다 비용. 기각 |

사용자가 B 선택 ("1페이지 단위"). 게이트(5%) 실패 시 A.

## 설계

### `Page` (compat, `abstract class` — interface 보다 vtable 디스패치가 싸다)

**닫힌 계층**: `Page` 생성자는 package-private (`org.example.sqlite.core`) — 패키지 밖 상속 불가. compat·main 산출물이 같은 jar·패키지로
합쳐지므로(`from(compat.output)`) 두 소스셋 모두에서 상속 가능. Kotlin/Java `sealed` 는 쓰지 않는다 (사용자 질의 후 결정):
JIT 는 sealed 를 devirtualization 에 쓰지 않고(CHA + 타입 프로파일), Kotlin sealed 는 같은 컴파일 모듈 제약 때문에 compat/main 분할과
충돌하며, Java sealed 는 `--release 11` 불가. 구현은 Java 유지 (hot path 에 Kotlin 파라미터 null 검사가 끼지 않게).

64KiB 고정 크기 하나. 모든 `off` 는 페이지 안 오프셋이고 **호출자(`PagedMemory`)가 범위를 보장**한다 (Page 는 경계 검사 안 함).
- 일반 (LE, 정렬 무관): `get8/set8`, `get16/set16`, `get32/set32`, `get64/set64` (off + 폭 ≤ 65536 일 때만 호출됨).
- 원자 (정렬된 off 만 호출됨): 32·64비트 `getVolatile`, `setVolatile`, `getAndAdd`, `getAndAnd`, `getAndOr`, `getAndXor`, `getAndSet`,
  `compareAndExchange`. 좁은 원자 연산은 `PagedMemory` 가 32비트 CAS 로 조립 (지금 SegmentMemory `narrowRmw` 를 옮김).
- 벌크: `read(off, byte[] dst, dOff, len)`, `write(off, byte[] src, sOff, len)`, `fill(off, len, byte)`,
  `copyTo(off, Page dst, dstOff, len)` — 같은 구체 타입끼리는 네이티브 복사(`MemorySegment.copy`, 절대 `put(int, ByteBuffer,…)`,
  `System.arraycopy`), 다르면 `byte[]` 경유 기본 구현. 같은 페이지 안 겹침은 memmove 의미.
- C 문자열 훅: `int indexOfZero(off)` — 페이지 안 첫 0 바이트의 오프셋, 없으면 -1. 기본 구현은 정렬 워드 SWAR (`get64`).
  `String readCString(off, Charset)` / `boolean writeCString(off, String, Charset)` — 페이지 안에서 끝낼 수 있으면 처리, 못 하면
  null/false 를 돌려 `PagedMemory` 의 일반 경로로. 기본 구현은 "못 함". `SegmentPage` 만 `getString/setString` 으로 덮는다.
- `boolean atomic()` — 이 페이지에서 원자 연산이 진짜 원자인가.

### 구현 3종

| 클래스 | 소스셋 | 저장소 | 원자 |
|---|---|---|---|
| `ArrayPage` (사용자가 세 백엔드로 명시 — 배선엔 안 쓰지만 `PagedMemory(limits, ArrayPage.allocator())` 로 생성 가능, 테스트로 검증) | compat | `byte[65536]`, `MethodHandles.byteArrayViewVarHandle` LE | JDK 11~21 은 VarHandle 원자, 22+ 는 불가 → `atomic()=false`, 원자 연산 = 일반 접근 |
| `BufferPage` | compat | `ByteBuffer` (heap/direct/mapped), 절대 인덱스 접근만, 절대 벌크는 지금처럼 `publicLookup` MethodHandle (없으면 `duplicate()`) | direct·mapped = 항상, heap = JDK 11~21 (`HEAP_ATOMICS` 감지 유지) |
| `SegmentPage` | main | `MemorySegment` (`ofArray(long[])` 힙 / 네이티브 / mapped) | 항상 (8바이트 정렬). 크기가 정확히 65536 이고 정렬 ≥8 이어야 함 (생성 시 검사) |

### `PagedMemory` (compat, `public final class implements Memory`)

- 생성자: `PagedMemory(MemoryLimits limits, PageAllocator alloc)`. `PageAllocator` = `Page allocate()` + `boolean atomic()`.
  `limits.shared() && !alloc.atomic()` 이면 `UnsupportedOperationException` (지금 NioBufferMemory HEAP 의 22+ 거부와 같은 메시지 취지).
- 상태: `Page[] pages` (최대 페이지 수 크기), `volatile int nPages`, grow 락, 데이터 세그먼트, wait 상태 맵 — 지금 두 클래스에 있는 것 그대로.
- 단일 값: 페이지 안이면 `pages[a>>>16].getN(a & 0xFFFF)`, 걸치면 바이트 조립 (LE). 할당 안 된 칸의 NPE/IOOBE 를 out of bounds 로 변환하는 방식 유지.
- 원자: 정렬 검사 → 어긋나면 trap → `Page` 원자 메서드.
- 벌크/fill/copy: 페이지 단위 조각으로 쪼개 `Page` 벌크 호출. 겹치는 copy 의 뒤에서부터 순서 유지.
- C 문자열: `Page.readCString/writeCString` 시도 → 실패 시 SWAR strlen (`indexOfZero` 를 페이지마다) + 벌크.
- wait/notify, `lock(int)`, 데이터 세그먼트, `initPassiveSegment`, `drop`, `zero` — SegmentMemory 의 현재 코드를 옮긴다.
- endive `Memory` 의 abstract 메서드 전부 + 지금 두 클래스가 덮어쓰는 default 메서드 전부를 덮는다 (endive default 의 `synchronized(lock(addr))` 경로 금지).

### 배선

- `JvmVfsRuntime.kt:119-120`: `DIRECT_BUFFER -> PagedMemory(it, BufferPage.direct())`, `HEAP -> PagedMemory(it, SegmentPage.heap())`.
- `CStrings.kt:46` 의 `is SegmentMemory` 분기 → `is PagedMemory` (특화는 이제 Page 안에 있음).
- `NioBufferMemory`, `SegmentMemory` 클래스 삭제 (게이트 통과 후). 사용처는 이 모듈 안(테스트·배선·CStrings)뿐이고 sqlite-jdbc 는 안 쓴다 → 호환 shim 없음 (설계자 판단). 그 이름을 쓰는 테스트(`NioBufferMemoryTest` 등)는 `PagedMemory` + 해당 allocator 로 바꾼다.
  `NioBufferMemory.Pages`, `HEAP_ATOMICS`, `capabilities()` 를 쓰는 곳이 있으면 `BufferPage` 쪽으로 옮긴다.
- BUILD.md: §29 뒤에 새 절 — 구조, 측정 (기준선 vs 변경 후), 게이트 결과.

## 검증

- 기존 메모리 테스트 전부 (`NioBufferMemoryTest` 의 병렬 벌크 경합, 좁은/넓은 원자, 어긋남·경계 trap, 페이지 걸친 LE, C 문자열 동등성,
  heap 페이지 공유 거부, 실제 DB 동시 쓰기) 를 세 Page 종류 각각으로 (ArrayPage 는 비공유만, 원자 가능 JVM 이면 공유도).
- 새 테스트: 한 `PagedMemory` 에 서로 다른 Page 종류가 섞였을 때 페이지 걸친 단일 값·copy·fill·C 문자열이 맞는지
  (테스트 전용으로 pages 를 섞는 패키지 내부 생성 경로 사용).
- 전체: sqlite 모듈 3모드 (SHARED / PER_CONNECTION / PER_CONNECTION_NO_THREADS) + sqlite-jdbc 그린 (현재 142 / 473).
- JDK 11 하네스: compat 클래스들이 `--release 11` 로 컴파일되는 것으로 갈음 (§29 의 독립 하네스 재실행은 빌더 재량).
- 성능 게이트: 위 반목표.

## 참고: 앞으로의 세 번째 타입

`-shm` 매핑이나 off-heap 세그먼트는 새 `Page` 클래스가 아니라 `SegmentPage` 가 감싸는 `MemorySegment` 종류만 다르다 — Page 레벨은
여전히 2타입. 다만 `SegmentPage` 안의 세그먼트 접근 지점은 힙/네이티브 세그먼트 구현 클래스가 섞이며 프로파일이 넓어진다 (이번 범위 밖, 그때 측정).

## 빌더에게 맡기는 것

- `Page` 메서드 정확한 이름·시그니처, 패키지 내부 헬퍼 배치.
- `copyTo` 의 같은 타입 판별 방식 (instanceof / 타입 태그).
- 테스트 파일 재배치·이름.

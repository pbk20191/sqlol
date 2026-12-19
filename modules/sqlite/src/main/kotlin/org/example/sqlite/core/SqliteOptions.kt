package org.example.sqlite.core

/** 임시 파일(sorter 스필, 임시 테이블/인덱스, VACUUM, statement 저널)을 어디에 둘지. */
/**
 * linear memory 구현 (§25). 둘 다 64KiB 페이지 배열이라 grow 는 기존 내용을 복사하지 않는다.
 * - [DIRECT_BUFFER] (기본): [DirectBufferMemory] — 힙 밖 direct ByteBuffer 페이지, 절대 인덱스 벌크, 원자 연산 VarHandle.
 *   힙 밖이라 `-XX:MaxDirectMemorySize`(기본 = 최대 힙) 안에 들어야 하고, 런타임을 닫은 뒤 GC 가 돌아야 반환된다.
 * - [BYTE_ARRAY]: endive `ByteArrayMemory` — JVM 힙 `byte[]` 페이지. 순차 접근은 조금 빠르지만 JDK 22+ 에선
 *   int/long 원자 연산이 주소별 모니터라 SQLite 뮤텍스가 많은 부하에서 2.6~2.9배 느리다.
 *   (endive `ByteBufferMemory` 는 벌크가 공유 position 을 써서 병렬 접근 시 오염되므로 쓰지 않는다.)
 * - [HEAP]: [HeapMemory] — JVM 힙 `byte[]` 페이지, 일반 접근은 락 없이, 원자 연산만 8바이트 블록 단위 줄무늬 j.u.c 락 (§26).
 *   런타임을 닫으면 GC 가 가져가고, 메모리 압박이 힙에 보인다. 한 메모리를 한 스레드가 주로 쓸 때(커넥션별 메모리 모드) 맞춘 선택지.
 *   여러 스레드가 한 메모리를 쓰는 공유 모드에선 SQLite 뮤텍스 주소에 락 경합이 몰려 읽기가 크게 느려진다 (1w+8r 읽기 25k → 1k q/s).
 */
enum class LinearMemory { BYTE_ARRAY, DIRECT_BUFFER, HEAP }

/**
 * 빌드에 정적 링크된 SQLite 확장 (BUILD.md §29) — SQLite CLI(shell.c) 가 기본으로 넣는 ext/misc 와 uuid·csv.
 * [SqliteOptions.extensions] 에 든 것만 커넥션을 열 때 등록한다. 비트 값은 `wasm-lib/ext/jvm_ext.c` 와 짝.
 */
enum class SqliteExtension(internal val bit: Int) {
    /** `x REGEXP 'pat'`, `regexp(pat, x)`, `regexpi(pat, x)` — SQLite 에는 REGEXP 구현이 없어 이게 있어야 연산자가 동작한다. */
    REGEXP(0x001),
    /** `decimal_add/sub/mul/cmp/sum/exp/pow2`, `decimal(x)`, DECIMAL 콜레이션 — 임의 정밀도 10진 문자열 산술. */
    DECIMAL(0x002),
    /** `ieee754(x)`, `ieee754_mantissa/exponent`, `ieee754_to_blob/from_blob` — 부동소수 비트 분해. */
    IEEE754(0x004),
    /** `sha3(x [,bits])`, `sha3_query(sql)`, `sha3_agg(x)`. */
    SHA3(0x008),
    /** `sha1(x)`, `sha1_query(sql)`. */
    SHA1(0x010),
    /** UINT 콜레이션 — 문자열 속 숫자를 수 크기로 비교 ('a2' < 'a10'). */
    UINT(0x020),
    /** `base64(x)` — blob ↔ base64 텍스트. */
    BASE64(0x040),
    /** `base85(x)`, `is_base85(t)`. */
    BASE85(0x080),
    /** `generate_series(start, stop [,step])` 테이블 값 함수. */
    SERIES(0x100),
    /** `uuid()`, `uuid_str(x)`, `uuid_blob(x)` — 무작위 v4 UUID. */
    UUID(0x200),
    /**
     * `CREATE VIRTUAL TABLE t USING csv(filename=.. | data=.., header=..)`. `filename=` 은 WASI 로 파일을 직접 연다 —
     * 런타임에 열린 디렉터리(DB 디렉터리, [SqliteOptions.attachDirs]) 안의 파일을 SQL 이 읽을 수 있게 되므로 기본은 끔.
     */
    CSV(0x400),
    ;

    companion object {
        /** 기본: [CSV] 를 뺀 전부 (파일을 여는 건 명시적으로 켠다). */
        @JvmField
        val DEFAULT: Set<SqliteExtension> = java.util.Collections.unmodifiableSet(java.util.EnumSet.complementOf(java.util.EnumSet.of(CSV)))

        @JvmField
        val NONE: Set<SqliteExtension> = java.util.Collections.unmodifiableSet(java.util.EnumSet.noneOf(SqliteExtension::class.java))

        internal fun mask(set: Set<SqliteExtension>): Int = set.fold(0) { m, e -> m or e.bit }
    }
}

/**
 * 커넥션과 linear memory 의 관계 (§21, §27).
 * - [SHARED]: 런타임(메모리) 하나에 커넥션 여럿 — 커넥션마다 child 인스턴스.
 * - [PER_CONNECTION]: 커넥션마다 런타임(메모리) 하나. 락·wal-index 원본·페이지 캐시만 JVM 쪽에서 나눈다.
 *   커넥션을 닫으면 그 메모리가 통째로 사라진다.
 * - [PER_CONNECTION_NO_THREADS]: [PER_CONNECTION] 과 같되 스레드 없는 전문화 모듈(§27, THREADSAFE=0·비공유 메모리·원자 연산 없음)로
 *   커넥션을 main 인스턴스에서 직접 돌린다. SQLite 정렬 보조 스레드(`PRAGMA threads`)는 쓰지 않는다.
 * 기본값은 시스템 속성 `sqlol.memoryMode` (테스트 전체를 한 모드로 돌릴 때), 없으면 [SHARED].
 */
enum class MemoryMode {
    SHARED, PER_CONNECTION, PER_CONNECTION_NO_THREADS;

    val perConnection: Boolean get() = this != SHARED
    val singleThreaded: Boolean get() = this == PER_CONNECTION_NO_THREADS

    companion object {
        @JvmStatic
        fun default(): MemoryMode = System.getProperty("sqlol.memoryMode")?.let { valueOf(it) } ?: SHARED
    }

    /** 모드별 기본 linear memory (§26): 공유 = 여러 스레드가 한 메모리 → DIRECT_BUFFER, 커넥션별 = 힙 → HEAP. */
    fun defaultLinearMemory(): LinearMemory = if (this == SHARED) LinearMemory.DIRECT_BUFFER else LinearMemory.HEAP
}

enum class TempStore {
    /** `<hostDir>/.tmp` 디스크 디렉터리 (기존 동작). */
    DISK,

    /**
     * JVM 힙 인메모리 파일시스템. 큰 ORDER BY/GROUP BY 가 스필할 때 공유 선형 메모리 대신 JVM 힙을 쓰고,
     * 임시 파일이 닫히면 JVM GC 가 회수한다. 선형 메모리는 한 번 커지면 줄지 않으므로, 이 옵션과 작은
     * [SqliteOptions.cacheSizeKiB] 를 함께 쓰면 선형 메모리 상한을 예측 가능하게 묶을 수 있다.
     */
    JVM_HEAP,
}

/**
 * [SqliteDataSource] 옵션.
 * @param tempStore 임시 파일 위치.
 * @param cacheSizeKiB 커넥션당 SQLite 페이지 캐시 상한 (KiB, `PRAGMA cache_size=-N`). null = SQLite 기본(2MiB).
 *   페이지 캐시와 sorter 의 메모리 내 버퍼가 이 값을 따르므로, 작게 잡으면 그만큼 일찍 [tempStore] 로 스필한다.
 * @param jvmPageCache 메인 DB/WAL 읽기를 JVM 힙 공유 캐시([JvmPageCache], SoftReference)로 받는다.
 *   [cacheSizeKiB] 를 작게 잡아도 미스가 파일 I/O 대신 JVM 힙 memcpy 로 채워진다.
 * @param fixedHeapMiB SQLite C 힙을 이 크기(MiB)의 고정 풀(memsys5)로 (BUILD.md §17). null = dlmalloc (기존).
 *   모든 커넥션의 SQLite 할당이 시작 때 한 번 잡은 풀 안에서 돌아 선형 메모리가 더 커지지 않는다.
 *   풀의 3/4 에서 soft heap limit 이 걸려 페이지 캐시가 스스로 줄고, 그 미스는 [jvmPageCache] 가 받는다.
 *   주의: 한 번에 풀의 절반 이상인 할당(예: 풀만 한 BLOB 하나)은 SQLITE_NOMEM 이 된다.
 * @param guestThreads SQLite 가 스스로 만드는 스레드(`PRAGMA threads` 의 정렬 보조 스레드)를 돌릴 실행기 —
 *   bring your own thread. null = 런타임이 가상 스레드로 돌린다. 넘긴 실행기는 닫지 않는다. 작업이 끝까지 동시에
 *   돌 수 있어야 한다 (caller-runs·꽉 찬 고정 풀은 교착). 워커 커넥션 자체는 스레드를 쓰지 않는다 (§22).
 * @param yieldEveryOps 0 보다 크면 SQLite VM 명령 이 개수마다, 호출 스레드가 가상 스레드일 때 `Thread.yield()` (§23).
 *   가상 스레드 여러 개가 쿼리를 쉬지 않고 돌릴 때 다른 가상 스레드가 캐리어를 못 얻어 굶는 것을 막는다. 0 = 끔.
 * @param attachDirs `ATTACH` 를 허용할 호스트 디렉터리 (§24). guest 경로가 호스트 절대 경로와 같아서
 *   `ATTACH '/abs/dir/other.db' AS o` 처럼 쓴다. 기본은 DB 파일이 있는 디렉터리(guest `/db`)만. 붙인 파일도 소유권을 거치므로
 *   다른 DataSource 가 연 파일은 ATTACH 가 실패하고(SQLITE_BUSY), ATTACH 해 둔 동안엔 그 파일을 따로 열 수 없다.
 * @param extensions 커넥션마다 등록할 정적 링크 확장 (§29). 기본 [SqliteExtension.DEFAULT] (CSV 제외 전부),
 *   [SqliteExtension.NONE] 이면 순정 SQLite 와 같은 함수 목록.
 */
data class SqliteOptions @JvmOverloads constructor(
    val tempStore: TempStore = TempStore.DISK,
    val cacheSizeKiB: Int? = null,
    val jvmPageCache: Boolean = true,
    val fixedHeapMiB: Int? = null,
    val guestThreads: java.util.concurrent.Executor? = null,
    val yieldEveryOps: Int = 0,
    val attachDirs: List<java.nio.file.Path> = emptyList(),
    val linearMemory: LinearMemory? = null,
    val memoryMode: MemoryMode = MemoryMode.default(),
    val extensions: Set<SqliteExtension> = SqliteExtension.DEFAULT,
) {
    init {
        require(cacheSizeKiB == null || cacheSizeKiB > 0) { "cacheSizeKiB must be > 0" }
        require(fixedHeapMiB == null || fixedHeapMiB in 1..1024) { "fixedHeapMiB must be in 1..1024" }
        require(yieldEveryOps >= 0) { "yieldEveryOps must be >= 0" }
    }
}

package org.example.sqlite.core

/** 임시 파일(sorter 스필, 임시 테이블/인덱스, VACUUM, statement 저널)을 어디에 둘지. */
/**
 * linear memory 구현 (§25, §29, §31) — 둘 다 [PagedMemory] (64KiB [Page] 배열)라 grow 는 기존 내용을 복사하지 않고, 원자 연산은 락 없는 VarHandle.
 * - [DIRECT_BUFFER]: [BufferPage.direct] — 힙 밖 direct ByteBuffer 페이지, 절대 인덱스 벌크. JDK 22+ 의 SHARED 모드에서 읽기가 HEAP 보다 최대 ~20% 빠르다 (§44).
 *   `-XX:MaxDirectMemorySize`(기본 = 최대 힙) 안에 들어야 하고, 런타임을 닫은 뒤 GC 가 돌아야 반환된다.
 * - [HEAP] (**기본**, §44): JVM 힙 페이지 — Java 22+ = `long[]` MemorySegment (SegmentPage), Java 21 = `byte[]` VarHandle (ArrayPage) (§39).
 *   런타임을 닫으면 GC 가 바로 가져가고, 메모리 압박이 힙에 보인다.
 * 쓰지 않는 것: endive `ByteArrayMemory`(JDK 22+ 원자 연산 = 주소별 모니터, 2.6~2.9배 느림), endive `ByteBufferMemory`
 * (벌크가 공유 position → 병렬 오염), §26 줄무늬 락 `HeapMemory`(공유 모드 경합, §29 에서 제거).
 */
enum class LinearMemory { DIRECT_BUFFER, HEAP }

/**
 * 커넥션과 linear memory 의 관계 (§21, §27).
 * - [SHARED]: 런타임(메모리) 하나에 커넥션 여럿 — 커넥션마다 child 인스턴스.
 * - [PER_CONNECTION]: 커넥션마다 런타임(메모리) 하나. 락·wal-index 원본·페이지 캐시만 JVM 쪽에서 나눈다.
 *   커넥션을 닫으면 그 메모리가 통째로 사라진다.
 *   커넥션은 그 런타임의 main 인스턴스에서 직접 돈다 (child 없음, §36).
 * 기본값은 시스템 속성 `sqlol.memoryMode` (테스트 전체를 한 모드로 돌릴 때), 없으면 [PER_CONNECTION] (§44).
 *
 * 고르는 법 (§44 벤치, JVM 락): [PER_CONNECTION] 은 동시 쓰기 2.5~2.8배·읽기 1.4~1.7배 — 대신 **열린 커넥션마다 JVM 힙 ~4.4MiB**
 * (닫으면 회수)와 열기 +1.5ms. 커넥션을 수십 개 이상 열어 두는 풀이면 [SHARED] (커넥션 20개 = 힙 +5MiB) 가 낫다.
 */
enum class MemoryMode {
    SHARED, PER_CONNECTION;

    val perConnection: Boolean get() = this != SHARED

    companion object {
        @JvmStatic
        fun default(): MemoryMode = System.getProperty("sqlol.memoryMode")?.let { valueOf(it) } ?: PER_CONNECTION
    }

    /** 기본 linear memory — 모든 모드 HEAP (§44: 메모리가 힙 한도·GC 에 보인다. SHARED 는 [LinearMemory.DIRECT_BUFFER] 로 바꿀 수 있다). */
    fun defaultLinearMemory(): LinearMemory = LinearMemory.HEAP
}

/**
 * 다른 프로세스와의 락·wal-index (§43 — 예전 `nativeLocking: Boolean`).
 * - [JVM]: 이 JVM 이 DB 를 단독 소유한다 ([DbOwnerLock] 사이드카). 락은 JVM 안에서만, wal-index 는 힙 공유 페이지 (§41).
 *   다른 프로세스는 열지 못한다 (열려 하면 "다른 프로세스가 사용 중").
 * - [NATIVE]: 네이티브 SQLite(unix·win VFS)와 같은 바이트 락(POSIX fcntl / Windows LockFileEx)·같은 `-shm` 파일(매핑 wal-index)로
 *   다른 프로세스(네이티브 `sqlite3`·다른 JVM)와 같은 DB 를 동시에 쓴다 (§32, Windows §34). WAL 전용.
 *   JVM 페이지 캐시는 wal-index 헤더로 일관성을 판정한다 (§37).
 * 기본값은 시스템 속성 `sqlol.locking` (`JVM`/`NATIVE`, 테스트 전체를 한 모드로 돌릴 때), 없으면 [JVM].
 */
enum class Locking {
    JVM, NATIVE;

    companion object {
        @JvmStatic
        fun default(): Locking = System.getProperty("sqlol.locking")?.let { valueOf(it.trim().uppercase()) } ?: JVM
    }
}

/**
 * 빌드에 정적 링크된 SQLite 확장 (BUILD.md §29, §47) — SQLite CLI(shell.c) 가 기본으로 넣는 ext/misc 와 uuid·csv.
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

        internal val DEFAULT_MASK: Int = mask(DEFAULT)
    }
}

enum class TempStore {
    /** `<hostDir>/.tmp` 디스크 디렉터리 (기존 동작). */
    DISK,

    /**
     * JVM 힙 인메모리 파일시스템 (내장 [HeapFileSystem], 추가 의존성 없음 — §40). 큰 ORDER BY/GROUP BY 가 스필할 때 공유 선형 메모리 대신 JVM 힙을 쓰고,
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
 *   풀의 3/4 에서 soft heap limit 이 걸려 페이지 캐시가 더 늘지 않고 LRU 페이지를 재활용하며, 그 미스는 [jvmPageCache] 가 받는다.
 *   압박 시 다른 커넥션의 놀고 있는 캐시 페이지도 풀린다 (§54) — 풀은 커넥션 수가 아니라 동시에 도는 작업 메모리(정렬 등)
 *   만큼 잡으면 된다 (예: 기본 cache_size 로 24 커넥션 동시 정렬도 8MiB). [MemoryMode.PER_CONNECTION] 은 커넥션마다 풀이 따로다.
 *   주의: 한 번에 풀의 절반 이상인 할당(예: 풀만 한 BLOB 하나)은 SQLITE_NOMEM 이 된다.
 * @param executor sqlol 이 호출 스레드 밖에서 돌리는 작업의 실행기 (§45) — bring your own thread. 쓰임은 둘뿐이다:
 *   1. SQLite 가 스스로 만드는 스레드 (`PRAGMA threads` 의 정렬 보조 스레드, guest `pthread_create`).
 *   2. [Locking.NATIVE] 의 `-shm` 영역 매핑 (wal-index 32KiB 영역 둘마다 한 번). `FileChannel.map` 은 호출 스레드가
 *      인터럽트되면 프로세스가 같이 쓰는 `-shm` 채널을 닫아 (POSIX 는 그 파일의 fcntl 락까지 전부 풀려) 다른 커넥션을
 *      깨뜨리므로 호출 스레드에서 하지 않는다. 호출자는 매핑이 끝날 때까지 인터럽트를 받지 않고 기다렸다가
 *      인터럽트 상태를 되살린다 (취소는 다음 인터럽트 지점에서 보인다).
 *
 *   null = 런타임마다 가상 스레드 실행기(`Executors.newVirtualThreadPerTaskExecutor` 와 같음, 스레드 이름 `sqlite-guest-N`)를
 *   만들어 쓰고 close 때 닫는다. 넘긴 실행기는 닫지 않는다 (호출측 소유). 넘길 때의 계약:
 *   - 작업이 끝까지 **동시에** 돌 수 있어야 한다 — caller-runs·꽉 찬 고정 풀은 정렬에서 교착. 작은 고정 풀은 매핑이
 *     긴 정렬 작업 뒤에 줄을 서서 늦어진다 (교착은 아님).
 *   - sqlol 이 쓰는 동안 그 스레드를 **인터럽트하지 말 것** — DataSource 를 닫기 전에 `shutdownNow()` 금지.
 *   - 거절(RejectedExecutionException)하면 정렬은 보조 스레드 없이 계속하고, 매핑은 SQLITE_IOERR_SHMMAP.
 *   워커 커넥션 자체는 스레드를 쓰지 않는다 (§22).
 * @param yieldEveryOps 0 보다 크면 SQLite VM 명령 이 개수마다, 호출 스레드가 가상 스레드일 때 캐리어를 내어 준다
 *   (§23 — JDK 21 `Thread.yield()`, JDK 25+ `LockSupport.parkNanos(1)`, §55). 기본 10000 (§56).
 *   가상 스레드 여러 개가 쿼리를 쉬지 않고 돌릴 때 다른 가상 스레드가 캐리어를 못 얻어 굶는 것을 막는다 — 끄면(0)
 *   쉬지 않는 가상 스레드 쿼리가 캐리어 수만큼일 때 busy handler 에서 잠든 쓰기가 다시 돌지 못해 멈출 수 있다.
 *   플랫폼 스레드에선 양보하지 않는다 (진행 콜백은 인터럽트 확인 §49 때문에 어차피 불린다 — 주기가 이 값).
 *   작게 잡을수록 쓰기가 빨리 차례를 얻지만 양보 한 번이 Linux 에서 30~50µs 라 쿼리가 느려진다 (1000 이면 스캔 +11%).
 * @param attachDirs `ATTACH` 를 허용할 호스트 디렉터리 (§24). guest 경로가 호스트 절대 경로와 같아서
 *   `ATTACH '/abs/dir/other.db' AS o` 처럼 쓴다 (Windows 는 `/C:/dir/other.db` — [attachPath] 로 만든다). 기본은 DB 파일이 있는 디렉터리(guest `/db`)만. 붙인 파일도 소유권을 거치므로
 *   다른 DataSource 가 연 파일은 ATTACH 가 실패하고(SQLITE_BUSY), ATTACH 해 둔 동안엔 그 파일을 따로 열 수 없다.
 * @param memoryMode 커넥션과 linear memory 의 관계 — [MemoryMode].
 * @param locking 다른 프로세스와의 락·wal-index — [Locking].
 * @param extensions 커넥션마다 등록할 정적 링크 확장 (§47). 기본 [SqliteExtension.DEFAULT] (CSV 제외 전부),
 *   [SqliteExtension.NONE] 이면 순정 SQLite 와 같은 함수 목록.
 */
data class SqliteOptions @JvmOverloads constructor(
    val tempStore: TempStore = TempStore.DISK,
    val cacheSizeKiB: Int? = null,
    val jvmPageCache: Boolean = true,
    val fixedHeapMiB: Int? = null,
    val executor: java.util.concurrent.ExecutorService? = null,
    val yieldEveryOps: Int = 10_000,
    val attachDirs: List<java.nio.file.Path> = emptyList(),
    val linearMemory: LinearMemory? = null,
    val memoryMode: MemoryMode = MemoryMode.default(),
    val locking: Locking = Locking.default(),
    val extensions: Set<SqliteExtension> = SqliteExtension.DEFAULT,
) {
    init {
        require(cacheSizeKiB == null || cacheSizeKiB > 0) { "cacheSizeKiB must be > 0" }
        require(fixedHeapMiB == null || fixedHeapMiB in 1..1024) { "fixedHeapMiB must be in 1..1024" }
        require(yieldEveryOps >= 0) { "yieldEveryOps must be >= 0" }
    }

    /**
     * 파일 단위 옵션 (§51) — 한 파일의 모든 커넥션이 같아야 한다: 락 규약([locking]), JVM 페이지 캐시([jvmPageCache], 파일마다 하나),
     * 임시 저장소([tempStore]), ATTACH 디렉터리([attachDirs], 락 경로 해석이 파일 단위). 나머지는 런타임(커넥션) 단위라
     * [SqliteDataSource.getConnection] 에 커넥션마다 다르게 줄 수 있다.
     */
    internal fun fileLevel(): List<Any?> =
        listOf(locking, jvmPageCache, tempStore, attachDirs.map { it.toAbsolutePath().normalize() })

    /** 파일 단위 옵션 중 [other] 와 다른 것 (이름=이쪽/저쪽) — 비면 같다. */
    internal fun fileLevelDiff(other: SqliteOptions): List<String> = buildList {
        if (locking != other.locking) add("locking=$locking/${other.locking}")
        if (jvmPageCache != other.jvmPageCache) add("jvmPageCache=$jvmPageCache/${other.jvmPageCache}")
        if (tempStore != other.tempStore) add("tempStore=$tempStore/${other.tempStore}")
        if (fileLevel()[3] != other.fileLevel()[3]) add("attachDirs=$attachDirs/${other.attachDirs}")
    }

    companion object {
        /**
         * [attachDirs] 안의 호스트 파일을 `ATTACH` 할 때 쓸 guest 경로. POSIX 는 호스트 절대 경로 그대로,
         * Windows 는 `C:\dir\x.db` → `/C:/dir/x.db` (WASI 경로는 `/` 로 시작하고 `/` 로만 나뉜다).
         */
        @JvmStatic
        fun attachPath(hostFile: java.nio.file.Path): String {
            val a = hostFile.toAbsolutePath().normalize().toString()
            return if (java.io.File.separatorChar == '\\') "/" + a.replace('\\', '/') else a
        }
    }
}

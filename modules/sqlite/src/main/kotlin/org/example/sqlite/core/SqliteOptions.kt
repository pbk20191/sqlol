package org.example.sqlite.core

/** 임시 파일(sorter 스필, 임시 테이블/인덱스, VACUUM, statement 저널)을 어디에 둘지. */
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
 */
data class SqliteOptions @JvmOverloads constructor(
    val tempStore: TempStore = TempStore.DISK,
    val cacheSizeKiB: Int? = null,
    val jvmPageCache: Boolean = true,
) {
    init {
        require(cacheSizeKiB == null || cacheSizeKiB > 0) { "cacheSizeKiB must be > 0" }
    }
}

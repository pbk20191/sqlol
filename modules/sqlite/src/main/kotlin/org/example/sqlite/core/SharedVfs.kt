package org.example.sqlite.core

import java.util.concurrent.atomic.AtomicInteger

/**
 * 커넥션별 선형 메모리 모드(BUILD.md §21, §27)에서 런타임들이 같이 쓰는 VFS 상태.
 *
 * 커넥션마다 자기 [JvmVfsRuntime](= 자기 memory 0)를 갖는 대신, 프로세스 사이 공유에 해당하는 것만 여기 둔다:
 * 파일·shm 락, wal-index 공유 페이지([HeapShmPages], §41 — 같은 Page 객체를 모든 메모리에 꽂는다),
 * JVM 힙 페이지 캐시(쓰기 무효화가 모든 커넥션에 보여야 함).
 * 커넥션 = 프로세스 하나처럼 동작한다 (WASI fd 표·SQLite 전역 상태·C 힙이 모두 따로).
 */
internal class SharedVfs {
    val locks = JvmVfsLocks()
    val shmPages = HeapShmPages()
    val pageCache = JvmPageCache()
    private val ids = AtomicInteger(0)

    /** 런타임마다 고유 번호 — VFS conn 키(파일 핸들 포인터)의 상위 32비트로 붙여 메모리 사이 충돌을 막는다. */
    fun nextRuntimeId(): Int = ids.incrementAndGet()
}

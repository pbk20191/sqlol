package org.example.sqlite.core

import java.util.concurrent.atomic.AtomicInteger

/**
 * 한 DB 파일의 JVM 안 조정 상태 — 네이티브 SQLite 의 프로세스 전역 inode 표(`unixInodeInfo`)에 해당 (§21, §27, §51).
 *
 * 파일마다 하나이고, 그 파일을 여는 런타임은 **메모리 모드와 상관없이** 모두 이것을 쓴다: 파일·shm 락, wal-index 공유 페이지
 * ([HeapShmPages], §41 — 같은 Page 객체를 모든 메모리에 꽂는다), JVM 힙 페이지 캐시(쓰기 무효화가 모든 커넥션에 보여야 함).
 * 그래서 런타임(= wasm 메모리 하나)은 커넥션 옵션대로 여럿 둘 수 있다 — 커넥션별 모드의 런타임, 공유 모드의 런타임(커넥션 여럿),
 * 서로 다른 메모리 설정의 런타임이 한 파일에 같이 붙는다. 런타임 = 프로세스 하나처럼 동작한다 (WASI fd 표·SQLite 전역 상태·C 힙이 따로).
 *
 * [nativeLocking] 은 락 규약 자체라 파일 단위다 (§32 — 한 파일을 두 규약으로 잠글 수 없다).
 */
internal class SharedVfs(val nativeLocking: Boolean = false) {
    val locks = JvmVfsLocks()
    val shmPages = HeapShmPages()
    val pageCache = JvmPageCache()
    private val ids = AtomicInteger(0)

    /** 런타임마다 고유 번호 — VFS conn 키(파일 핸들 포인터)의 상위 32비트로 붙여 메모리 사이 충돌을 막는다. */
    fun nextRuntimeId(): Int = ids.incrementAndGet()
}

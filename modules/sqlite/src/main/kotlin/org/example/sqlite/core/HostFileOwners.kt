package org.example.sqlite.core

import java.nio.file.Path
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * JVM 전역 메인 DB 파일 소유권 (§24) — **한 파일은 JVM 안에서 런타임 하나만 연다**.
 *
 * 왜: VFS 파일 락([JvmVfsLocks])과 wal-index(공유 페이지, §41)는 런타임 묶음(SharedVfs)마다 따로다. 두 런타임이 같은 파일을
 * 열면 서로의 WAL 락·인덱스를 못 봐서 쓰기가 조용히 사라진다 (실측: 각자 300건 쓰고 300건만 남음). 런타임의 자기 파일은
 * [DbOwnerLock] 으로 막혀 있었지만, ATTACH 는 VFS 를 바로 지나 이 보호를 우회했다.
 *
 * 이제 os_jvm.c 의 xOpen 이 메인 DB(자기 것이든 ATTACH 든)를 열 때마다 `vfs.open_main` 으로 여기를 거친다:
 *  - 같은 런타임이 이미 쥔 파일 → 허락 (참조 수 +1).
 *  - 다른 런타임이 쥔 파일 → SQLITE_CANTOPEN (ATTACH 가 즉시 "unable to open database" 로 실패; BUSY 면 busy_timeout 동안 재시도만 한다).
 *  - 아무도 안 쥔 파일 → [DbOwnerLock] 을 잡아(다른 프로세스까지 막음) 이 런타임 소유로, 마지막 핸들이 닫히면 반납.
 * [SqliteDataSource]·[SqliteWal]·JDBC 런타임의 자기 파일은 런타임 수명 내내 [pin] 으로 고정된다 (락은 그쪽 핸들 소유).
 *
 * 키는 호스트 실제 경로(`toAbsolutePath().normalize()`) — guest 경로는 런타임마다 매핑이 달라 같은 파일을 가리키지 못한다.
 * 심볼릭 링크로 같은 파일을 다른 이름으로 열면 못 잡는다 (toRealPath 는 아직 없는 파일에 못 쓴다).
 */
internal object HostFileOwners {
    private class Entry(val owner: Any, var refs: Int, val lock: DbOwnerLock?, val pinned: Boolean)

    private val lock = ReentrantLock()
    private val map = HashMap<Path, Entry>()

    private fun key(p: Path): Path = p.toAbsolutePath().normalize()

    /** 런타임의 자기 파일 — 런타임이 닫힐 때 [unpin]. 락은 호출측이 이미 쥐었다. */
    fun pin(path: Path, owner: Any) = lock.withLock {
        val k = key(path)
        val e = map[k]
        check(e == null || e.owner === owner) { "DB '$k' 은 같은 JVM 의 다른 런타임이 사용 중입니다" }
        map[k] = Entry(owner, e?.refs ?: 0, e?.lock, pinned = true)
    }

    fun unpin(path: Path, owner: Any) = lock.withLock {
        val k = key(path)
        if (map[k]?.owner === owner) map.remove(k)?.lock?.let { runCatching { it.close() } }
    }

    /** @return SQLite rc — 0 허락, 14 (SQLITE_CANTOPEN) 다른 소유자. 호스트 함수 경로라 예외를 던지지 않는다. */
    fun open(path: Path, owner: Any, sharedSidecar: Boolean = false): Int = lock.withLock {
        val k = key(path)
        val e = map[k]
        when {
            e == null -> {
                val ownerLock = try {
                    DbOwnerLock.acquire(k.parent, k.fileName.toString(), sharedSidecar)
                } catch (_: IllegalStateException) {
                    return 14                    // 같은 JVM 의 다른 런타임 또는 다른 프로세스
                } catch (_: Exception) {
                    null                         // 락을 못 거는 파일시스템(인메모리 등) — JVM 안 소유권만
                }
                map[k] = Entry(owner, 1, ownerLock, pinned = false)
                0
            }
            e.owner === owner -> { e.refs++; 0 }
            else -> 14
        }
    }

    fun close(path: Path, owner: Any) = lock.withLock {
        val k = key(path)
        val e = map[k] ?: return
        if (e.owner !== owner) return
        if (--e.refs <= 0 && !e.pinned) {
            map.remove(k)
            e.lock?.let { runCatching { it.close() } }
        }
    }
}

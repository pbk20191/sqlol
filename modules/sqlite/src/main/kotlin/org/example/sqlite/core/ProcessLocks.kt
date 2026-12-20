package org.example.sqlite.core

import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * §32 2단 락의 바깥 단 — [JvmVfsLocks](JVM 안 커넥션 간)가 **프로세스 수준 상태가 바뀔 때만** 부른다.
 * 락 키(guest 파일명)를 호스트 경로로 풀어 [HostFiles] 핸들을 쥐고, 그 파일의 fcntl 바이트 락을 잡고 푼다.
 * 호출은 항상 그 파일의 [JvmVfsLocks] 상태 락 아래에서 온다 (같은 이름에 대해 직렬).
 * 예외는 던지지 않는다 (호스트 함수 경로) — 실패는 `SQLITE_IOERR_LOCK`.
 */
internal class ProcessLocks(private val resolve: (String) -> Path?) {
    private val db = ConcurrentHashMap<String, HostFiles.Handle>()
    private class Shm(val h: HostFiles.Handle) { var held = 0 }
    private val shm = ConcurrentHashMap<String, Shm>()

    private fun open(path: Path?): HostFiles.Handle? = path?.let { runCatching { HostFiles.open(it) }.getOrNull() }

    /** 이 프로세스가 그 DB 파일에 쥔 레벨 (0..4). */
    fun level(name: String): Int = db[name]?.let { HostFiles.dbLevel(it) } ?: 0

    fun lockTo(name: String, level: Int): Int {
        val h = db[name] ?: open(resolve(name))?.also { db[name] = it } ?: return HostFiles.IOERR_LOCK
        val rc = HostFiles.dbLockTo(h, level)
        if (HostFiles.dbLevel(h) == 0) release(name)
        return rc
    }

    fun unlockTo(name: String, level: Int): Int {
        val h = db[name] ?: return 0
        val rc = HostFiles.dbUnlockTo(h, level)
        if (HostFiles.dbLevel(h) == 0) release(name)
        return rc
    }

    private fun release(name: String) { db.remove(name)?.let { HostFiles.close(it) } }

    /** 다른 프로세스가 RESERVED 를 쥐었나. */
    fun otherReserved(name: String): Boolean {
        db[name]?.let { return HostFiles.dbOtherReserved(it) }
        val h = open(resolve(name)) ?: return false
        try { return HostFiles.dbOtherReserved(h) } finally { HostFiles.close(h) }
    }

    fun shmLock(name: String, slot: Int, exclusive: Boolean): Int {
        val s = shm[name] ?: open(resolve(name)?.let { Path.of("$it-shm") })?.let { Shm(it) }?.also { shm[name] = it }
            ?: return HostFiles.IOERR_LOCK
        val rc = HostFiles.shmLock(s.h, slot, exclusive)
        if (rc == 0) s.held++ else if (s.held == 0) { shm.remove(name); HostFiles.close(s.h) }
        return rc
    }

    fun shmUnlock(name: String, slot: Int) {
        val s = shm[name] ?: return
        HostFiles.shmUnlock(s.h, slot)
        if (--s.held <= 0) { shm.remove(name); HostFiles.close(s.h) }
    }
}

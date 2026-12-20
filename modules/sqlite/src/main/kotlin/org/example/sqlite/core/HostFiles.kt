package org.example.sqlite.core

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * §32 네이티브 호환 락 — 프로세스 전역 호스트 파일 표 + 프로세스 수준 fcntl 바이트 락 (os_unix.c `unixInodeInfo` 역할).
 *
 * - 정규 경로 하나에 [FileChannel] 하나. 열 때마다 참조 +1, 닫을 때 -1 이고, 0 이 돼도 이 프로세스가 그 파일에 락을 쥐고 있으면
 *   마지막 락을 풀 때 닫는다. POSIX 는 한 파일의 **어떤** fd 를 닫아도 그 프로세스의 락이 전부 풀리므로, 같은 파일에 채널을
 *   둘 이상 열면 안 된다 (이 표가 그 함정을 막는 유일한 장치).
 * - 락은 전부 non-blocking `tryLock`. 실패 = `SQLITE_BUSY`, 예상 밖 예외 = `SQLITE_IOERR_LOCK` (호스트 함수에서 예외 금지).
 * - JVM 안 커넥션 간 상태는 [JvmVfsLocks] 가 맡고, 여기는 **프로세스 수준 전이** 만 받는다 (2단).
 */
internal object HostFiles {
    const val PENDING_BYTE = 0x40000000L
    const val RESERVED_BYTE = PENDING_BYTE + 1
    const val SHARED_FIRST = PENDING_BYTE + 2
    const val SHARED_SIZE = 510L
    const val SHM_BASE = 120L
    const val SHM_DMS = 128L
    const val SHM_NLOCK = 8

    private const val OK = 0
    private const val BUSY = 5
    const val IOERR_LOCK = 3850   // SQLITE_IOERR | (15<<8)

    private class Entry(val path: Path, val ch: FileChannel) {
        var refs = 0
        var dbLevel = 0
        var pending: FileLock? = null
        var reserved: FileLock? = null
        var sharedRange: FileLock? = null      // SHARED: shared 락, EXCLUSIVE: exclusive 락
        val slot = arrayOfNulls<FileLock>(SHM_NLOCK)
        val slotShared = IntArray(SHM_NLOCK)
        val slotExcl = BooleanArray(SHM_NLOCK)
        var dms: FileLock? = null
        var dmsUsers = 0

        fun holdsLocks(): Boolean = dbLevel != 0 || dms != null || slot.any { it != null }
    }

    /** 열린 파일 하나 (같은 경로의 핸들들은 채널·락 상태를 나눈다). */
    class Handle internal constructor(internal val e: Any) {
        @Volatile internal var closed = false
    }

    private val state = ReentrantLock()
    private val entries = HashMap<Path, Entry>()

    private fun key(p: Path): Path = p.toAbsolutePath().normalize()
    private val Handle.en: Entry get() = e as Entry

    /** 같은 정규 경로면 같은 채널을 나눈다 (refs+1). 없으면 만든다 (CREATE|READ|WRITE). */
    fun open(path: Path): Handle = state.withLock {
        val k = key(path)
        val e = entries[k] ?: Entry(k, FileChannel.open(k, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE))
            .also { entries[k] = it }
        e.refs++
        Handle(e)
    }

    /** refs-1. 0 이고 락이 없으면 채널을 닫는다. 멱등. */
    fun close(h: Handle) = state.withLock {
        if (h.closed) return@withLock
        h.closed = true
        val e = h.en
        e.refs--
        maybeClose(e)
    }

    private fun maybeClose(e: Entry) {
        if (e.refs > 0 || e.holdsLocks()) return
        entries.remove(e.path, e)
        runCatching { e.ch.close() }
    }

    fun isOpen(path: Path): Boolean = state.withLock { entries.containsKey(key(path)) }

    fun channel(h: Handle): FileChannel = h.en.ch

    // ---- I/O (위치 지정 — 채널은 스레드 안전, 상태 락 없음). 예외는 호출측(호스트 함수)이 rc 로 바꾼다. ----

    /** dst 가 꽉 차거나 파일 끝까지 읽는다. 읽은 바이트 수 (끝이면 그보다 적다). */
    fun read(h: Handle, dst: ByteBuffer, pos: Long): Int {
        var n = 0
        while (dst.hasRemaining()) {
            val r = h.en.ch.read(dst, pos + n)
            if (r < 0) break
            n += r
        }
        return n
    }

    fun write(h: Handle, src: ByteBuffer, pos: Long) {
        var p = pos
        while (src.hasRemaining()) p += h.en.ch.write(src, p)
    }

    fun size(h: Handle): Long = h.en.ch.size()
    fun truncate(h: Handle, size: Long) { h.en.ch.truncate(size) }
    fun sync(h: Handle, metadata: Boolean) { h.en.ch.force(metadata) }

    // ---- DB 파일 락 (os_unix.c unixLock/posixUnlock 순서) ----

    fun dbLevel(h: Handle): Int = state.withLock { h.en.dbLevel }

    private inline fun guarded(f: () -> Int): Int = try {
        f()
    } catch (e: IOException) {
        IOERR_LOCK
    } catch (e: OverlappingFileLockException) {
        IOERR_LOCK
    }

    /** 프로세스 수준 레벨을 [level] 까지 올린다 (이미 그 이상이면 OK). EXCLUSIVE 실패 시 PENDING 은 쥔 채로 BUSY (os_unix 와 같음). */
    fun dbLockTo(h: Handle, level: Int): Int = state.withLock {
        guarded {
            val e = h.en
            val ch = e.ch
            if (e.dbLevel >= level) return@guarded OK
            if (e.dbLevel == 0) {
                // SHARED: PENDING shared → SHARED 범위 shared → PENDING 해제
                val p = ch.tryLock(PENDING_BYTE, 1, true) ?: return@guarded BUSY
                val s = try { ch.tryLock(SHARED_FIRST, SHARED_SIZE, true) } finally { p.release() }
                    ?: return@guarded BUSY
                e.sharedRange = s
                e.dbLevel = 1
            }
            if (level == 2 && e.reserved == null) {
                e.reserved = ch.tryLock(RESERVED_BYTE, 1, false) ?: return@guarded BUSY
                e.dbLevel = 2
            }
            if (level >= 3 && e.pending == null) {
                e.pending = ch.tryLock(PENDING_BYTE, 1, false) ?: return@guarded BUSY
                e.dbLevel = 3
            }
            if (level == 4) {
                // Java 는 승격이 안 된다: shared 를 풀고 exclusive. PENDING 을 쥐고 있어 그 틈에 새 SHARED 는 못 들어온다.
                e.sharedRange?.release(); e.sharedRange = null
                val x = ch.tryLock(SHARED_FIRST, SHARED_SIZE, false)
                if (x == null) {
                    e.sharedRange = ch.tryLock(SHARED_FIRST, SHARED_SIZE, true) ?: return@guarded IOERR_LOCK
                    return@guarded BUSY
                }
                e.sharedRange = x
                e.dbLevel = 4
            }
            OK
        }
    }

    /** 프로세스 수준 레벨을 [level] (0 또는 1) 로 내린다. */
    fun dbUnlockTo(h: Handle, level: Int): Int = state.withLock {
        val e = h.en
        val rc = guarded {
            if (e.dbLevel <= level) return@guarded OK
            val ch = e.ch
            var rc = OK
            if (level == 1 && e.sharedRange?.isShared == false) {
                // EXCLUSIVE → SHARED: exclusive 를 풀고 shared 를 다시 (PENDING 을 아직 쥐어 틈이 안전)
                e.sharedRange?.release(); e.sharedRange = null
                e.sharedRange = ch.tryLock(SHARED_FIRST, SHARED_SIZE, true)
                if (e.sharedRange == null) rc = IOERR_LOCK
            }
            e.pending?.release(); e.pending = null
            e.reserved?.release(); e.reserved = null
            if (level == 0) { e.sharedRange?.release(); e.sharedRange = null }
            e.dbLevel = if (level == 0 || e.sharedRange == null) 0 else 1
            rc
        }
        maybeClose(e)
        rc
    }

    /** 다른 프로세스가 RESERVED 를 쥐었나. 이 프로세스가 쥐었으면 false (그건 안쪽 [JvmVfsLocks] 가 안다). */
    fun dbOtherReserved(h: Handle): Boolean = state.withLock {
        val e = h.en
        if (e.reserved != null) return@withLock false
        try {
            val l = e.ch.tryLock(RESERVED_BYTE, 1, true) ?: return@withLock true
            l.release()
            false
        } catch (x: IOException) {
            false
        } catch (x: OverlappingFileLockException) {
            false
        }
    }

    // ---- -shm 락 (슬롯 = 120+i, DMS = 128) ----

    /** 프로세스 수준 슬롯 상태가 바뀔 때만 실제 1바이트 락. wal.c 는 shm 락을 제자리 승격하지 않는다. */
    fun shmLock(h: Handle, slot: Int, exclusive: Boolean): Int = state.withLock {
        guarded {
            val e = h.en
            if (slot !in 0 until SHM_NLOCK) return@guarded 21
            if (exclusive) {
                if (e.slotExcl[slot]) return@guarded OK
                if (e.slotShared[slot] > 0) return@guarded BUSY   // 안쪽이 막았어야 한다
                e.slot[slot] = e.ch.tryLock(SHM_BASE + slot, 1, false) ?: return@guarded BUSY
                e.slotExcl[slot] = true
            } else {
                if (e.slotExcl[slot]) return@guarded BUSY
                if (e.slotShared[slot] == 0) e.slot[slot] = e.ch.tryLock(SHM_BASE + slot, 1, true) ?: return@guarded BUSY
                e.slotShared[slot]++
            }
            OK
        }
    }

    fun shmUnlock(h: Handle, slot: Int) = state.withLock {
        val e = h.en
        if (slot !in 0 until SHM_NLOCK) return@withLock
        if (e.slotExcl[slot]) {
            e.slotExcl[slot] = false
        } else if (e.slotShared[slot] > 0) {
            if (--e.slotShared[slot] > 0) return@withLock
        } else return@withLock
        runCatching { e.slot[slot]?.release() }
        e.slot[slot] = null
        maybeClose(e)
    }

    /**
     * 이 프로세스가 그 `-shm` 을 처음 쓸 때: DMS exclusive 가 되면 유일한 사용자 → 0 바이트로 잘라 오래된 wal-index 를 무효화 →
     * 풀고 shared. 안 되면 다른 프로세스가 쓰는 중 → shared. Java 는 강등이 안 돼 exclusive→shared 사이에 틈이 있다: 그 틈에 들어온
     * 프로세스도 자기가 첫 번째로 보고 자르지만, 아직 아무도 wal-index 를 쓰지 않은 시점이라 결과가 같다.
     */
    fun dmsAttach(h: Handle): Int = state.withLock {
        guarded {
            val e = h.en
            if (e.dmsUsers == 0) {
                val x = e.ch.tryLock(SHM_DMS, 1, false)
                if (x != null) {
                    try { e.ch.truncate(0) } finally { x.release() }
                }
                e.dms = e.ch.tryLock(SHM_DMS, 1, true) ?: return@guarded BUSY
            }
            e.dmsUsers++
            OK
        }
    }

    fun dmsDetach(h: Handle) = state.withLock {
        val e = h.en
        if (e.dmsUsers == 0) return@withLock
        if (--e.dmsUsers == 0) {
            runCatching { e.dms?.release() }
            e.dms = null
            maybeClose(e)
        }
    }
}

package org.example.sqlite.core

import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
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
 * - **인터럽트 금지**: `FileChannel` 의 read/write/size/truncate/force/map 은 호출 스레드가 인터럽트돼 있으면 채널을 닫는다
 *   (`ClosedByInterruptException`) — 그러면 그 fd 의 락이 프로세스 전체에서 풀린다. guest 코드는 호출자 스레드에서 돌므로
 *   (`Future.cancel(true)` 등) I/O 는 같은 fd 의 [RandomAccessFile] (인터럽트 무관) 로, 매핑은 호출마다 인터럽트되지 않는 가상 스레드에서 한다.
 *   락(`tryLock`/`release`)은 인터럽트와 무관하다.
 */
internal object HostFiles {
    const val PENDING_BYTE = 0x40000000L
    const val RESERVED_BYTE = PENDING_BYTE + 1
    const val SHARED_FIRST = PENDING_BYTE + 2
    const val SHARED_SIZE = 510L
    const val SHM_BASE = 120L
    const val SHM_DMS = 128L
    const val SHM_NLOCK = 8
    /** 파일당 읽기 fd 수 (§37). 코어 수 이상은 이득이 없다. */
    private val READ_STRIPES = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)

    private const val OK = 0
    /** WAL 프레임 헤더 크기 (`WAL_FRAME_HDRSIZE`). */
    private const val WAL_FRAME_HDR = 24
    /** 들고 있을 쓰기 크기 — SQLite 페이지 크기 범위 (512..65536). */
    private const val HOLD_MIN = 512
    private const val HOLD_MAX = 65536
    private const val BUSY = 5
    const val IOERR_LOCK = 3850   // SQLITE_IOERR | (15<<8)

    private class Entry(val path: Path, val raf: RandomAccessFile) {
        val ch: FileChannel = raf.channel
        /** [raf] 의 파일 위치(seek)를 나누므로 I/O 는 직렬. */
        val io = ReentrantLock()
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
        /** [extendShm] 의 O_APPEND fd (지연 생성). */
        var append: FileOutputStream? = null
        /**
         * 읽기 전용 fd 줄무늬 (§37) — [raf] 하나를 seek+read 로 직렬화하면 동시 읽기가 막힌다. 줄마다 자기 fd·자기 위치.
         * 닫기는 [raf] 와 같이 **락이 없을 때만** ([maybeClose]) — POSIX 는 아무 fd 나 닫으면 그 파일의 락이 전부 풀린다.
         */
        val readers = arrayOfNulls<RandomAccessFile>(READ_STRIPES)
        val readLocks = Array(READ_STRIPES) { ReentrantLock() }

        fun holdsLocks(): Boolean = dbLevel != 0 || dms != null || slot.any { it != null }

        /** WAL 프레임 쓰기 합치기 (§58) 대상 — `-wal` 파일만. */
        val wal = path.fileName.toString().endsWith("-wal")
        /** 들고 있는 페이지: [frame] 의 [WAL_FRAME_HDR] 부터 [heldLen] 바이트, 파일 위치 [heldPos]. [io] 아래에서만 바꾼다. */
        @Volatile var held = false
        var frame = ByteArray(0)
        var heldPos = 0L
        var heldLen = 0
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
        val e = entries[k] ?: Entry(k, RandomAccessFile(k.toFile(), "rw")).also { entries[k] = it }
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
        runCatching { flushHeldLocked(e) }
        entries.remove(e.path, e)
        runCatching { e.raf.close() }
        runCatching { e.append?.close() }
        e.readers.forEach { r -> runCatching { r?.close() } }
    }

    fun isOpen(path: Path): Boolean = state.withLock { entries.containsKey(key(path)) }


    // ---- I/O (위치 지정 — 채널은 스레드 안전, 상태 락 없음). 예외는 호출측(호스트 함수)이 rc 로 바꾼다. ----

    /** dst(힙 버퍼)가 꽉 차거나 파일 끝까지 읽는다. 읽은 바이트 수 (끝이면 그보다 적다). */
    fun read(h: Handle, dst: ByteBuffer, pos: Long): Int {
        val e = h.en
        if (e.held) flushHeldLocked(e)
        val a = dst.array(); val off = dst.arrayOffset() + dst.position(); val len = dst.remaining()
        var n = 0
        // 비어 있는 줄을 먼저 찾고, 다 차 있으면 스레드별 줄에서 기다린다
        val start = (Thread.currentThread().threadId() % READ_STRIPES).toInt()
        var i = start
        var lk = e.readLocks[i]
        if (!lk.tryLock()) {
            var got = false
            for (k in 1 until READ_STRIPES) { i = (start + k) % READ_STRIPES; lk = e.readLocks[i]; if (lk.tryLock()) { got = true; break } }
            if (!got) { i = start; lk = e.readLocks[i]; lk.lock() }
        }
        try {
            val f = e.readers[i] ?: reader(e, i)
            f.seek(pos)
            while (n < len) {
                val r = f.read(a, off + n, len - n)
                if (r < 0) break
                n += r
            }
        } finally { lk.unlock() }
        dst.position(dst.position() + n)
        return n
    }

    /** 줄 [i] 의 읽기 fd 를 연다 (그 줄의 락 아래). 엔트리가 닫히는 중이면 [state] 와 순서가 엇갈리지 않게 state 아래에서. */
    private fun reader(e: Entry, i: Int): RandomAccessFile = state.withLock {
        e.readers[i] ?: RandomAccessFile(e.path.toFile(), "r").also { e.readers[i] = it }
    }

    /**
     * src(힙 버퍼)를 전부 쓴다.
     *
     * §58 WAL 프레임 쓰기 합치기: SQLite 는 프레임마다 페이지를 먼저 쓰고 그 바로 앞 24바이트에 헤더를 쓴다 (`walWriteOneFrame`).
     * `-wal` 의 [HOLD_MIN]..[HOLD_MAX] 바이트 쓰기는 바로 쓰지 않고 들고 있다가, 다음 쓰기가 그 앞의 헤더면 둘을 한 번에 쓴다
     * (seek+write 4번 → 2번). 그 밖의 쓰기·읽기·크기·자르기·sync·닫기는 들고 있던 것을 먼저 써서 순서를 그대로 지킨다.
     */
    fun write(h: Handle, src: ByteBuffer, pos: Long) {
        val e = h.en
        val a = src.array(); val off = src.arrayOffset() + src.position(); val n = src.remaining()
        e.io.withLock {
            if (e.held) {
                if (n == WAL_FRAME_HDR && pos + WAL_FRAME_HDR == e.heldPos) {
                    System.arraycopy(a, off, e.frame, 0, n)
                    e.held = false   // 실패해도 버린다 — 헤더 쓰기가 실패한 프레임은 SQLite 가 무효로 보고 다시 쓴다
                    rawWrite(e, pos, e.frame, 0, n + e.heldLen)
                    src.position(src.limit())
                    return
                }
                flushHeld(e)
            }
            if (e.wal && n in HOLD_MIN..HOLD_MAX) {
                if (e.frame.size < WAL_FRAME_HDR + n) e.frame = ByteArray(WAL_FRAME_HDR + n)
                System.arraycopy(a, off, e.frame, WAL_FRAME_HDR, n)
                e.heldPos = pos; e.heldLen = n; e.held = true
            } else rawWrite(e, pos, a, off, n)
        }
        src.position(src.limit())
    }

    private fun rawWrite(e: Entry, pos: Long, a: ByteArray, off: Int, n: Int) {
        e.raf.seek(pos)
        e.raf.write(a, off, n)
    }

    /** [e.io] 아래에서. 쓰기가 실패하면 그대로 들고 있어 다음 동작이 다시 시도한다 (예외는 그 동작의 오류가 된다). */
    private fun flushHeld(e: Entry) {
        if (!e.held) return
        rawWrite(e, e.heldPos, e.frame, WAL_FRAME_HDR, e.heldLen)
        e.held = false
    }

    private fun flushHeldLocked(e: Entry) { e.io.withLock { flushHeld(e) } }

    fun size(h: Handle): Long { val e = h.en; if (e.held) flushHeldLocked(e); return e.raf.length() }
    fun truncate(h: Handle, size: Long) { val e = h.en; e.io.withLock { flushHeld(e); e.raf.setLength(size) } }
    /** `RandomAccessFile` 은 fdatasync 구분이 없다 — 항상 fsync. */
    @Suppress("UNUSED_PARAMETER")
    fun sync(h: Handle, metadata: Boolean) { val e = h.en; if (e.held) flushHeldLocked(e); e.raf.fd.sync() }

    /**
     * [arena] 수명의 매핑 (그 arena 를 닫으면 바로 풀린다). GC 에 맡기면 안 된다: Windows 는 매핑이 남은 파일을 자를 수 없어
     * 다음 연결의 DMS 절단이 실패하고, POSIX 에서도 네이티브가 지운 `-shm`(옛 inode)을 계속 쥐게 된다.
     *
     * **[executor] 에서 매핑한다 (§45)** — `FileChannel.map` 은 호출 스레드가 인터럽트되면 채널을 닫는데, 그 채널(=fd)은 이 프로세스가
     * 같이 쓰는 `-shm` 엔트리라 다른 커넥션이 깨지고 POSIX 는 그 파일의 fcntl 락이 **전부** 풀린다. 같은 스레드에서 인터럽트를 막는
     * 공개 API 는 없으므로 (플래그를 지워도 매핑 도중의 인터럽트와 경쟁, `FileChannelImpl.setUninterruptible` 은 내부 API)
     * 실행기에 맡기고, 호출자는 인터럽트를 받지 않고 끝까지 기다린 뒤 인터럽트 상태를 되살린다.
     */
    fun mapBuffer(h: Handle, pos: Long, size: Long, executor: ExecutorService): ShmMapping {
        val fut = executor.submit(Callable { ShmMapping.map(h.en.ch, pos, size) })
        var interrupted = false
        try {
            while (true) {
                try { return fut.get() } catch (_: InterruptedException) { interrupted = true }
                  catch (x: ExecutionException) { throw x.cause ?: x }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }

    // ---- DB 파일 락 (os_unix.c unixLock/posixUnlock 순서) ----

    fun dbLevel(h: Handle): Int = state.withLock { h.en.dbLevel }

    private inline fun guarded(f: () -> Int): Int = try {
        f()
    } catch (e: IOException) {
        IOERR_LOCK
    } catch (e: RuntimeException) {
        // 겹침(OverlappingFileLockException), 읽기 전용 채널의 exclusive(NonWritableChannelException) 등 — 호스트 함수 경로라 rc 로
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
                rel(e.sharedRange); e.sharedRange = null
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
                rel(e.sharedRange); e.sharedRange = null
                e.sharedRange = ch.tryLock(SHARED_FIRST, SHARED_SIZE, true)
                if (e.sharedRange == null) rc = IOERR_LOCK
            }
            rel(e.pending); e.pending = null
            rel(e.reserved); e.reserved = null
            if (level == 0) { rel(e.sharedRange); e.sharedRange = null }
            e.dbLevel = if (level == 0 || e.sharedRange == null) 0 else 1
            rc
        }
        maybeClose(e)
        rc
    }

    /** 해제 실패(채널이 이미 닫힘 등)해도 상태는 비운다 — 호출측이 필드를 null 로 만든다. */
    private fun rel(l: FileLock?) { runCatching { l?.release() } }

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

    /**
     * `-shm` 을 [need] 바이트 이상으로 늘린다 — **O_APPEND 로 끝에 0 을 덧붙이기만** 한다. 덧붙이기는 커널이 그 순간의 EOF 에 원자적으로
     * 쓰므로 남(네이티브 writer)이 그 사이 늘리고 써 넣은 바이트를 절대 덮지 않는다 (확인-후-pwrite 는 덮을 수 있었다). 그래서 WAL
     * 쓰기 락 없이 읽기 쪽도 늘릴 수 있다 — 네이티브는 32KiB region 단위로 키우고 우리는 64KiB 쌍으로 매핑하므로 필요하다.
     * 경합으로 조금 더 커질 수는 있다 (무해 — wal.c 는 새 region 의 해시 테이블을 쓰기 전에 0 으로 채운다).
     *
     * 예외: 덧붙일 구간이 락 바이트(120..128)를 덮는 경우(= 빈 `-shm`)는 **마지막 바이트 하나만** `need-1` 에 써서 늘린다.
     * Windows 바이트 락은 강제 락이라 모든 연결 프로세스가 shared 로 쥔 DMS 바이트를 쓰기로 덮을 수 없고, Java `setLength` 로
     * 늘리는 것도 그 아래에 락 바이트가 있으면 거부된다 (실측, os_win 의 `SetEndOfFile` 과 다름). 빈 파일을 늘리는 쪽은
     * `bExtend` (WAL 쓰기 락·복구) 를 가진 writer 하나뿐이라 확인-후-쓰기 경합이 없다 ([FileShmSource] 는 빈 파일 + `bExtend == 0` 이면 0).
     */
    fun extendShm(h: Handle, need: Long): Int = state.withLock {
        guarded {
            val e = h.en
            var size = size(h)
            if (size < need && size <= SHM_DMS) {
                e.io.withLock { e.raf.seek(need - 1); e.raf.write(0) }
                size = size(h)
            }
            if (size < need) {
                // 추가 fd: 닫으면 POSIX 가 이 프로세스의 락을 푼다 — raf 와 같이 maybeClose (락이 없을 때) 에서만 닫는다
                val app = e.append ?: FileOutputStream(e.path.toFile(), true).also { e.append = it }
                while (size < need) {
                    app.write(ByteArray((need - size).toInt()))
                    size = size(h)
                }
            }
            OK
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
        rel(e.slot[slot])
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
                    try { e.io.withLock { resetShm(e) } } finally { rel(x) }
                }
                e.dms = e.ch.tryLock(SHM_DMS, 1, true) ?: return@guarded BUSY
            }
            e.dmsUsers++
            OK
        }
    }

    /**
     * 유일한 사용자(DMS exclusive)가 된 `-shm` 을 처음 상태로 — os_unix/os_win 은 0 바이트로 자른다. 자르기가 실패하면
     * (Windows 에서 이 프로세스의 매핑이 남은 경우: Java 21 + Unsafe 없음, §39) **내용을 0 으로 덮는다**: 헤더가 0 이면 SQLite 는
     * 초기화 안 됨으로 보고 WAL 에서 복구하며 해시 블록도 쓰기 전에 0 으로 채운다 → 결과가 같다. 다른 프로세스는 붙어 있지 않다.
     */
    private fun resetShm(e: Entry) {
        if (!forceZeroFillForTest) {
            try { e.raf.setLength(0); return } catch (_: java.io.IOException) { }
        }
        val len = e.raf.length()
        val zeros = ByteArray(64 * 1024)
        var pos = 0L
        while (pos < len) {
            val n = minOf(zeros.size.toLong(), len - pos).toInt()
            e.raf.seek(pos); e.raf.write(zeros, 0, n)
            pos += n
        }
    }

    /** 테스트 전용 — [resetShm] 의 0 채우기 대체 경로를 강제 (Java 21 + Unsafe 없는 Windows 의 경로를 JDK 25 에서 밟는다). */
    @Volatile internal var forceZeroFillForTest = false

    fun dmsDetach(h: Handle) = state.withLock {
        val e = h.en
        if (e.dmsUsers == 0) return@withLock
        if (--e.dmsUsers == 0) {
            rel(e.dms)
            e.dms = null
            maybeClose(e)
        }
    }
}

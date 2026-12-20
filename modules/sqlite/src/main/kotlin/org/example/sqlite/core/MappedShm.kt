package org.example.sqlite.core

import java.lang.foreign.Arena
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * §32 mapped `-shm` — 한 런타임(linear memory)의 wal-index 를 네이티브 SQLite 와 같은 `<db>-shm` 파일로.
 *
 * region 쌍(`iRegion/2`)마다 arena 의 64KiB 정렬 페이지 하나를 배정하고, 그 페이지를 파일의 `[pair*64KiB, +64KiB)` 를 매핑한
 * 페이지([BufferPage]/[SegmentPage])로 교체한다. guest 에게 주소를 주기 **전** 에 교체하므로 경합이 없다.
 * `-shm` 은 64KiB 단위로 키운다 (파일이 비었거나 없고 `bExtend == 0` 이면 0 — os_unix.c 와 같음).
 *
 * 사용자 = 이 런타임에서 그 파일을 매핑한 커넥션들. 처음 사용자가 [HostFiles.dmsAttach] (첫 프로세스면 절단), 마지막 사용자가
 * 풀 때 매핑을 전부 거두고 [HostFiles.dmsDetach] — `deleteFlag` 면 os_unix.c 처럼 파일을 지운다 (wal.c 는 DB EXCLUSIVE 를 얻은 =
 * 전체 마지막 연결일 때만 준다). 연결이 없는데 매핑을 들고 있으면 네이티브가 지운 파일(옛 inode)을 계속 보게 되므로 반드시 거둔다.
 */
internal class MappedShm(
    private val mem: PagedMemory,
    /** arena 첫 페이지 번호 (64KiB 단위) 와 페이지 수. */
    private val firstPage: Int,
    pageCount: Int,
    private val resolve: (String) -> Path?,
) {
    private class Pair(val page: Int, val arena: Arena?)
    private class State(val path: Path, val h: HostFiles.Handle) {
        val users = HashSet<Long>()
        val pairs = HashMap<Int, Pair>()
    }

    private val lock = ReentrantLock()
    private val states = HashMap<String, State>()
    private val free = ArrayDeque<Int>().apply { for (i in 0 until pageCount) addLast(firstPage + i) }
    private val direct = mem.allocator() === BufferPage.direct()

    /** 포인터, 0 (없음), 또는 -rc. 예외를 던지지 않는다 (호스트 함수). */
    fun map(conn: Long, name: String, iRegion: Int, szRegion: Int, bExtend: Int): Int = lock.withLock {
        try {
            if (szRegion != REGION) return@withLock -SQLITE_IOERR_SHMMAP
            val st = states[name] ?: run {
                val db = resolve(name) ?: return@withLock -SQLITE_IOERR_SHMOPEN
                val path = Path.of("$db-shm")
                val h = HostFiles.open(path)
                val rc = HostFiles.dmsAttach(h)
                if (rc != 0) { HostFiles.close(h); return@withLock -rc }
                State(path, h).also { states[name] = it }
            }
            st.users += conn
            val pairNo = iRegion / 2
            val pair = st.pairs[pairNo] ?: run {
                val need = (pairNo + 1).toLong() * Page.SIZE
                val size = HostFiles.size(st.h)
                if (size < need) {
                    if (size == 0L && bExtend == 0) return@withLock 0
                    HostFiles.write(st.h, ByteBuffer.wrap(ByteArray(1)), need - 1)   // 0 으로 늘린다
                }
                val page = free.removeFirstOrNull() ?: return@withLock -SQLITE_IOERR_SHMMAP
                val ch: FileChannel = HostFiles.channel(st.h)
                val off = pairNo.toLong() * Page.SIZE
                val p = try {
                    if (direct) Pair(page, null).also { mem.replacePage(page, BufferPage(ch.map(FileChannel.MapMode.READ_WRITE, off, Page.SIZE.toLong()))) }
                    else {
                        val a = Arena.ofShared()
                        try {
                            mem.replacePage(page, SegmentPage(ch.map(FileChannel.MapMode.READ_WRITE, off, Page.SIZE.toLong(), a)))
                        } catch (t: Throwable) { a.close(); throw t }
                        Pair(page, a)
                    }
                } catch (t: Throwable) { free.addFirst(page); throw t }
                st.pairs[pairNo] = p
                p
            }
            pair.page * Page.SIZE + (iRegion % 2) * REGION
        } catch (e: Exception) {
            -SQLITE_IOERR_SHMMAP
        }
    }

    /** 커넥션 하나가 shm 을 놓는다 (`xShmUnmap`). 이 런타임의 마지막 사용자면 매핑을 거둔다. */
    fun unmap(conn: Long, name: String, deleteFlag: Boolean) = lock.withLock {
        val st = states[name] ?: return@withLock
        if (!st.users.remove(conn) || st.users.isNotEmpty()) return@withLock
        tearDown(name, st)
        if (deleteFlag) runCatching { Files.deleteIfExists(st.path) }
    }

    /** 런타임을 닫을 때 — 남은 매핑 전부. */
    fun closeAll() = lock.withLock { states.entries.toList().forEach { (n, st) -> tearDown(n, st) } }

    private fun tearDown(name: String, st: State) {
        states.remove(name)
        for (p in st.pairs.values) {
            runCatching { mem.replacePage(p.page, mem.allocator().allocate()) }
            runCatching { p.arena?.close() }   // ByteBuffer 매핑은 GC 가 푼다
            free.addLast(p.page)
        }
        st.pairs.clear()
        HostFiles.dmsDetach(st.h)
        HostFiles.close(st.h)
    }

    companion object {
        const val REGION = 32768
        private const val SQLITE_IOERR_SHMOPEN = 4618
        private const val SQLITE_IOERR_SHMMAP = 5386
    }
}

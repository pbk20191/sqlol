package org.example.sqlite.core

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * §32 mapped `-shm` — 한 런타임(linear memory)의 wal-index 를 네이티브 SQLite 와 같은 `<db>-shm` 파일로.
 *
 * region 쌍(`iRegion/2`)마다 arena 의 64KiB 정렬 페이지 하나를 배정하고, 그 페이지를 파일의 `[pair*64KiB, +64KiB)` 를 매핑한
 * [BufferPage] 로 교체한다 (메모리 백엔드와 무관). guest 에게 주소를 주기 **전** 에 교체하므로 경합이 없다.
 * `-shm` 은 64KiB 단위로 키운다 (파일이 비었거나 없고 `bExtend == 0` 이면 0 — os_unix.c 와 같음).
 *
 * 사용자 = 이 런타임에서 그 파일을 매핑한 커넥션들. 처음 사용자가 [HostFiles.dmsAttach] (첫 프로세스면 절단), 마지막 사용자가
 * 풀 때 매핑을 전부 거두고 [HostFiles.dmsDetach] — `deleteFlag` 면 os_unix.c 처럼 파일을 지운다 (wal.c 는 DB EXCLUSIVE 를 얻은 =
 * 전체 마지막 연결일 때만 준다). 연결이 없는데 매핑을 들고 있으면 네이티브가 지운 파일(옛 inode)을 계속 보게 되므로 반드시 거둔다.
 */
internal class MappedShm(
    private val mem: PagedMemory,
    /** 이 런타임이 region 쌍에 쓸 수 있는 64KiB 페이지 상한 (넘으면 SHMMAP). */
    private val maxPages: Int,
    private val resolve: (String) -> Path?,
) {
    /** [mapping] = 그 쌍의 매핑 — 페이지를 되돌린 뒤 바로 푼다 ([ShmMapping.release], §39: 22+ Arena / 21 invokeCleaner). */
    private class Pair(val page: Int, val mapping: ShmMapping)
    private class State(val path: Path, val h: HostFiles.Handle) {
        val users = HashSet<Long>()
        val pairs = HashMap<Int, Pair>()
    }

    private val lock = ReentrantLock()
    private val states = HashMap<String, State>()
    /** 풀린 페이지 (재사용). 페이지는 malloc 으로 받은 뒤 런타임이 끝날 때까지 돌려주지 않는다. */
    private val free = ArrayDeque<Int>()
    private var allocated = 0

    /**
     * 포인터, 0 (없음), 또는 -rc. 예외를 던지지 않는다 (호스트 함수).
     * @param malloc 새 페이지가 필요할 때만 — 호출한 인스턴스의 guest malloc (바이트 → 포인터, 실패 0). 2페이지를 받아 64KiB 정렬된 1페이지를 쓴다.
     */
    fun map(conn: Long, name: String, iRegion: Int, szRegion: Int, bExtend: Int, malloc: (Int) -> Int): Int = lock.withLock {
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
                    // 끝에 덧붙이기만 하므로 읽기 쪽도 늘린다 (네이티브의 32KiB region 하나만 있을 때) — HostFiles.extendShm
                    val rc = HostFiles.extendShm(st.h, need)
                    if (rc != 0) return@withLock -rc
                }
                val page = free.removeFirstOrNull() ?: run {
                    // 지연 할당: 커넥션별 모드에서 런타임마다 8MiB 를 미리 잡지 않게 (보통 한 쌍 = 프레임 ~8천 개면 충분)
                    if (allocated >= maxPages) return@withLock -SQLITE_IOERR_SHMMAP
                    val raw = malloc(2 * Page.SIZE)
                    if (raw == 0) return@withLock -SQLITE_IOERR_SHMMAP
                    allocated++
                    (raw + Page.SIZE - 1) / Page.SIZE
                }
                val off = pairNo.toLong() * Page.SIZE
                // 메모리 백엔드와 무관하게 항상 BufferPage(DirectByteBuffer): HEAP(SegmentPage) 메모리에 매핑 세그먼트를 섞으면
                // 세그먼트 접근 인라인 코드의 프로필이 갈라져 C2 가 재컴파일 한도를 소진 → grow 2.2배 (BUILD §32 성능)
                val mapping = try { HostFiles.mapBuffer(st.h, off, Page.SIZE.toLong()) } catch (t: Throwable) { free.addFirst(page); throw t }
                try {
                    mem.replacePage(page, BufferPage(mapping.buffer()))
                } catch (t: Throwable) { free.addFirst(page); runCatching { mapping.release() }; throw t }
                val p = Pair(page, mapping)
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

    /** wal-index 헤더의 캐시 일관성용 값 (§37, [JvmPageCache.observeWalIndex]). */
    class WalIndexHeader(val salt: Long, val nBackfill: Int, val mxFrame: Int, val szPage: Int)

    /**
     * region 0 의 `WalIndexHdr` 두 벌(0..48, 48..96)이 같을 때만 (writer 는 [1] 을 먼저 쓰고 barrier 후 [0] — 같으면 찢어지지 않은 값),
     * 그리고 `WalCkptInfo.nBackfill`(96). 아직 매핑 안 됐거나 계속 다르면 null (호출측이 캐시를 비운다).
     * 오프셋: mxFrame 16, szPage(u16) 14, aSalt 32..40.
     */
    fun walIndexHeader(name: String): WalIndexHeader? {
        val base = lock.withLock { states[name]?.pairs?.get(0)?.page } ?: return null
        val a = base * Page.SIZE
        repeat(4) {
            val h0 = mem.readBytes(a, 48); val h1 = mem.readBytes(a + 48, 48)
            val nBackfill = mem.readInt(a + 96)
            if (h0.contentEquals(h1)) {
                val bb = java.nio.ByteBuffer.wrap(h0).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                return WalIndexHeader(bb.getLong(32), nBackfill, bb.getInt(16), bb.getShort(14).toInt() and 0xffff)
            }
            Thread.onSpinWait()
        }
        return null
    }

    /** 런타임을 닫을 때 — 남은 매핑 전부. */
    fun closeAll() = lock.withLock { states.entries.toList().forEach { (n, st) -> tearDown(n, st) } }

    private fun tearDown(name: String, st: State) {
        states.remove(name)
        for (p in st.pairs.values) {
            runCatching { mem.replacePage(p.page, mem.allocator().allocate()) }
            // 바로 푼다 (GC 를 기다리면 Windows 에서 다음 DMS 절단이 실패). guest 는 이미 이 쌍을 안 쓴다 (마지막 사용자가 unmap) —
            // 그래도 늦게 닿으면 IllegalStateException(닫힌 세션)이지 잘못된 메모리 접근이 아니다.
            runCatching { p.mapping.release() }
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

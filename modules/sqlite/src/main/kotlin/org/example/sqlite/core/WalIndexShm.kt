package org.example.sqlite.core

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 한 런타임(linear memory)의 wal-index — **모든 모드의 단일 백엔드** (§41, §32 MappedShm 의 일반화).
 *
 * region 쌍(`iRegion/2`)마다 guest 주소 공간의 64KiB 정렬 페이지 슬롯 하나를 잡고, 그 슬롯을 [Source] 가 주는 **공유 [Page]** 로
 * 교체한다 ([PagedMemory.replacePage]). guest 에게 주소를 주기 **전** 에 교체하므로 경합이 없다. 그 뒤로는 복사·동기화가 없다 —
 * 같은 Page 객체(또는 같은 파일 매핑)를 쓰는 모든 메모리가 같은 바이트를 본다.
 *  - JVM 락 ([HeapShmPages]): 파일·쌍마다 힙 Page 하나를 DataSource 묶음이 나눠 쓴다 (커넥션별 모드의 메모리들끼리도).
 *  - 네이티브 락 ([FileShmSource]): `<db>-shm` 파일의 그 쌍을 매핑한 [BufferPage] — 다른 프로세스·네이티브 SQLite 와 공유.
 *
 * 사용자 = 이 런타임에서 그 파일을 매핑한 커넥션들. 처음 사용자가 [Source.attach], 마지막 사용자가 풀 때 슬롯을 런타임의 새 페이지로
 * 되돌리고 [Attached.detach].
 */
internal class WalIndexShm(
    private val mem: PagedMemory,
    /** 이 런타임이 region 쌍에 쓸 수 있는 64KiB 슬롯 상한 (넘으면 SHMMAP). */
    private val maxPages: Int,
    private val source: Source,
) {
    /** 파일 하나의 공유 페이지 공급자. */
    interface Source {
        /** 이 런타임의 그 파일 첫 사용자. 실패는 [ShmError]. */
        fun attach(name: String): Attached
    }

    interface Attached {
        /**
         * 쌍 [pairNo] 의 공유 페이지. null = 아직 없고 만들지 않음 (비었고 `bExtend == 0` — os_unix.c 와 같음).
         * [allocate] = 이 런타임 메모리와 같은 종류의 새 (0) 페이지.
         */
        fun pair(pairNo: Int, bExtend: Boolean, allocate: () -> Page): Shared?
        /** 이 런타임의 마지막 사용자가 놓았다. [deleteFlag] = wal.c 가 DB EXCLUSIVE 를 얻은 (전체 마지막 연결) 경우. */
        fun detach(deleteFlag: Boolean)
    }

    /** [release] = 슬롯을 되돌린 뒤 부른다 (매핑이면 즉시 해제). */
    class Shared(val page: Page, val release: () -> Unit)

    class ShmError(val rc: Int) : Exception(null, null, false, false)

    private class Slot(val page: Int, val shared: Shared)
    private class State(val attached: Attached) {
        val users = HashSet<Long>()
        val pairs = HashMap<Int, Slot>()
    }

    private val lock = ReentrantLock()
    private val states = HashMap<String, State>()
    /** 풀린 슬롯 (재사용). 슬롯은 malloc 으로 받은 뒤 런타임이 끝날 때까지 돌려주지 않는다. */
    private val free = ArrayDeque<Int>()
    private var allocated = 0

    /**
     * 포인터, 0 (없음), 또는 -rc. 예외를 던지지 않는다 (호스트 함수).
     * @param malloc 새 슬롯이 필요할 때만 — 호출한 인스턴스의 guest malloc (바이트 → 포인터, 실패 0). 2페이지를 받아 64KiB 정렬된 1페이지를 쓴다.
     */
    fun map(conn: Long, name: String, iRegion: Int, szRegion: Int, bExtend: Int, malloc: (Int) -> Int): Int = lock.withLock {
        try {
            if (szRegion != REGION) return@withLock -SQLITE_IOERR_SHMMAP
            val st = states[name] ?: State(source.attach(name)).also { states[name] = it }
            st.users += conn
            val pairNo = iRegion / 2
            val slot = st.pairs[pairNo] ?: run {
                val page = free.removeFirstOrNull() ?: run {
                    // 지연 할당: 커넥션별 모드에서 런타임마다 8MiB 를 미리 잡지 않게 (보통 한 쌍 = 프레임 ~8천 개면 충분)
                    if (allocated >= maxPages) return@withLock -SQLITE_IOERR_SHMMAP
                    val raw = malloc(2 * Page.SIZE)
                    if (raw == 0) return@withLock -SQLITE_IOERR_SHMMAP
                    allocated++
                    (raw + Page.SIZE - 1) / Page.SIZE
                }
                val shared = try {
                    st.attached.pair(pairNo, bExtend != 0) { mem.allocator().allocate() }
                } catch (t: Throwable) { free.addFirst(page); throw t }
                    ?: run { free.addFirst(page); return@withLock 0 }
                try {
                    mem.replacePage(page, shared.page)
                } catch (t: Throwable) { free.addFirst(page); runCatching { shared.release() }; throw t }
                Slot(page, shared).also { st.pairs[pairNo] = it }
            }
            slot.page * Page.SIZE + (iRegion % 2) * REGION
        } catch (e: ShmError) {
            -e.rc
        } catch (e: Exception) {
            -SQLITE_IOERR_SHMMAP
        }
    }

    /** 커넥션 하나가 shm 을 놓는다 (`xShmUnmap`). 이 런타임의 마지막 사용자면 슬롯을 거둔다. */
    fun unmap(conn: Long, name: String, deleteFlag: Boolean) = lock.withLock {
        val st = states[name] ?: return@withLock
        if (!st.users.remove(conn) || st.users.isNotEmpty()) return@withLock
        tearDown(name, st, deleteFlag)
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

    /** 테스트·진단 — 지금 슬롯에 꽂힌 공유 페이지들. */
    internal fun sharedPages(): List<Page> = lock.withLock { states.values.flatMap { st -> st.pairs.values.map { it.shared.page } } }

    /** 런타임을 닫을 때 — 남은 것 전부 (비정상 종료 경로: 지우지 않는다). */
    fun closeAll() = lock.withLock { states.entries.toList().forEach { (n, st) -> tearDown(n, st, false) } }

    private fun tearDown(name: String, st: State, deleteFlag: Boolean) {
        states.remove(name)
        for (s in st.pairs.values) {
            runCatching { mem.replacePage(s.page, mem.allocator().allocate()) }
            // 바로 푼다 (매핑이면: GC 를 기다리면 Windows 에서 다음 DMS 절단이 실패). guest 는 이미 이 쌍을 안 쓴다 (마지막 사용자가 unmap).
            runCatching { s.shared.release() }
            free.addLast(s.page)
        }
        st.pairs.clear()
        st.attached.detach(deleteFlag)
    }

    companion object {
        const val REGION = 32768
        internal const val SQLITE_IOERR_SHMOPEN = 4618
        internal const val SQLITE_IOERR_SHMMAP = 5386
    }
}

/**
 * JVM 락 모드의 wal-index 원본 — 파일·쌍마다 힙 [Page] 하나 (§41). DataSource 묶음이 하나를 나눠 쓴다 ([SharedVfs.shmPages];
 * 공유 메모리 모드면 런타임이 자기 것 하나). 런타임들은 같은 Page 객체를 자기 메모리에 꽂으므로 복사·동기화가 없다
 * (§27 ShmReplica/ShmHub 의 3-way merge 대체). 원자 연산은 페이지의 VarHandle — 메모리가 달라도 같은 배열이다.
 *
 * 수명: 런타임이 모두 놓아도 남는다 (WAL 이 남아 있으면 다음 연결이 복구 없이 이어 쓴다 — 이 JVM 만 쓰는 파일, §24 소유락).
 * wal.c 가 `deleteFlag` 를 줄 때 (전체 마지막 연결, WAL 정리) 잊는다 → 다음 세션은 0 에서 시작.
 */
internal class HeapShmPages : WalIndexShm.Source {
    private val files = HashMap<String, HashMap<Int, Page>>()

    override fun attach(name: String): WalIndexShm.Attached = object : WalIndexShm.Attached {
        override fun pair(pairNo: Int, bExtend: Boolean, allocate: () -> Page): WalIndexShm.Shared? = synchronized(files) {
            val m = files.getOrPut(name) { HashMap() }
            val p = m[pairNo] ?: run {
                if (!bExtend && m.isEmpty()) return@synchronized null
                allocate().also { m[pairNo] = it }
            }
            WalIndexShm.Shared(p) {}
        }

        override fun detach(deleteFlag: Boolean) {
            if (deleteFlag) synchronized(files) { files.remove(name) }
        }
    }

    /** 진단·테스트 — 원본을 둔 파일 수. */
    internal fun fileCount(): Int = synchronized(files) { files.size }
}

/**
 * 네이티브 락 모드의 wal-index = `<db>-shm` 파일 매핑 (§32, §34). 첫 사용자가 [HostFiles.dmsAttach] (첫 프로세스면 초기화),
 * 쌍마다 파일의 `[pair*64KiB, +64KiB)` 를 매핑한 [BufferPage] (메모리 백엔드와 무관 — HEAP 메모리에 매핑 세그먼트를 섞으면 C2 프로필이
 * 갈라져 grow 2.2배, §32). 마지막 사용자가 [HostFiles.dmsDetach] — `deleteFlag` 면 os_unix.c 처럼 파일을 지운다.
 * 연결이 없는데 매핑을 들고 있으면 네이티브가 지운 파일(옛 inode)을 계속 보게 되므로 반드시 거둔다.
 */
internal class FileShmSource(
    private val resolve: (String) -> Path?,
    /** 매핑을 돌릴 실행기 — 런타임의 [JvmVfsRuntime.executor] ([HostFiles.mapBuffer] 가 왜 호출 스레드에서 매핑하지 않는지). */
    private val executor: java.util.concurrent.ExecutorService,
) : WalIndexShm.Source {
    override fun attach(name: String): WalIndexShm.Attached {
        val db = resolve(name) ?: throw WalIndexShm.ShmError(WalIndexShm.SQLITE_IOERR_SHMOPEN)
        val path = Path.of("$db-shm")
        val h = HostFiles.open(path)
        val rc = HostFiles.dmsAttach(h)
        if (rc != 0) { HostFiles.close(h); throw WalIndexShm.ShmError(rc) }
        return object : WalIndexShm.Attached {
            override fun pair(pairNo: Int, bExtend: Boolean, allocate: () -> Page): WalIndexShm.Shared? {
                val need = (pairNo + 1).toLong() * Page.SIZE
                val size = HostFiles.size(h)
                if (size < need) {
                    if (size == 0L && !bExtend) return null
                    // 끝에 덧붙이기만 하므로 읽기 쪽도 늘린다 (네이티브의 32KiB region 하나만 있을 때) — HostFiles.extendShm
                    val erc = HostFiles.extendShm(h, need)
                    if (erc != 0) throw WalIndexShm.ShmError(erc)
                }
                val mapping = HostFiles.mapBuffer(h, pairNo.toLong() * Page.SIZE, Page.SIZE.toLong(), executor)
                return WalIndexShm.Shared(BufferPage(mapping.buffer())) { mapping.release() }
            }

            override fun detach(deleteFlag: Boolean) {
                HostFiles.dmsDetach(h)
                HostFiles.close(h)
                if (deleteFlag) runCatching { Files.deleteIfExists(path) }
            }
        }
    }
}

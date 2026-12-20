package org.example.sqlite.core

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import run.endive.runtime.Memory
import java.lang.ref.SoftReference
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * JVM 힙 페이지 캐시 (BUILD.md §16) — `os_jvm.c` 의 `vfs.pc_*` import 짝.
 *
 * 메인 DB / WAL 파일 읽기를 **런타임 전체가 공유하는** JVM 힙 캐시에 write-through 로 미러링한다.
 * SQLite 자체 페이지 캐시(pcache1, 공유 선형 메모리)를 `cache_size` 로 작게 잡아도, 미스가 파일 I/O 대신
 * 이 캐시의 memcpy 로 채워진다. 값은 [SoftReference] — 힙 압박 시 JVM GC 가 알아서 비운다 (선형 메모리는
 * 한 번 커지면 줄지 않지만, 이 캐시는 GC 와 함께 줄고 는다).
 *
 * 일관성: 같은 런타임의 모든 쓰기/절단/삭제가 이 VFS 를 거친다 (DbOwnerLock = 단독 소유 프로세스).
 *  - 쓰기: 실제 쓰기 **후** 겹치는 구간 제거 + 파일 세대 증가
 *  - 읽기 미스: 실제 읽기 **전** 세대를 토큰으로 받고, 채울 때 세대가 그대로일 때만 저장
 *    (읽는 사이 쓰기가 끼면 버림 → 낡은 바이트가 캐시에 남지 않음)
 * 키는 (오프셋, 길이) 정확 일치 — 메인 DB 는 페이지 정렬, WAL 은 프레임 오프셋+24 로 매번 같은 모양이다.
 */
class JvmPageCache(
    /** 엔트리 수 상한 (파일당 아님, 전체). SoftReference 와 별개로 맵 자체가 무한히 크지 않게. */
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    @Volatile var enabled: Boolean = true

    val hits = AtomicLong()
    val misses = AtomicLong()
    val fills = AtomicLong()
    val invalidations = AtomicLong()
    private val size = AtomicInteger()

    private class Entry(val len: Int, val data: SoftReference<ByteArray>)

    /**
     * 파일 하나의 캐시. 적중 읽기는 락을 잡지 않는다 (동시 맵 + 엔트리 배열은 만든 뒤 바뀌지 않음) — 읽기 커넥션 여럿이
     * 점 조회마다 파일 락을 돌던 것이 쓰기의 무효화를 밀어내던 곳 (§53). 일관성 규칙(세대 토큰)에 필요한 것만 [lock] 으로:
     * 채우기의 "토큰 확인 + 넣기" 와 쓰기의 "세대 증가 + 제거" 가 서로 끼어들지 않으면 된다.
     *  - 적중이 쓰기와 겹치면: 실제 쓰기 뒤 무효화 전이면 옛 바이트 — 락이 있던 때와 같은 창 (SQLite 가 그 페이지를
     *    그때 읽지 않음을 보장한다: WAL 체크포인트는 모든 독자가 WAL 에서 읽는 프레임까지만 DB 에 쓴다).
     *  - 미스 토큰은 맵을 본 **뒤** 읽는다 — 그 사이 쓰기가 끝났다면 토큰이 새 세대라 디스크 읽기도 새 바이트.
     */
    private inner class CachedFile(val name: String) {
        val lock = ReentrantLock()
        @Volatile var gen = 0L                                     // 쓰기는 lock 안에서만
        val map = ConcurrentSkipListMap<Long, Entry>()             // key = offset

        fun read(mem: Memory, buf: Int, n: Int, off: Long): Long {
            val e = map[off]
            if (e != null && e.len == n) {
                val d = e.data.get()
                if (d != null) {
                    mem.write(buf, d, 0, n)
                    hits.incrementAndGet()
                    return -1L
                }
                if (map.remove(off, e)) size.decrementAndGet()   // GC 가 비운 엔트리 정리
            }
            misses.incrementAndGet()
            return gen
        }

        fun fill(mem: Memory, buf: Int, n: Int, off: Long, token: Long) = fillOwned(mem.readBytes(buf, n), off, token)   // 락 밖에서 복사

        /** [bytes] 를 그대로 보관한다 (호출측이 더 쓰지 않는 새 배열). */
        fun fillOwned(bytes: ByteArray, off: Long, token: Long) {
            val n = bytes.size
            if (token != gen) return                         // 락 없이 먼저 걸러낸다 (흔한 경우)
            lock.withLock {
                if (token != gen) return                     // 읽는 사이 쓰기가 끼었다
                if (map.put(off, Entry(n, SoftReference(bytes))) == null) size.incrementAndGet()
                fills.incrementAndGet()
            }
            if (size.get() > maxEntries) trim()
        }

        private fun removeOverlapping(from: Long, end: Long) {
            for ((k, e) in map.subMap(from - MAX_LEN, true, end, false)) {
                if (k + e.len > from && map.remove(k, e)) { size.decrementAndGet(); invalidations.incrementAndGet() }
            }
        }

        /** [off, off+n) 와 겹치는 엔트리 제거. 엔트리는 최대 [MAX_LEN] 이라 off-MAX_LEN 부터 보면 된다. */
        fun write(off: Long, n: Int) = lock.withLock {
            gen++
            removeOverlapping(off, off + n)
        }

        fun truncate(sz: Long) = lock.withLock {
            gen++
            removeOverlapping(sz, Long.MAX_VALUE)
        }

        fun clear() = lock.withLock {
            gen++
            for ((k, e) in map) if (map.remove(k, e)) { size.decrementAndGet(); invalidations.incrementAndGet() }
        }

        /** 하나 건너 하나 제거 (근사 — 정확한 LRU 보다 락 경합/메모리 오버헤드가 작고, 앞쪽 핫 페이지를
         *  몰아서 버리지 않는다). 제거는 무효화가 아니라 세대는 그대로. */
        fun dropHalf() = lock.withLock {
            var odd = false
            for ((k, e) in map) { if (odd && map.remove(k, e)) size.decrementAndGet(); odd = !odd }
        }
    }

    private val byName = ConcurrentHashMap<String, Int>()
    private val files = ConcurrentHashMap<Int, CachedFile>()
    private val nextId = AtomicInteger(1)

    internal fun open(name: String): Int {
        if (!enabled) return 0
        return byName.computeIfAbsent(name) { n ->
            nextId.getAndIncrement().also { files[it] = CachedFile(n) }
        }
    }

    internal fun read(id: Int, mem: Memory, buf: Int, n: Int, off: Long): Long {
        if (n > MAX_LEN) return 0L.also { misses.incrementAndGet() }
        val f = files[id] ?: return 0L
        if (!enabled) return f.lockedGen()
        return f.read(mem, buf, n, off)
    }

    internal fun fill(id: Int, mem: Memory, buf: Int, n: Int, off: Long, token: Long) {
        if (!enabled || n > MAX_LEN) return
        files[id]?.fill(mem, buf, n, off, token)
    }

    /** 호스트 I/O 경로(§37): 방금 파일에서 읽은 새 배열을 복사 없이 넣는다. */
    internal fun fillOwned(id: Int, bytes: ByteArray, off: Long, token: Long) {
        if (!enabled || bytes.size > MAX_LEN) return
        files[id]?.fillOwned(bytes, off, token)
    }

    internal fun write(id: Int, off: Long, n: Int) { files[id]?.write(off, n) }

    /** DB 별 마지막으로 본 wal-index (salt, nBackfill, mxFrame) — [observeWalIndex]. 비교·무효화·갱신은 그 배열의 모니터 아래. */
    private val walSeen = ConcurrentHashMap<String, LongArray>()

    /**
     * §37 다른 프로세스와 같이 쓸 때(nativeLocking)의 일관성 — 이 JVM 밖의 쓰기는 [write] 로 오지 않으므로 wal-index 로 판정한다.
     * read 슬롯을 잡은 직후 매핑된 헤더로 부른다.
     * - 메인 DB 는 체크포인트(백필)로만 바뀐다. 백필은 모든 reader 의 read mark 이하 프레임만 쓰고, 그 reader 들은 그 페이지를 WAL 에서
     *   읽는다 → (salt, nBackfill) 이 그대로면 캐시한 DB 페이지가 유효. 바뀌면 DB 캐시 전부 무효화.
     * - WAL 은 salt 가 같은 동안 **커밋된**(≤ mxFrame) 프레임이 다시 쓰이지 않는다. 그 위(롤백된 꼬리, 우리 writer 가 다시 읽은 것)는
     *   나중에 다른 내용으로 덮일 수 있다 → mxFrame 이 늘면 마지막으로 본 mxFrame 뒤를 무효화. salt 가 바뀌면 WAL 캐시 전부.
     * 처음 보는 DB 는 둘 다 비운다 (그 전 내용을 모름). [observeUnknown] = 헤더를 못 읽었을 때 / 복구.
     */
    internal fun observeWalIndex(db: String, salt: Long, nBackfill: Int, mxFrame: Int, szPage: Int) {
        if (!enabled) return
        val seen = walSeen.computeIfAbsent(db) { longArrayOf(Long.MIN_VALUE, -1, -1) }
        synchronized(seen) {
            val first = seen[1] < 0
            if (first || seen[0] != salt) { drop(db); drop("$db-wal") }
            else {
                if (seen[1] != nBackfill.toLong()) drop(db)
                if (seen[2] != mxFrame.toLong()) {
                    val frame = (if (szPage == 1) 65536 else szPage).toLong() + WAL_FRAME_HDR
                    byName["$db-wal"]?.let { files[it]?.truncate(WAL_HDR + seen[2] * frame) }   // 그 뒤 = 커밋 안 됐던 구간
                }
            }
            seen[0] = salt; seen[1] = nBackfill.toLong(); seen[2] = mxFrame.toLong()
        }
    }

    /** 헤더를 믿을 수 없을 때 (복구 락, 헤더 읽기 실패) — DB·WAL 캐시를 비우고 다음 관찰을 "처음" 으로. */
    internal fun observeUnknown(db: String) {
        if (!enabled) return
        val seen = walSeen.computeIfAbsent(db) { longArrayOf(Long.MIN_VALUE, -1, -1) }
        synchronized(seen) { drop(db); drop("$db-wal"); seen[1] = -1 }
    }
    internal fun truncate(id: Int, size: Long) { files[id]?.truncate(size) }
    internal fun drop(name: String) { byName[name]?.let { files[it]?.clear() } }

    /** 전부 비운다 (진단/테스트). 파일 id 는 유지. */
    fun clear() = files.values.forEach { it.clear() }

    /** 현재 엔트리 수 (GC 가 비운 SoftReference 포함 — 다음 접근 때 정리됨). */
    fun entryCount(): Int = size.get()

    /** 실제로 살아 있는 캐시 바이트 (진단 — 전 엔트리를 훑는다). */
    fun liveBytes(): Long = files.values.sumOf { f ->
        f.lock.withLock { f.map.values.sumOf { (it.data.get()?.size ?: 0).toLong() } }
    }

    private fun trim() = files.values.forEach { if (size.get() > maxEntries) it.dropHalf() }

    private fun CachedFile.lockedGen(): Long = lock.withLock { gen }

    companion object {
        /** 캐시할 최대 읽기 길이 (SQLite 최대 페이지 64KiB + WAL 프레임). 더 큰 읽기는 통과. */
        const val MAX_LEN = 65536 + 24
        private const val WAL_HDR = 32L
        private const val WAL_FRAME_HDR = 24L
        /** 4KiB 페이지 기준 약 1GiB — 실제 상한은 SoftReference 가 정한다. */
        const val DEFAULT_MAX_ENTRIES = 262_144
    }
}

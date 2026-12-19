package org.example.sqlite.core

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import run.endive.runtime.Memory
import java.lang.ref.SoftReference
import java.util.TreeMap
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

    private inner class CachedFile(val name: String) {
        val lock = ReentrantLock()
        var gen = 0L                       // guarded by lock
        val map = TreeMap<Long, Entry>()   // guarded by lock; key = offset

        fun read(mem: Memory, buf: Int, n: Int, off: Long): Long = lock.withLock {
            val e = map[off]
            if (e != null && e.len == n) {
                val d = e.data.get()
                if (d != null) {
                    mem.write(buf, d, 0, n)
                    hits.incrementAndGet()
                    return -1L
                }
                map.remove(off); size.decrementAndGet()   // GC 가 비운 엔트리 정리
            }
            misses.incrementAndGet()
            gen
        }

        fun fill(mem: Memory, buf: Int, n: Int, off: Long, token: Long) {
            val bytes = mem.readBytes(buf, n)               // 락 밖에서 복사
            lock.withLock {
                if (token != gen) return                     // 읽는 사이 쓰기가 끼었다
                if (map.put(off, Entry(n, SoftReference(bytes))) == null) size.incrementAndGet()
                fills.incrementAndGet()
            }
            if (size.get() > maxEntries) trim()
        }

        /** [off, off+n) 와 겹치는 엔트리 제거. 엔트리는 최대 [MAX_LEN] 이라 off-MAX_LEN 부터 보면 된다. */
        fun write(off: Long, n: Int) = lock.withLock {
            gen++
            val it = map.subMap(off - MAX_LEN, true, off + n, false).entries.iterator()
            while (it.hasNext()) {
                val (k, e) = it.next()
                if (k + e.len > off) { it.remove(); size.decrementAndGet(); invalidations.incrementAndGet() }
            }
        }

        fun truncate(sz: Long) = lock.withLock {
            gen++
            val tail = map.tailMap(sz - MAX_LEN, true).entries.iterator()
            while (tail.hasNext()) {
                val (k, e) = tail.next()
                if (k + e.len > sz) { tail.remove(); size.decrementAndGet(); invalidations.incrementAndGet() }
            }
        }

        fun clear() = lock.withLock {
            gen++
            size.addAndGet(-map.size)
            invalidations.addAndGet(map.size.toLong())
            map.clear()
        }

        /** 하나 건너 하나 제거 (근사 — 정확한 LRU 보다 락 경합/메모리 오버헤드가 작고, 앞쪽 핫 페이지를
         *  몰아서 버리지 않는다). 제거는 무효화가 아니라 세대는 그대로. */
        fun dropHalf() = lock.withLock {
            var odd = false
            val it = map.entries.iterator()
            while (it.hasNext()) { it.next(); if (odd) { it.remove(); size.decrementAndGet() }; odd = !odd }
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

    internal fun write(id: Int, off: Long, n: Int) { files[id]?.write(off, n) }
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
        /** 4KiB 페이지 기준 약 1GiB — 실제 상한은 SoftReference 가 정한다. */
        const val DEFAULT_MAX_ENTRIES = 262_144
    }
}

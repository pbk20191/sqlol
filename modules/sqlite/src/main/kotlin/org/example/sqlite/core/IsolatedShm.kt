package org.example.sqlite.core

import run.endive.runtime.Memory
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 커넥션별 선형 메모리 모드(BUILD.md §21)에서 런타임들이 같이 쓰는 VFS 상태.
 *
 * 커넥션마다 자기 [JvmVfsRuntime](= 자기 memory 0)를 갖는 대신, 프로세스 사이 공유에 해당하는 것만 여기 둔다:
 * 파일·shm 락, wal-index 원본([ShmHub]), JVM 힙 페이지 캐시(쓰기 무효화가 모든 커넥션에 보여야 함).
 * 커넥션 = 프로세스 하나처럼 동작한다 (WASI fd 표·SQLite 전역 상태·C 힙이 모두 따로).
 */
internal class SharedVfs {
    val locks = JvmVfsLocks()
    val hub = ShmHub()
    val pageCache = JvmPageCache()
    private val ids = AtomicInteger(0)

    /** 런타임마다 고유 번호 — VFS conn 키(파일 핸들 포인터)의 상위 32비트로 붙여 메모리 사이 충돌을 막는다. */
    fun nextRuntimeId(): Int = ids.incrementAndGet()
}

/**
 * wal-index(shm)의 **원본** — JVM 힙의 region 배열. 런타임마다 자기 선형 메모리에 사본([ShmReplica])을 두고,
 * SQLite 가 shm 락을 잡거나 풀 때·barrier 때 사본과 원본을 맞춘다 (release consistency).
 *
 * 왜 이걸로 되나: wal.c 의 wal-index 쓰기는 전부 shm 락 아래에서 일어나고 (헤더·해시 = WRITE 락, read mark =
 * 해당 READ 슬롯 배타, nBackfill = CKPT 락), 락 없이 읽는 헤더는 두 벌을 비교하고 락을 잡은 뒤 다시 확인한다.
 * 그래서 "락을 잡은 직후 당겨 오고, 풀기 직전 밀어 넣는다" + barrier 때 양방향이면 실제 공유 메모리와 같은
 * 결과가 난다. 밀어 넣기는 **바뀐 바이트만** (사본 vs 마지막 동기화 시점 twin 비교) — 다른 커넥션이 그사이 쓴
 * 다른 바이트를 덮지 않는다.
 */
internal class ShmHub {
    class FileShm {
        val lock = ReentrantLock()
        val regions = ArrayList<ByteArray?>()   // guarded by lock
        /** 원본이 바뀔 때마다 +1 — 사본이 마지막으로 본 값과 같으면 당겨 올 것이 없다 (락 없이 읽는 빠른 길). */
        @Volatile var version = 0L
    }

    private val files = ConcurrentHashMap<String, FileShm>()

    /** 동기화 통계 (시제품 측정용). */
    val syncs = AtomicLong()           // 실제로 비교·복사를 한 횟수
    val skipped = AtomicLong()         // 버전이 같고 쓴 것도 없어 바로 돌아간 횟수
    val syncNanos = AtomicLong()       // 락 대기 포함
    val holdNanos = AtomicLong()       // 락 안에서 쓴 시간 (실제 복사·비교)
    val bytesPushed = AtomicLong()
    val bytesPulled = AtomicLong()

    fun file(name: String): FileShm = files.computeIfAbsent(name) { FileShm() }

    fun dropFile(name: String) {
        files.remove(name)
    }
}

/**
 * 런타임 하나(= 커넥션 하나)의 wal-index 사본. region 은 자기 선형 메모리의 작은 arena 에 둔다.
 * 모든 동작은 해당 파일의 [ShmHub.FileShm.lock] 아래 — 그 파일의 사본 상태(twin)도 그 락이 지킨다.
 *
 * 3-way 병합: twin = 마지막 동기화 때의 내용. 사본 != twin = 내가 쓴 것 → 원본에, 원본 != twin = 남이 쓴 것 →
 * 사본에. 둘은 shm 락 규율상 겹치지 않는다. 내가 쓸 수 있는 건 배타 슬롯을 쥔 동안뿐이라([excl]) 그때만 사본을 훑는다.
 */
private val CHECK_UNTRACKED = java.lang.Boolean.getBoolean("sqlol.shmcheck")

internal class ShmReplica(private val mem: Memory, private val hub: ShmHub, private val arena: ShmArena) {
    private class Region(val ptr: Int, val twin: ByteArray)
    private class FileReplica {
        val regions = ArrayList<Region?>()
        var excl = 0            // 이 커넥션이 배타로 쥔 shm 슬롯 비트 (호스트 shm_lock 이 갱신)
        var dirty = false       // 배타 슬롯을 쥔 적이 있고 아직 밀어 넣지 않음
        var version = -1L       // 마지막으로 맞춘 원본 버전
    }

    private val files = ConcurrentHashMap<String, FileReplica>()

    /** 디버그: 배타 슬롯 없이 사본이 바뀐 흔적 (있으면 "배타 락 아래에서만 쓴다" 가정이 틀린 것). */
    val untracked = java.util.concurrent.ConcurrentLinkedQueue<String>()

    fun map(name: String, iRegion: Int, szRegion: Int, bExtend: Int, grow: ((Int) -> Int)? = null): Int {
        val f = hub.file(name)
        f.lock.withLock {
            val rep = files.computeIfAbsent(name) { FileReplica() }
            rep.regions.getOrNull(iRegion)?.let { return it.ptr }
            var master = f.regions.getOrNull(iRegion)
            if (master == null) {
                if (bExtend == 0) return 0
                while (f.regions.size <= iRegion) f.regions.add(null)
                master = ByteArray(szRegion)
                f.regions[iRegion] = master
                f.version++
            }
            val ptr = arena.map(name, iRegion, szRegion, 1, grow)
            if (ptr == 0) return 0
            mem.write(ptr, master)
            while (rep.regions.size <= iRegion) rep.regions.add(null)
            rep.regions[iRegion] = Region(ptr, master.copyOf())
            return ptr
        }
    }

    /** shm_lock 결과를 반영 — 배타로 잡으면 그 슬롯 비트를 켠다, 풀면 끈다. */
    fun noteLock(name: String, offset: Int, n: Int, exclusive: Boolean, unlock: Boolean) {
        val rep = files[name] ?: return
        val bits = ((1 shl n) - 1) shl offset
        if (unlock) {
            rep.excl = rep.excl and bits.inv()
            if (rep.excl == 0) rep.dirty = false   // 바로 앞 sync 가 밀었다 (풀기 직전에만 불린다)
        }
        else if (exclusive) { rep.excl = rep.excl or bits; rep.dirty = true }
    }

    /** 내 쓰기(배타 슬롯을 쥔 동안)를 원본에 밀고, 남의 쓰기를 당겨 온다. */
    fun sync(name: String) {
        val rep = files[name] ?: return
        val f = hub.file(name)
        if (!CHECK_UNTRACKED && !rep.dirty && rep.version == f.version) { hub.skipped.incrementAndGet(); return }
        val t0 = System.nanoTime()
        f.lock.withLock {
            val h0 = System.nanoTime()
            var changed = false
            for ((i, r) in rep.regions.withIndex()) {
                if (r == null) continue
                val master = f.regions.getOrNull(i) ?: continue
                val n = master.size
                if (!rep.dirty && CHECK_UNTRACKED) {
                    val cur = mem.readBytes(r.ptr, n)
                    val m = Arrays.mismatch(cur, r.twin)
                    if (m >= 0 && untracked.size < 20) { untracked.add("x"); System.err.println("[shmcheck] untracked write region $i off $m excl=${rep.excl}") }
                }
                if (rep.dirty) {
                    val cur = mem.readBytes(r.ptr, n)
                    forEachRun(cur, r.twin, n) { s, e ->
                        System.arraycopy(cur, s, master, s, e - s)
                        System.arraycopy(cur, s, r.twin, s, e - s)
                        hub.bytesPushed.addAndGet((e - s).toLong()); changed = true
                    }
                }
                if (rep.version != f.version) {
                    forEachRun(master, r.twin, n) { s, e ->
                        mem.write(r.ptr + s, master, s, e - s)
                        System.arraycopy(master, s, r.twin, s, e - s)
                        hub.bytesPulled.addAndGet((e - s).toLong())
                    }
                }
            }
            if (changed) f.version++
            rep.version = f.version
            rep.dirty = rep.excl != 0   // 아직 배타 슬롯을 쥐고 있으면 다음에도 훑는다
            hub.holdNanos.addAndGet(System.nanoTime() - h0)
        }
        hub.syncs.incrementAndGet()
        hub.syncNanos.addAndGet(System.nanoTime() - t0)
    }

    /** a 와 b 가 다른 구간 [s, e) 마다 [f]. */
    private inline fun forEachRun(a: ByteArray, b: ByteArray, n: Int, f: (Int, Int) -> Unit) {
        var off = 0
        while (off < n) {
            val m = Arrays.mismatch(a, off, n, b, off, n)
            if (m < 0) break
            val s = off + m
            var e = s + 1
            while (e < n && a[e] != b[e]) e++
            f(s, e)
            off = e
        }
    }

    /** 진단: 사본·twin·원본 비교. */
    fun diag(): String = buildString {
        for ((name, rep) in files) {
            val f = hub.file(name)
            f.lock.withLock {
                append("$name excl=${rep.excl} dirty=${rep.dirty} ver=${rep.version}/${f.version}")
                for ((i, r) in rep.regions.withIndex()) {
                    if (r == null) continue
                    val master = f.regions.getOrNull(i) ?: continue
                    val cur = mem.readBytes(r.ptr, master.size)
                    append(" r$i cur~twin=${Arrays.mismatch(cur, r.twin)} cur~master=${Arrays.mismatch(cur, master)} twin~master=${Arrays.mismatch(r.twin, master)}")
                }
            }
        }
    }

    /** 이 커넥션이 shm 을 놓을 때. [delete] = 마지막 커넥션(SQLite 가 deleteFlag 로 알려 줌) → 원본도 버린다. */
    fun unmap(name: String, delete: Boolean) {
        val f = hub.file(name)
        f.lock.withLock {
            files.remove(name)
            arena.dropFile(name)
            if (delete) hub.dropFile(name)
        }
    }
}

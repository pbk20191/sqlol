package org.example.sqlite.core

import run.endive.runtime.Memory
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 커스텀 VFS 의 wal-index(shm) 바이트를 linear memory 의 arena 에서 분배.
 * 같은 (파일명, region) 은 같은 포인터를 돌려줘 모든 커넥션이 진짜로 공유한다.
 * thread-safe (다중 워커가 동시에 shm_map 호출).
 *
 * 공간 회수: 파일을 놓으면([dropFile]) 그 region 들을 크기별 빈칸 목록에 돌려주고 다음 [map] 이 먼저 쓴다.
 * (전엔 cursor 만 앞으로 가서, 커넥션을 열고 닫기만 해도 공유 모드 256번·커넥션별 모드 16번째에 SQLITE_IOERR 였다.)
 * 첫 덩어리가 차면 [map] 의 `grow`(부른 인스턴스의 malloc)로 덩어리를 더 받는다 — 커넥션별 모드의 큰 WAL(region 16개 초과)도 이걸로 받는다.
 */
internal class ShmArena(private val mem: Memory) {
    var base = 0                    // 첫 덩어리 시작 주소. 사용 전 설정
    var capacity = Int.MAX_VALUE    // 첫 덩어리 크기 (바이트)

    private val lock = ReentrantLock()
    private val regions = HashMap<String, Int>()             // "name#region" -> ptr
    private val sizes = HashMap<Int, Int>()                  // ptr -> 반올림한 크기 (회수용)
    private val free = HashMap<Int, ArrayDeque<Int>>()       // 반올림한 크기 -> 빈 region 포인터
    private var chunkBase = -1
    private var chunkCap = 0
    private var cursor = 0

    /** 지금 쓰고 있는 region 수 (테스트·진단). */
    val liveRegions: Int get() = lock.withLock { regions.size }

    fun map(name: String, iRegion: Int, szRegion: Int, bExtend: Int, grow: ((Int) -> Int)? = null): Int {
        lock.withLock {
            val key = "$name#$iRegion"
            regions[key]?.let { return it }
            if (bExtend == 0) return 0
            val sz = (szRegion + 15) and 0xF.inv()
            val ptr = free[sz]?.removeLastOrNull() ?: bump(sz, grow)
            if (ptr == 0) return 0
            mem.fill(0, ptr, ptr + szRegion)   // stateless 벌크 Memory 전제 — fill 도 position 무접촉
            regions[key] = ptr
            sizes[ptr] = sz
            return ptr
        }
    }

    private fun bump(sz: Int, grow: ((Int) -> Int)?): Int {
        if (chunkBase < 0) { chunkBase = base; chunkCap = capacity; cursor = 0 }
        if (cursor.toLong() + sz > chunkCap) {
            val g = grow ?: return 0   // 덩어리를 더 받을 수단이 없다
            val cap = maxOf(sz, minOf(capacity, MAX_GROW_CHUNK))
            val p = g(cap)
            if (p == 0) return 0
            chunkBase = p; chunkCap = cap; cursor = 0
        }
        return (chunkBase + cursor).also { cursor += sz }
    }

    /** 파일을 놓을 때 (공유 모드: 마지막 커넥션의 deleteFlag, 커넥션별: 매 unmap) — region 을 빈칸 목록으로 돌려준다. */
    fun dropFile(name: String) {
        lock.withLock {
            val it = regions.entries.iterator()
            val prefix = "$name#"
            while (it.hasNext()) {
                val e = it.next()
                if (!e.key.startsWith(prefix)) continue
                val sz = sizes.remove(e.value) ?: continue
                free.getOrPut(sz) { ArrayDeque() }.addLast(e.value)
                it.remove()
            }
        }
    }

    private companion object {
        const val MAX_GROW_CHUNK = 1024 * 1024
    }
}

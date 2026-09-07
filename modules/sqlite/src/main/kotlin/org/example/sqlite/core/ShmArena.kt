package org.example.sqlite.core

import run.endive.runtime.Memory
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 커스텀 VFS 의 wal-index(shm) 바이트를 공유 linear memory 의 arena 에서 분배.
 * 같은 (파일, region) 은 같은 포인터를 돌려줘 모든 커넥션이 진짜로 공유한다.
 * thread-safe (다중 워커가 동시에 shm_map 호출).
 *
 * 식별은 파일명이 아니라 **fileId**([JvmVfsLocks.idFor] 가 `xOpen` 에서 1회 부여) —
 * 종전에는 호출마다 `"$name#$iRegion"` 문자열을 만들어 해시했다. 지금은 2단 배열 인덱싱이라
 * 할당이 없다.
 */
internal class ShmArena(private val mem: Memory) {
    var base = 0                    // arena 시작 주소(공유 메모리). 사용 전 설정
    private var cursor = 0

    private val lock = ReentrantLock()

    /** fileId → (iRegion → ptr). 0 = 아직 매핑 안 됨. 둘 다 필요할 때 grow-copy. */
    private var perFile: Array<IntArray?> = arrayOfNulls(0)

    fun map(fid: Int, iRegion: Int, szRegion: Int, bExtend: Int): Int {
        if (fid < 0 || iRegion < 0) return 0        // 호스트 함수 — 예외 금지, 0 = 매핑 실패
        lock.withLock {
            if (fid >= perFile.size) perFile = perFile.copyOf(fid + 1)
            var regs = perFile[fid]
            if (regs == null) {
                regs = IntArray(iRegion + 1)
                perFile[fid] = regs
            } else if (iRegion >= regs.size) {
                regs = regs.copyOf(iRegion + 1)
                perFile[fid] = regs
            }
            val existing = regs[iRegion]
            if (existing != 0) return existing
            if (bExtend == 0) return 0
            val ptr = base + cursor
            cursor += (szRegion + 15) and 0xF.inv()
            mem.fill(0, ptr, ptr + szRegion)   // stateless 벌크 Memory 전제 — fill 도 position 무접촉
            regs[iRegion] = ptr
            return ptr
        }
    }

    /** 마지막 커넥션 close(deleteFlag) 시: 해당 파일의 region 을 잊어 다음 세션이 0 으로 재초기화되게 */
    fun dropFile(fid: Int) {
        lock.withLock {
            if (fid in perFile.indices) perFile[fid] = null
        }
    }
}

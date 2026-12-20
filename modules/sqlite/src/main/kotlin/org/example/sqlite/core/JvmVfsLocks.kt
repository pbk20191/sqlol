package org.example.sqlite.core

import com.example.wasm.JvmVfsModule_Vfs
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 커스텀 VFS(os_jvm) 의 락/shm-락을 JVM 인메모리로 구현.
 * 파일명(name)으로 같은 파일을 묶고, conn(파일 핸들 식별자)으로 커넥션을 구분한다.
 * 모든 메서드는 SQLite 결과코드(0=OK, 5=BUSY)를 반환.
 */
internal class JvmVfsLocks  {
    companion object {
        const val OK = 0
        const val BUSY = 5
        const val MISUSE = 21   // SQLITE_MISUSE — 규약 밖 인자 (예외 대신 rc — 호스트 함수에서 던지기 금지)

        // 파일 락 레벨
        const val NONE = 0
        const val SHARED = 1
        const val RESERVED = 2
        const val PENDING = 3
        const val EXCLUSIVE = 4

        // xShmLock flags (sqlite3.h)
        const val SHM_UNLOCK = 1
        const val SHM_LOCK = 2
        const val SHM_SHARED = 4
        const val SHM_EXCLUSIVE = 8
        const val SHM_NLOCK = 8
    }

    private class FileState {
        val lock = ReentrantLock()
        val levels = HashMap<Long, Int>()                 // conn -> 현재 락 레벨
    }

    private class ShmState {
        val lock = ReentrantLock()
        val shared = Array(SHM_NLOCK) { HashSet<Long>() } // 슬롯별 공유 보유 conn 집합
        val excl = LongArray(SHM_NLOCK) { -1L }            // 슬롯별 배타 보유 conn (-1=없음)
    }

    /** §32 nativeLocking 의 바깥 단 (프로세스 수준 fcntl 락). null = JVM 안에서만. 커넥션이 생기기 전에 한 번 설정. */
    @Volatile var outer: ProcessLocks? = null

    private val files = ConcurrentHashMap<String, FileState>()
    private val shms = ConcurrentHashMap<String, ShmState>()

    private fun fileState(name: String) = files.getOrPut(name) { FileState() }
    private fun shmState(name: String) = shms.getOrPut(name) { ShmState() }

    // ---- 파일 락 ----
    fun lock(conn: Long, name: String, target: Int): Int {
        val st = fileState(name)
        st.lock.withLock {
            val cur = st.levels[conn] ?: NONE
            if (cur >= target) return OK
            fun othersAtLeast(level: Int) = st.levels.any { (c, l) -> c != conn && l >= level }
            val blocked = when (target) {
                SHARED -> othersAtLeast(PENDING)        // PENDING/EXCLUSIVE 가 있으면 새 SHARED 불가
                RESERVED -> othersAtLeast(RESERVED)     // RESERVED 는 한 커넥션만
                PENDING -> othersAtLeast(PENDING)
                EXCLUSIVE -> othersAtLeast(SHARED)      // 다른 어떤 락도 없어야 함
                else -> false
            }
            if (blocked) return BUSY
            val o = outer
            if (o != null) {
                val newMax = maxOf(target, st.levels.values.maxOrNull() ?: NONE)
                if (newMax > o.level(name)) {
                    val rc = o.lockTo(name, newMax)
                    if (rc != OK) {
                        // os_unix: EXCLUSIVE 실패는 PENDING 을 쥔 채 BUSY — 그 PENDING 이 안쪽의 새 SHARED 도 막게 기록 (풀기는 unlock 이)
                        if (target == EXCLUSIVE && o.level(name) >= PENDING) st.levels[conn] = PENDING
                        return rc
                    }
                }
            }
            st.levels[conn] = target
            return OK
        }

    }

    fun unlock(conn: Long, name: String, target: Int): Int {
        val st = fileState(name)
        st.lock.withLock {
            if (target <= NONE) st.levels.remove(conn) else st.levels[conn] = target
            val o = outer ?: return OK
            val newMax = st.levels.values.maxOrNull() ?: NONE
            return if (newMax <= SHARED && o.level(name) > newMax) o.unlockTo(name, newMax) else OK
        }
    }

    /** 다른 커넥션이 RESERVED 이상을 쥐고 있으면 1 */
    fun checkReserved(conn: Long, name: String): Int {
        val st = fileState(name)
        st.lock.withLock {
            if (st.levels.any { (c, l) -> c != conn && l >= RESERVED }) return 1
            return if (outer?.otherReserved(name) == true) 1 else 0

        }

    }

    // ---- shm 락 (offset..offset+n-1 슬롯) ----
    fun shmLock(conn: Long, name: String, offset: Int, n: Int, flags: Int): Int {
        // wasm 호스트 함수 경로 — Java 예외가 wasm 을 관통하면 안 되므로 (BUILD.md 불변식 3)
        // 범위 밖 요청은 AIOOBE 가 아니라 SQLITE_MISUSE 로 반환한다 (ABI 회귀 감시 겸용).
        if (offset < 0 || n < 1 || offset + n > SHM_NLOCK) return MISUSE
        val st = shmState(name)
        val slots = offset until (offset + n)
        st.lock.withLock {
            when {
                flags and SHM_UNLOCK != 0 -> {
                    for (s in slots) release(st, name, s, conn)
                    return OK
                }
                flags and SHM_EXCLUSIVE != 0 -> {
                    for (s in slots) {
                        if (st.excl[s] != -1L && st.excl[s] != conn) return BUSY
                        if (st.shared[s].any { it != conn }) return BUSY
                    }
                    val o = outer
                    if (o != null) {
                        val got = ArrayList<Int>()
                        for (s in slots) {
                            if (st.excl[s] == conn) continue
                            if (conn in st.shared[s]) { o.shmUnlock(name, s); st.shared[s].remove(conn) }   // wal.c 는 안 하지만 안전하게
                            val rc = o.shmLock(name, s, true)
                            if (rc != OK) { got.forEach { o.shmUnlock(name, it) }; return rc }
                            got += s
                        }
                    }
                    for (s in slots) { st.excl[s] = conn; st.shared[s].remove(conn) }
                    return OK
                }
                else -> { // SHARED
                    for (s in slots) if (st.excl[s] != -1L && st.excl[s] != conn) return BUSY
                    val o = outer
                    if (o != null) {
                        val got = ArrayList<Int>()
                        for (s in slots) {
                            if (conn in st.shared[s] || st.excl[s] == conn) continue
                            val rc = o.shmLock(name, s, false)
                            if (rc != OK) { got.forEach { o.shmUnlock(name, it) }; return rc }
                            got += s
                        }
                    }
                    for (s in slots) st.shared[s].add(conn)
                    return OK
                }
            }
        }
    }

    /** conn 이 슬롯 s 에 쥔 것(shared/exclusive)을 푼다 — 프로세스 수준에서도 (바깥 단). */
    private fun release(st: ShmState, name: String, s: Int, conn: Long) {
        val had = st.shared[s].remove(conn) or (st.excl[s] == conn)
        if (st.excl[s] == conn) st.excl[s] = -1L
        if (had) outer?.shmUnlock(name, s)
    }

    /**
     * 런타임 하나가 닫힐 때 (커넥션을 닫지 않은 비정상 경로 포함) — conn 상위 32비트가 [tag] 인 커넥션의 파일·shm 락을 전부,
     * 프로세스 수준(바깥 단)까지 푼다. 안 풀면 이 JVM 이 살아 있는 동안 다른 프로세스가 영영 BUSY.
     */
    fun releaseOwner(tag: Long) {
        fun mine(c: Long) = (c ushr 32) == (tag ushr 32)
        for ((name, st) in files) st.lock.withLock {
            val gone = st.levels.keys.filter(::mine)
            if (gone.isEmpty()) return@withLock
            gone.forEach { st.levels.remove(it) }
            val o = outer ?: return@withLock
            val newMax = st.levels.values.maxOrNull() ?: NONE
            if (newMax <= SHARED && o.level(name) > newMax) o.unlockTo(name, newMax)
        }
        for ((name, st) in shms) st.lock.withLock {
            for (s in 0 until SHM_NLOCK) {
                val owners = st.shared[s].filter(::mine) + listOf(st.excl[s]).filter { it != -1L && mine(it) }
                owners.forEach { release(st, name, s, it) }
            }
        }
    }

    fun dumpShm(name: String): String {
        val st = shmState(name)
        st.lock.withLock { return (0 until SHM_NLOCK).joinToString(" ") { s -> "$s:x=${st.excl[s].toString(16)},s=${st.shared[s].map { it.toString(16) }}" } }
    }

    /** 커넥션 종료 시 해당 conn 의 shm 락 전부 해제 */
    fun shmUnmap(conn: Long, name: String): Int {
        val st = shmState(name)
        st.lock.withLock {
            for (s in 0 until SHM_NLOCK) release(st, name, s, conn)

        }

        return OK
    }


}

package org.example.sqlite.core

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 커스텀 VFS(os_jvm) 의 락/shm-락을 JVM 인메모리로 구현.
 *
 * ### 식별 방식 — 파일명 대신 **fileId**
 * 같은 파일을 묶는 키는 파일명이지만, **문자열은 `xOpen` 에서 한 번만** 다룬다([idFor]).
 * 이후 모든 호출(`lock`/`unlock`/`check_reserved`/`shm_*`)은 `os_jvm` 이 `JvmFile` 에 보관한
 * **i32 fileId** 로 들어오고, 여기서는 그 id 로 **배열을 인덱싱**한다.
 *
 * 종전에는 호출마다 `readCString`(UTF-8 디코드 + String 할당) + `ConcurrentHashMap` 조회를 했다.
 * 경로는 변하지 않는데도 매번이었고, `xShmLock` 은 WAL 트랜잭션마다 도는 경로다.
 * (원안은 `externref` 핸들이었으나 참조 타입은 linear memory 에 저장할 수 없고 테이블이
 *  인스턴스별 사본이라 우리 모델과 모순 — BUILD.md §14. i32 핸들이 같은 이득을 새 기능 표면 0 으로 준다.)
 *
 * conn(파일 핸들 포인터)으로 커넥션을 구분하는 것은 종전과 같다.
 * 모든 메서드는 SQLite 결과코드(0=OK, 5=BUSY, 21=MISUSE)를 반환한다 —
 * 호스트 함수 경로이므로 **예외를 던지지 않는다**(BUILD.md 불변식 3).
 */
internal class JvmVfsLocks {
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

    /** 파일 하나(= 파일명 하나)의 락 상태. 파일 락과 shm 락은 종전처럼 별도 모니터. */
    private class FileEntry {
        val lock = ReentrantLock()
        val levels = HashMap<Int, Int>()                 // conn -> 현재 락 레벨

        val shmLock = ReentrantLock()
        val shared = Array(SHM_NLOCK) { HashSet<Int>() } // 슬롯별 공유 보유 conn 집합
        val excl = IntArray(SHM_NLOCK) { -1 }            // 슬롯별 배타 보유 conn (-1=없음)
    }

    private val registryLock = Any()
    private val ids = HashMap<String, Int>()             // registryLock 하에서만 접근

    /**
     * fileId → 상태. **append-only** 이고 grow 는 복사로 한다 —
     * 읽기는 volatile 스냅샷 + 배열 인덱스라 락이 없다.
     * 가시성: [idFor] 가 이 volatile 에 쓰고 나서 id 를 돌려주므로, 그 id 로 들어오는 호출은
     * 반드시 그 쓰기를 본다.
     */
    @Volatile
    private var entries: Array<FileEntry> = emptyArray()

    /**
     * 파일명 → fileId. `xOpen` 에서만 호출된다(파일 핸들 하나당 1회).
     * 문자열을 다루는 곳은 여기가 유일하다.
     *
     * id 는 회수하지 않는다 — 종전 `files`/`shms` 맵도 항목을 지우지 않았고(락 상태는 파일 수명과
     * 함께 간다), 구별되는 파일명 수만큼만 자란다.
     */
    fun idFor(name: String): Int = synchronized(registryLock) {
        ids[name]?.let { return it }
        val id = entries.size
        entries = entries + FileEntry()      // grow-copy 후 volatile 쓰기 → 이후 읽기에 가시적
        ids[name] = id
        id
    }

    /** 규약 밖 fileId 는 예외가 아니라 null — 호출부가 MISUSE 로 바꾼다 (ABI 회귀 감시 겸용). */
    private fun entryOf(fid: Int): FileEntry? = entries.let { if (fid in it.indices) it[fid] else null }

    /** 진단용 — 등록된 파일 수. */
    val fileCount: Int get() = entries.size

    // ---- 파일 락 ----
    fun lock(conn: Int, fid: Int, target: Int): Int {
        val st = entryOf(fid) ?: return MISUSE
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
            st.levels[conn] = target
            return OK
        }
    }

    fun unlock(conn: Int, fid: Int, target: Int): Int {
        val st = entryOf(fid) ?: return MISUSE
        st.lock.withLock {
            if (target <= NONE) st.levels.remove(conn) else st.levels[conn] = target
            return OK
        }
    }

    /** 다른 커넥션이 RESERVED 이상을 쥐고 있으면 1 */
    fun checkReserved(conn: Int, fid: Int): Int {
        val st = entryOf(fid) ?: return 0
        st.lock.withLock {
            return if (st.levels.any { (c, l) -> c != conn && l >= RESERVED }) 1 else 0
        }
    }

    // ---- shm 락 (offset..offset+n-1 슬롯) ----
    fun shmLock(conn: Int, fid: Int, offset: Int, n: Int, flags: Int): Int {
        // wasm 호스트 함수 경로 — Java 예외가 wasm 을 관통하면 안 되므로 (BUILD.md 불변식 3)
        // 범위 밖 요청은 AIOOBE 가 아니라 SQLITE_MISUSE 로 반환한다 (ABI 회귀 감시 겸용).
        if (offset < 0 || n < 1 || offset + n > SHM_NLOCK) return MISUSE
        val st = entryOf(fid) ?: return MISUSE
        val slots = offset until (offset + n)
        st.shmLock.withLock {
            when {
                flags and SHM_UNLOCK != 0 -> {
                    for (s in slots) { st.shared[s].remove(conn); if (st.excl[s] == conn) st.excl[s] = -1 }
                    return OK
                }
                flags and SHM_EXCLUSIVE != 0 -> {
                    for (s in slots) {
                        if (st.excl[s] != -1 && st.excl[s] != conn) return BUSY
                        if (st.shared[s].any { it != conn }) return BUSY
                    }
                    for (s in slots) { st.excl[s] = conn; st.shared[s].remove(conn) }
                    return OK
                }
                else -> { // SHARED
                    for (s in slots) if (st.excl[s] != -1 && st.excl[s] != conn) return BUSY
                    for (s in slots) st.shared[s].add(conn)
                    return OK
                }
            }
        }
    }

    /** 커넥션 종료 시 해당 conn 의 shm 락 전부 해제 */
    fun shmUnmap(conn: Int, fid: Int): Int {
        val st = entryOf(fid) ?: return OK
        st.shmLock.withLock {
            for (s in 0 until SHM_NLOCK) { st.shared[s].remove(conn); if (st.excl[s] == conn) st.excl[s] = -1 }
        }
        return OK
    }
}

package org.example.sqlite.jdbc.core

import org.example.sqlite.core.InternalRuntimeApi
import org.example.sqlite.core.SqliteDataSource
import org.example.sqlite.core.SqliteDataSource.IRuntimeHandle
import org.example.sqlite.core.WorkerDbPort
import java.nio.file.Path
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 런타임 공유 캐시 (JDBC 전용 정책 레이어).
 *  - 파일: canonical 경로별 런타임 1개를 refcount 로 공유 → 같은 파일의 JDBC 커넥션들이 같은 워커
 *    런타임에 합류 (다중 커넥션 WAL). core [DbOwnerLock] 의 "파일당 런타임 1개" 강제와 양립.
 *  - `:memory:`: 글로벌 런타임 1개 (lazy, refcount) — 워커마다 사유 인메모리 DB 라 공유 없음.
 *
 * 런타임 생성/종료(단독 소유 락 등 안전 불변식)는 core 의 opt-in SPI
 * ([SqliteDataSource.openRuntime]/[SqliteDataSource.openMemoryRuntime])가 담당하고,
 * 여기는 공유/refcount **정책**만 가진다.
 *
 * [lock] 은 표(맵·refcount)만 지킨다 — 워커 spawn 은 락 밖에서 한다. refcount 를 먼저 올려 두므로
 * spawn 도중 다른 커넥션이 닫혀도 런타임이 내려가지 않고, spawn 자체의 직렬화는 런타임마다의
 * spawn 락(core `JvmVfsRuntime.newWorker`)이 맡는다. 그래서 서로 다른 파일의 커넥션은 동시에 열린다.
 */
@OptIn(InternalRuntimeApi::class)
internal object WorkerDbRuntimes {
    private class Entry(val handle: IRuntimeHandle) {
        var refs = 0
    }

    private val lock = ReentrantLock()
    private val files = HashMap<Path, Entry>()
    private var memory: Entry? = null

    fun openFile(path: Path, readOnly: Boolean): WorkerDbPort {
        // 심볼릭 링크·대소문자가 다른 같은 파일이 다른 키가 되면 두 번째 런타임이 소유 락에서 실패한다 → 실제 경로
        val abs = runCatching { path.toRealPath() }.getOrElse { path.toAbsolutePath().normalize() }
        val entry = lock.withLock {
            files.getOrPut(abs) {
                val dir = abs.parent ?: error("절대 경로 필요: $abs")
                Entry(SqliteDataSource.openRuntime(dir, abs.fileName.toString()))
            }.also { it.refs++ }
        }
        return spawn(entry, readOnly) { release(entry) { files.remove(abs, entry) } }
    }

    fun openMemory(readOnly: Boolean): WorkerDbPort {
        val entry = lock.withLock {
            (memory ?: Entry(SqliteDataSource.openMemoryRuntime()).also { memory = it }).also { it.refs++ }
        }
        return spawn(entry, readOnly) { release(entry) { if (memory === entry) memory = null } }
    }

    private fun spawn(entry: Entry, readOnly: Boolean, release: Runnable): WorkerDbPort =
        try {
            entry.handle.spawnPort(readOnly, release)
        } catch (t: Throwable) {
            release.run()
            throw t
        }

    /**
     * refcount 를 내리고 0 이면 표에서 빼고([unlink]) 런타임을 닫는다. 닫기도 락 안에서 한다 — 같은 파일을
     * 곧바로 다시 여는 쪽이 아직 반납 안 된 단독 소유 락([DbOwnerLock])과 부딪히지 않게.
     */
    private inline fun release(entry: Entry, unlink: () -> Unit) = lock.withLock {
        if (--entry.refs <= 0) {
            unlink()
            entry.handle.close()
        }
    }
}

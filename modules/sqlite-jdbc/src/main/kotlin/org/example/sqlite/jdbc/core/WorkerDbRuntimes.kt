package org.example.sqlite.jdbc.core

import org.example.sqlite.core.SqliteDataSource
import org.example.sqlite.lowlevel.WorkerDbPort
import java.nio.file.Path
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 런타임 공유 캐시 (JDBC 전용 정책 레이어).
 *  - 파일: canonical 경로별 [SqliteDataSource] 1개를 refcount 로 공유 → 같은 파일의 JDBC 커넥션들이 같은 런타임에 합류
 *    (다중 커넥션 WAL). core 의 "파일당 DataSource 1개"(단독 소유 락) 불변식과 양립.
 *  - `:memory:`: 글로벌 [SqliteDataSource.inMemory] 1개 (lazy, refcount) — 포트마다 사유 인메모리 DB 라 공유 없음.
 *
 * core 의 **공개 API 만** 쓴다 (§42: 예전 opt-in SPI `IRuntimeHandle`/`openRuntime` 제거) — DataSource 가 런타임·소유 락의 수명을,
 * [SqliteDataSource.openPort] 가 저수준 커넥션을 준다. 여기는 공유/refcount **정책**만 가진다.
 *
 * [lock] 은 표(맵·refcount)만 지킨다 — 포트 열기는 락 밖에서 한다. refcount 를 먼저 올려 두므로
 * 여는 도중 다른 커넥션이 닫혀도 DataSource 가 내려가지 않고, 워커 spawn 의 직렬화는 core 가 런타임마다 맡는다.
 * 그래서 서로 다른 파일의 커넥션은 동시에 열린다.
 */
internal object WorkerDbRuntimes {
    private class Entry(val ds: SqliteDataSource) {
        var refs = 0
    }

    private val lock = ReentrantLock()
    private val files = HashMap<Path, Entry>()
    private var memory: Entry? = null

    fun openFile(path: Path, readOnly: Boolean): WorkerDbPort {
        val abs = path.toAbsolutePath().normalize()
        val entry = lock.withLock {
            files.getOrPut(abs) {
                val dir = abs.parent ?: error("절대 경로 필요: $abs")
                Entry(SqliteDataSource(dir, abs.fileName.toString()))
            }.also { it.refs++ }
        }
        return open(entry, readOnly) { release(entry) { files.remove(abs, entry) } }
    }

    fun openMemory(readOnly: Boolean): WorkerDbPort {
        val entry = lock.withLock {
            (memory ?: Entry(SqliteDataSource.inMemory()).also { memory = it }).also { it.refs++ }
        }
        return open(entry, readOnly) { release(entry) { if (memory === entry) memory = null } }
    }

    /** 포트를 열고, 포트가 닫힐 때 [onClose] (refcount 반납). 열기 실패도 반납. */
    private fun open(entry: Entry, readOnly: Boolean, onClose: Runnable): WorkerDbPort =
        try {
            entry.ds.openPort(readOnly, onClose)
        } catch (t: Throwable) {
            onClose.run()
            throw t
        }

    /**
     * refcount 를 내리고 0 이면 표에서 빼고([unlink]) DataSource 를 닫는다. 닫기도 락 안에서 한다 — 같은 파일을
     * 곧바로 다시 여는 쪽이 아직 반납 안 된 단독 소유 락과 부딪히지 않게.
     */
    private inline fun release(entry: Entry, unlink: () -> Unit) = lock.withLock {
        if (--entry.refs <= 0) {
            unlink()
            entry.ds.close()
        }
    }
}

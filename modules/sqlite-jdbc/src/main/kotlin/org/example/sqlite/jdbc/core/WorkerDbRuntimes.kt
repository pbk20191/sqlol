package org.example.sqlite.jdbc.core

import org.example.sqlite.core.SqliteDataSource
import org.example.sqlite.core.SqliteOptions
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
 *
 * 옵션 (§48): 파일마다 DataSource 하나라 옵션도 하나다. 처음 연 커넥션의 옵션(지정 안 했으면 기본값)으로 만들고, 뒤에 오는 커넥션이
 * 옵션을 **지정했는데 다르면** SQLException (조용히 무시하지 않는다). 지정하지 않은 커넥션은 열린 쪽에 합류한다.
 */
internal object WorkerDbRuntimes {
    private class Entry(val ds: SqliteDataSource, val options: SqliteOptions) {
        var refs = 0
    }

    private val lock = ReentrantLock()
    private val files = HashMap<Path, Entry>()
    private var memory: Entry? = null

    fun openFile(path: Path, readOnly: Boolean, options: SqliteOptions? = null): WorkerDbPort {
        // 심볼릭 링크·대소문자가 다른 같은 파일이 다른 키가 되면 두 번째 런타임이 소유 락에서 실패한다 → 실제 경로
        val abs = runCatching { path.toRealPath() }.getOrElse { path.toAbsolutePath().normalize() }
        val entry = lock.withLock {
            val e = files[abs]?.also { check(it, options, abs.toString()) } ?: run {
                val dir = abs.parent ?: error("절대 경로 필요: $abs")
                val o = options ?: SqliteOptions()
                Entry(SqliteDataSource(dir, abs.fileName.toString(), o), o).also { files[abs] = it }
            }
            e.also { it.refs++ }
        }
        return open(entry, readOnly) { release(entry) { files.remove(abs, entry) } }
    }

    fun openMemory(readOnly: Boolean, options: SqliteOptions? = null): WorkerDbPort {
        val entry = lock.withLock {
            val e = memory?.also { check(it, options, ":memory:") }
                ?: (options ?: SqliteOptions()).let { o -> Entry(SqliteDataSource.inMemory(o), o).also { memory = it } }
            e.also { it.refs++ }
        }
        return open(entry, readOnly) { release(entry) { if (memory === entry) memory = null } }
    }

    /** 런타임 옵션 비교 — 실행기는 빼고 (객체 동일성이라 같은 설정의 다른 풀도 달라 보인다; 먼저 연 쪽 것을 쓴다). */
    private fun check(e: Entry, requested: SqliteOptions?, what: String) {
        if (requested == null) return
        val have = e.options.copy(executor = null)
        val want = requested.copy(executor = null)
        if (want == have) return
        throw java.sql.SQLException(
            "$what 은 이 JVM 에서 이미 다른 sqlol 옵션으로 열려 있다 — 한 파일은 JVM 에서 런타임 하나를 같이 쓴다. " +
                "열린 것=$have, 요청=$want. sqlol.* 를 빼면 열린 쪽에 합류하고, 다 닫힌 뒤엔 새 옵션으로 열린다.")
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

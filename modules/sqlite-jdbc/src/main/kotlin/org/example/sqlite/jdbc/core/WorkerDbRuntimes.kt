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
 * 옵션 (§48, §51): 파일마다 DataSource 하나 — 그 파일의 락·wal-index·페이지 캐시도 하나다. DataSource 는 처음 연 커넥션의 옵션
 * (지정 안 했으면 기본값)으로 만든다. 뒤에 오는 커넥션은 런타임 옵션(memoryMode·linearMemory·extensions 등)을 **자기 것으로**
 * 열고 (core 가 같은 파일 상태 위에 그 설정의 런타임을 붙인다), 파일 단위 옵션(locking·jvmPageCache·tempStore·attachDirs)이
 * 열린 것과 다르면 SQLException. 옵션을 지정하지 않은 커넥션은 DataSource 의 옵션으로 합류한다.
 */
internal object WorkerDbRuntimes {
    private class Entry(val ds: SqliteDataSource) {
        var refs = 0
    }

    private val lock = ReentrantLock()
    private val files = HashMap<Path, Entry>()
    private var memory: Entry? = null

    fun openFile(path: Path, readOnly: Boolean, options: SqliteOptions? = null): WorkerDbPort {
        // 심볼릭 링크·대소문자가 다른 같은 파일이 다른 키가 되면 두 번째 런타임이 소유 락에서 실패한다 → 실제 경로
        val abs = runCatching { path.toRealPath() }.getOrElse { path.toAbsolutePath().normalize() }
        val entry = lock.withLock {
            val created = files[abs] == null
            val e = files[abs] ?: run {
                val dir = abs.parent ?: error("절대 경로 필요: $abs")
                Entry(SqliteDataSource(dir, abs.fileName.toString(), options ?: SqliteOptions())).also { files[abs] = it }
            }
            e.also { it.refs++ } to created
        }
        // 방금 만든 DataSource 는 이미 그 옵션이다 — 다시 넘기지 않는다
        return open(entry.first, readOnly, options.takeUnless { entry.second }, abs.toString()) {
            release(entry.first) { files.remove(abs, entry.first) }
        }
    }

    fun openMemory(readOnly: Boolean, options: SqliteOptions? = null): WorkerDbPort {
        val entry = lock.withLock {
            val created = memory == null
            val e = memory ?: Entry(SqliteDataSource.inMemory(options ?: SqliteOptions())).also { memory = it }
            e.also { it.refs++ } to created
        }
        return open(entry.first, readOnly, options.takeUnless { entry.second }, ":memory:") {
            release(entry.first) { if (memory === entry.first) memory = null }
        }
    }

    /**
     * 포트를 열고, 포트가 닫힐 때 [onClose] (refcount 반납). 열기 실패도 반납.
     * 파일 단위 옵션이 다르면 core 가 IllegalArgumentException — SQLException 으로 (조용히 무시하지 않는다).
     */
    private fun open(entry: Entry, readOnly: Boolean, options: SqliteOptions?, what: String, onClose: Runnable): WorkerDbPort =
        try {
            entry.ds.openPort(readOnly, onClose, options)
        } catch (e: IllegalArgumentException) {
            onClose.run()
            throw java.sql.SQLException("$what 은 이 JVM 에서 이미 열려 있고 ${e.message}. " +
                "sqlol.* 의 파일 단위 옵션을 빼면 열린 쪽에 합류하고, 다 닫힌 뒤엔 새 옵션으로 열린다.", e)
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

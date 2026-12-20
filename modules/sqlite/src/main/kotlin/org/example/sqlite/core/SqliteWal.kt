package org.example.sqlite.core

import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 다중 커넥션 WAL — **고정 풀형** single-writer + bounded-reader. (온디맨드 커넥션은 [SqliteDataSource])
 *
 * park-carrier 직접 실행 모델 (§9.2): 워커는 잠든 wasm pthread + WAL 커넥션이고, 호출은 caller
 * 스레드가 직접 한다:
 *  - **writer 워커 1**: per-child 락이 곧 writer 직렬화 (WAL 의 "동시 writer 1명").
 *  - **reader 워커 N + 풀(LinkedBlockingQueue)**: caller 가 유휴 reader 를 빌려 직접 실행 후 반납 —
 *    워크스틸링 동치. **read 는 write 와 겹쳐도 안전** (WAL 스냅샷 읽기, §9.1).
 *  - 견고화 규율: 파일 선-생성 / 런타임 spawn 락으로 순차 spawn (§9) / BUSY·PROTOCOL 재시도 ([RetryPolicy]).
 *
 * 전제: JEP 491(JDK 24+) JVM — caller 가 가상 스레드여도 락/park 에서 pinning 없음.
 */
class SqliteWal private constructor(
    private val handle: SqliteDataSource.RuntimeHandle,
    private val writer: SqliteWorker,
    private val readers: List<SqliteWorker>,
    private val readerPool: LinkedBlockingQueue<SqliteWorker>,
    /** §27 커넥션별 메모리 모드에서 워커마다 만든 런타임 (공유 모드면 비어 있음). */
    private val ownedRuntimes: List<JvmVfsRuntime> = emptyList(),
) : AutoCloseable {

    private fun <T> borrowReader(fn: (SqliteWorker) -> T): T {
        val w = readerPool.poll(60, TimeUnit.SECONDS) ?: error("reader 풀 고갈 (60s)")
        try {
            return fn(w)
        } finally {
            readerPool.put(w)
        }
    }

    /** DDL/DML — writer 워커의 per-child 락이 직렬화 (구조 그대로). [params] = ?-바인딩 값. rc!=0 이면 예외. */
    fun exec(sql: String, vararg params: Any?) {
        val r = writer.run(sql, isQuery = false, params.toList())
        check(r.rc == 0) { "exec rc=${r.rc} (${r.text}): $sql" }
    }

    /** SELECT 첫 행 첫 컬럼을 정수로 — write 와도 동시 (WAL 스냅샷 읽기). [params] = ?-바인딩 값. */
    fun queryLong(sql: String, vararg params: Any?): Long = borrowReader { w ->
        val r = w.run(sql, isQuery = true, params.toList())
        check(r.rc == 0) { "query rc=${r.rc} (${r.text}): $sql" }
        r.long
    }

    /** SELECT 첫 행 첫 컬럼을 텍스트로 — write 와도 동시. 빈 결과 "". [params] = ?-바인딩 값. */
    fun queryText(sql: String, vararg params: Any?): String = borrowReader { w ->
        val r = w.run(sql, isQuery = true, params.toList())
        check(r.rc == 0) { "query rc=${r.rc} (${r.text}): $sql" }
        r.text
    }

    /**
     * 다중 행/열 SELECT — reader 를 빌려 caller 스레드에서 전 행 materialize (행당 왕복 없음,
     * 한 워커가 끝까지 처리하므로 스냅샷 안전). 대형 결과는 LIMIT 로 제한할 것.
     */
    fun query(sql: String, vararg params: Any?): List<SqliteRow> {
        val p = params.toList()
        return borrowReader { w -> w.run { s -> s.queryRows(sql, p) } }
    }

    internal val rt: JvmVfsRuntime get() = handle.rt
    internal fun runtimes(): List<JvmVfsRuntime> = handle.runtimes()
    private val closed = AtomicBoolean(false)

    /** 워커 종료(in-flight 호출은 per-child 락으로 자연 대기) → 런타임·소유 락·임시 저장소 반납. 멱등. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // 워커 하나가 실패해도 나머지는 닫는다 (전엔 writer 가 실패하면 reader 는 건너뛰고 그 밑의 런타임을 닫았다, §48)
        var err: Throwable? = null
        (listOf(writer) + readers).forEach { w -> runCatching { w.stop() }.onFailure { e -> if (err == null) err = e else err!!.addSuppressed(e) } }
        if (err != null) { closed.set(false); throw err!! }   // 실행 중 문장이 끝나지 않았다 — 런타임은 그대로, 다시 close 가능
        ownedRuntimes.forEach { runCatching { it.close() } }
        handle.close()
    }

    companion object {
        /**
         * [hostDir]/[fileName] 파일 DB 를 writer 1 + reader [readers] 워커로 연다.
         * 스키마(CREATE TABLE 등)는 생성 후 [exec] 로 만든다.
         */
        @JvmStatic
        @JvmOverloads
        fun open(hostDir: Path, fileName: String, readers: Int = 3, options: SqliteOptions = SqliteOptions()): SqliteWal {
            require(readers >= 1) { "readers must be >= 1 (읽기는 reader 풀에서만 돈다)" }
            val h = SqliteDataSource.openRuntimeHandle(hostDir, fileName, options)
            val spawned = ArrayList<SqliteWorker>(readers + 1)
            val owned = ArrayList<JvmVfsRuntime>()
            try {
                // newWorker 가 런타임의 spawn 락으로 하나씩 만든다 (§9: 동시 open/WAL/memory.grow 경합 방지)
                repeat(readers + 1) {
                    val crt = h.connectionRuntime()
                    if (crt !== h.rt) owned += crt
                    spawned += crt.newWorker(h.guestPath)
                    options.cacheSizeKiB?.let { kib -> spawned.last().run("PRAGMA cache_size=-$kib", isQuery = false) }
                }
            } catch (t: Throwable) {
                spawned.forEach { runCatching { it.stop() } }
                owned.forEach { runCatching { it.close() } }
                h.close()
                throw t
            }
            val readerWorkers = spawned.drop(1)
            return SqliteWal(h, spawned[0], readerWorkers, LinkedBlockingQueue(readerWorkers), owned)
        }
    }
}

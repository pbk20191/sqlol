package org.example.sqlite.core

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * **시제품** — 커넥션별 선형 메모리 + 다중 커넥션 WAL (BUILD.md §21). 기본 경로([SqliteDataSource] 등)는 건드리지 않는다.
 *
 * 커넥션 하나 = [JvmVfsRuntime] 하나 = 자기 memory 0 (SQLite 전역 상태·C 힙·WASI fd 표 전부 따로, 프로세스처럼).
 * 공유하는 건 [SharedVfs] 뿐: 파일·shm 락, wal-index 원본(JVM 힙), 페이지 캐시. 커넥션을 닫으면 그 메모리가
 * 통째로 GC 대상이 된다 — 선형 메모리는 줄일 수 없다는 제약을 커넥션 수명으로 푸는 방식.
 *
 * 호출은 caller 스레드가 그 커넥션 런타임의 main 인스턴스에 직접 한다 (런타임의 mainLock 이 커넥션 하나를 직렬화).
 * 서로 다른 커넥션은 서로 다른 인스턴스·메모리라 **진짜로 병렬**이다.
 */
internal class IsolatedWalGroup(
    private val hostDir: Path,
    private val fileName: String,
    /** §23 가상 스레드 양보 간격 (0 = 끔). */
    private val yieldEveryOps: Int = 0,
    /** §25/§26 linear memory 구현 (커넥션마다 하나). 기본 HEAP — 커넥션별이라 원자 연산 락이 경합하지 않고 GC 가 힙으로 회수. */
    private val linearMemory: LinearMemory = LinearMemory.HEAP,
) : AutoCloseable {
    val shared = SharedVfs()
    private val ownerLock = DbOwnerLock.acquire(hostDir, fileName)
    /** §24 이 묶음의 런타임들은 같은 파일을 한 소유자(shared)로 연다 — 다른 DataSource 의 ATTACH 는 거절. */
    private val mainFile = hostDir.resolve(fileName)
    private val tmp: Path = hostDir.resolve(".tmp")
    private val open = ConcurrentHashMap.newKeySet<Connection>()
    private val closed = AtomicBoolean(false)
    val guestPath = "/db/$fileName"

    init {
        try {
            // 소유 락을 잡은 뒤의 실패는 전부 여기서 되돌린다 (아니면 이 JVM 안에서 그 DB 를 다시 못 연다)
            HostFileOwners.pin(mainFile, shared)
            Files.createDirectories(tmp)
            JvmVfsRuntime(mapOf("/db" to hostDir, "/tmp" to tmp), 0, null, 0, shared, true, linearMemory).use { rt ->   // 파일 선-생성 + WAL 영속화
                val db = rt.openDb(guestPath)
                rt.exec(db, "PRAGMA journal_mode=WAL")
                rt.closeDb(db)
            }
        } catch (t: Throwable) {
            HostFileOwners.unpin(mainFile, shared); ownerLock.close(); throw t
        }
    }

    fun connect(): Connection {
        check(!closed.get()) { "group closed" }
        val rt = JvmVfsRuntime(mapOf("/db" to hostDir, "/tmp" to tmp), 0, null, yieldEveryOps, shared, true, linearMemory)
        try {
            // 기본 모드와 같은 실행 경로: 워커(child 인스턴스 + 그 WAL 커넥션, busy_timeout=5000)를 쓴다.
            // 다른 점은 그 워커가 기대는 메모리가 이 커넥션 전용이라는 것뿐.
            return Connection(rt, rt.newWorker(guestPath)).also { open += it }
        } catch (t: Throwable) {
            rt.close(); throw t
        }
    }

    inner class Connection internal constructor(val rt: JvmVfsRuntime, private val worker: SqliteWorker) : AutoCloseable {
        private val done = AtomicBoolean(false)

        /** sqlite3_exec rc 그대로. */
        fun exec(sql: String): Int = worker.run { it.exec(sql) }

        /** BUSY(5)/LOCKED(6)/PROTOCOL(15)/BUSY_SNAPSHOT 재시도 (최대 30초) — 실패한 트랜잭션은 ROLLBACK 으로 정리하고 처음부터. */
        fun execRetry(sql: String): Int = retryExec(30_000) { worker.run { s ->
            val rc = s.exec(sql)
            if (rc and 0xff in TRANSIENT) s.exec("ROLLBACK")
            rc
        } }

        fun queryLong(sql: String): Long = worker.run(sql, isQuery = true).also { check(it.rc == 0) { "rc=${it.rc} $sql" } }.long
        fun queryText(sql: String): String = worker.run(sql, isQuery = true).also { check(it.rc == 0) { "rc=${it.rc} $sql" } }.text

        /** 이 커넥션의 선형 메모리 크기 (바이트). */
        fun linearMemoryBytes(): Long = rt.mem.pages().toLong() * 65536

        override fun close() {
            if (!done.compareAndSet(false, true)) return
            try {
                worker.stop()
            } finally {
                open -= this
                rt.close()
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            open.toList().forEach { runCatching { it.close() } }
        } finally {
            HostFileOwners.unpin(mainFile, shared)
            ownerLock.close()
        }
    }
}

internal val TRANSIENT = setOf(5, 6, 15)

/** 일시적 rc 면 [deadlineMs] 안에서 다시 — 대기는 SQLite busy handler(busy_timeout)가 이미 했으므로 짧게 양보만. */
internal inline fun retryExec(deadlineMs: Long, attempt: () -> Int): Int {
    val deadline = System.nanoTime() + deadlineMs * 1_000_000
    while (true) {
        val rc = attempt()
        if (rc and 0xff !in TRANSIENT || System.nanoTime() > deadline) return rc
        Thread.yield()
    }
}

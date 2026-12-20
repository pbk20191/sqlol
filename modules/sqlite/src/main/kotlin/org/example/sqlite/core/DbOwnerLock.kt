package org.example.sqlite.core

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ThreadLocalRandom
import kotlin.concurrent.withLock

/**
 * **호스트(OS) 레벨 단독 소유 가드** — "런타임 하나가 DB 파일을 독점한다"는 운영 전제를
 * OS advisory 락([FileChannel.tryLock])으로 강제한다. wasm 안(WASI)에는 파일 락 시스콜이 없지만,
 * 호스트 JVM 은 진짜 OS 프로세스이므로 여기서 잠근다 — unix-excl 이 하려던 보장의 JVM 판.
 *
 * **사이드카(`<db>.jvmlock`)에 거는 이유**: POSIX fcntl 락은 "프로세스가 그 파일의 **아무 fd 나
 * 닫으면** 락이 풀리는" 함정이 있다 — guest(wasi)가 워커 커넥션을 닫을 때마다 DB 파일 fd 를 닫으므로,
 * DB 파일 자체에 건 호스트 락은 수시로 증발한다. 사이드카는 아무도 안 여니 안전하다.
 *
 * **사이드카는 close 시 삭제한다** (잔재 미관 — JDBC 드라이버가 사용자 디렉터리에 영구 파일을 남기지
 * 않게). 삭제/재생성의 고전적 레이스("고아 inode 를 잠그고 소유로 착각")는 acquire 의 **토큰 왕복
 * 재검증**으로 닫는다: 락 획득 후 자기 fd 에 난수 토큰을 쓰고 경로를 새로 열어 읽었을 때 같은 값이면
 * fd 의 inode == 경로의 현재 inode (직전 소유자가 삭제했다면 불일치/ENOENT → 재시도).
 *
 * 보호 범위: ① 다른 프로세스의 이 라이브러리(또는 사이드카를 확인하는 협조적 도구) ② 같은 JVM 의
 * 중복 런타임 ([OverlappingFileLockException] 변환). **비협조적 네이티브 도구(예: sqlite3 CLI)는 못
 * 막는다** — 그쪽은 DB 파일의 fcntl 바이트만 보므로, 운영상 DB 디렉터리를 외부 도구와 공유하지 말 것.
 */
internal class DbOwnerLock private constructor(
    private val path: Path,
    private val channel: FileChannel,
    private val lock: FileLock,
    /** §32 nativeLocking 모드 = shared 락 (opt-in 프로세스끼리 공존, 기본 모드와는 서로 배제). */
    private val shared: Boolean,
    /** fileKey 가 없는 파일시스템(Windows 등)의 토큰 재검증용 두 번째 fd — 락을 놓을 때까지 연 채로 둔다. */
    private val verifier: FileChannel?,
    /** 잠근 파일이 지금 경로의 파일임을 확인했나 (fileKey 재검증 또는 토큰 왕복) — 테스트용. */
    internal val identityChecked: Boolean,
) : AutoCloseable {

    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    /** acquire 때 등록한 정체성 키 (경로 + fileKey) — close 가 정확히 이것만 지운다. */
    internal var keys: List<Any> = emptyList()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (shared) {
            // 마지막 opt-in 프로세스면 지운다: shared 를 놓고 exclusive 가 되면 아무도 없다 → 지우고 놓는다.
            // 그 틈에 같은 inode 를 연 프로세스는 acquire 의 stat 재검증(경로가 사라짐/바뀜)으로 재시도한다.
            runCatching { lock.release() }
            runCatching { channel.tryLock(LOCK_POS, LOCK_LEN, false)?.let { x -> runCatching { Files.deleteIfExists(path) }; x.release() } }
        } else {
            // 락을 쥔 채로 삭제 → 해제 (역순이면 삭제 전에 새 소유자가 옛 inode 를 잠글 수 있다).
            // Windows 는 열린 파일 삭제가 거부될 수 있음 — 그 경우 사이드카 잔존 (무해, 다음 acquire 가 재사용).
            runCatching { Files.deleteIfExists(path) }
            runCatching { lock.release() }
        }
        runCatching { channel.close() }
        runCatching { verifier?.close() }
        registry.withLock { held.removeAll(keys.toSet()) }
    }

    companion object {
        /**
         * 락 구간 = 토큰(0..8) **뒤**부터 끝까지. Windows 바이트 락은 강제(mandatory) 락이라 잠긴 구간은 같은 프로세스의
         * 다른 핸들도 읽지 못한다 — 0 부터 잠그면 fileKey 가 없는 Windows 의 토큰 재검증 읽기가 늘 실패해 어떤 DB 도 열 수 없었다.
         * POSIX(advisory)에선 의미 차이 없음: 이 구간끼리 겹치므로 배제 관계는 그대로.
         */
        private const val LOCK_POS = 16L
        private const val LOCK_LEN = Long.MAX_VALUE - LOCK_POS

        /**
         * 이 JVM 이 쥔 사이드카의 정체성 — 경로(정규화)와 **fileKey(dev, ino)** 둘 다. 같은 JVM 의 두 번째 acquire 는 **채널을 열기 전에**
         * 거부한다: 열었다 닫으면(겹침 예외 후 close) POSIX 는 첫 소유자의 락까지 푼다. 경로만으론 별칭(심볼릭 링크, 대소문자 무시 APFS,
         * 하드 링크)을 못 잡으므로 fileKey 로도 본다. acquire 전체를 [registry] 로 직렬화해 "둘 다 아직 없음 → 둘 다 연다" 틈도 닫는다.
         */
        private val held = HashSet<Any>()
        private val registry = java.util.concurrent.locks.ReentrantLock()
        /** 겹침 예외를 낸 채널 — 닫으면 남의 락이 풀리므로 닫지 않고 둔다 (레지스트리가 막으므로 실제로는 오지 않는다). */
        private val parked = ArrayList<FileChannel>()
        private fun key(p: Path): Path = p.toAbsolutePath().normalize()

        private fun fileKey(p: Path): Any? =
            runCatching { Files.readAttributes(p, BasicFileAttributes::class.java).fileKey() }.getOrNull()

        private fun inUse(fileName: String) = IllegalStateException("DB '$fileName' 은 같은 JVM 의 다른 런타임이 사용 중입니다")

        /**
         * @param shared §32 nativeLocking 모드 — shared 락. 기본 모드(exclusive)와 서로 거부한다.
         *
         * 정체성 재검증(잠근 inode 가 아직 경로의 inode 인가): **같은 파일을 다른 fd 로 열었다 닫으면 POSIX 는 이 프로세스의
         * 락을 전부 푼다** — 그래서 경로 stat 의 fileKey(dev, ino)를 열기 전·후·잠근 뒤 세 번 비교한다 (fd 를 새로 열지 않음).
         * fileKey 가 없는 파일시스템이면 토큰 왕복으로 하되 두 번째 fd 는 락을 놓을 때까지 닫지 않는다.
         *
         * 인터럽트: 기다림(shared 의 삭제 틈) 중에도 던지지 않고 끝까지 시도한 뒤 플래그를 되살린다.
         */
        fun acquire(hostDir: Path, fileName: String, shared: Boolean = false): DbOwnerLock = registry.withLock {
            val path = hostDir.resolve("$fileName.jvmlock")
            val pk = key(path)
            if (pk in held) throw inUse(fileName)
            fileKey(path)?.let { if (it in held) throw inUse(fileName) }
            val l = acquire0(path, fileName, shared)
            l.keys = listOfNotNull(pk, fileKey(path))
            held.addAll(l.keys)
            l
        }

        private fun acquire0(path: Path, fileName: String, shared: Boolean): DbOwnerLock {
            // 인터럽트 플래그를 내려 두고(채널 I/O 가 인터럽트로 닫히지 않게, sleep 이 던지지 않게) 끝에 되살린다
            var interrupted = Thread.interrupted()
            try { return acquire1(path, fileName, shared) { interrupted = true } }
            finally { if (interrupted) Thread.currentThread().interrupt() }
        }

        private inline fun acquire1(path: Path, fileName: String, shared: Boolean, onInterrupt: () -> Unit): DbOwnerLock {
            repeat(16) {
                val k0 = fileKey(path)
                val ch = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
                var keep = false        // 성공(반환) 또는 겹침(닫으면 안 됨) 이면 true — 그 밖의 모든 출구에서 ch 를 닫는다
                try {
                    val k1 = fileKey(path)
                    val fl = try {
                        var l = ch.tryLock(LOCK_POS, LOCK_LEN, shared)
                        // shared: 마지막 opt-in 프로세스가 지우려고 잠깐 exclusive 를 잡는 틈일 수 있다 — 잠시 기다린다
                        var tries = 0
                        while (l == null && shared && tries++ < 50) {
                            try { Thread.sleep(10) } catch (_: InterruptedException) { onInterrupt() }
                            l = ch.tryLock(LOCK_POS, LOCK_LEN, true)
                        }
                        l
                    } catch (e: OverlappingFileLockException) {
                        keep = true; synchronized(parked) { parked += ch }
                        throw IllegalStateException("DB '$fileName' 은 같은 JVM 의 다른 런타임이 사용 중입니다", e)
                    }
                    if (fl == null) {
                        val msg = if (shared) {
                            "DB '$fileName' 는 다른 프로세스가 기본(단독 소유) 모드로 쓰는 중입니다 (nativeLocking 과 섞어 쓸 수 없음)"
                        } else {
                            val byNative = runCatching { ch.tryLock(LOCK_POS, LOCK_LEN, true)?.also { it.release() } != null }.getOrDefault(false)
                            if (byNative) "DB '$fileName' 은 다른 프로세스가 사용 중입니다 (네이티브 락(nativeLocking) 모드 프로세스가 사용 중)"
                            else "DB '$fileName' 은 다른 프로세스가 사용 중입니다"
                        }
                        throw IllegalStateException(msg)
                    }
                    if (k1 != null) {
                        if (k0 != null && k0 == k1 && fileKey(path) == k1) { keep = true; return DbOwnerLock(path, ch, fl, shared, null, true) }
                        // k0 == null: 방금 만들었다 — 한 번 더 (k0 확보). 아니면 고아 inode (직전 소유자가 close 에서 삭제) — 재시도
                    } else {
                        // fileKey 없음 (Windows): 토큰 왕복. shared 도 한다 — 안 하면 exclusive 소유자가 close 에서 지운 옛 파일을 잠그고
                        // 소유로 착각해, 새 파일을 잠근 기본 모드 프로세스와 공존할 수 있다. shared 끼리는 토큰을 서로 덮을 수 있다
                        // (확인 전에 덮이면 불일치 → 재시도, 확인 뒤면 무해). verifier 는 닫지 않는다 — 닫으면 POSIX 에선 락이 풀린다.
                        val token = ThreadLocalRandom.current().nextLong()
                        ch.write(ByteBuffer.allocate(8).putLong(0, token), 0)
                        ch.force(false)
                        val v = runCatching { FileChannel.open(path, StandardOpenOption.READ) }.getOrNull()
                        val seen = v?.let { c2 -> runCatching { ByteBuffer.allocate(8).also { c2.read(it, 0) }.getLong(0) }.getOrNull() }
                        if (seen == token) { keep = true; return DbOwnerLock(path, ch, fl, shared, v, true) }
                        runCatching { v?.close() }
                    }
                    runCatching { fl.release() }
                } finally {
                    if (!keep) runCatching { ch.close() }
                }
            }
            throw IllegalStateException("DB '$fileName' 소유 락 획득 실패 (삭제/재생성 경합 지속)")
        }
    }
}

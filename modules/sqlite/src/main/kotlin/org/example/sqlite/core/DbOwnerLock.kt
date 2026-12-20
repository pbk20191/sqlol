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
) : AutoCloseable {

    override fun close() {
        if (shared) {
            // 마지막 opt-in 프로세스면 지운다: shared 를 놓고 exclusive 가 되면 아무도 없다 → 지우고 놓는다.
            // 그 틈에 같은 inode 를 연 프로세스는 acquire 의 stat 재검증(경로가 사라짐/바뀜)으로 재시도한다.
            runCatching { lock.release() }
            runCatching { channel.tryLock(0, Long.MAX_VALUE, false)?.let { x -> runCatching { Files.deleteIfExists(path) }; x.release() } }
        } else {
            // 락을 쥔 채로 삭제 → 해제 (역순이면 삭제 전에 새 소유자가 옛 inode 를 잠글 수 있다).
            // Windows 는 열린 파일 삭제가 거부될 수 있음 — 그 경우 사이드카 잔존 (무해, 다음 acquire 가 재사용).
            runCatching { Files.deleteIfExists(path) }
            runCatching { lock.release() }
        }
        runCatching { channel.close() }
        runCatching { verifier?.close() }
        held.remove(key(path))
    }

    companion object {
        /**
         * 이 JVM 이 쥔 사이드카 — 같은 JVM 의 두 번째 acquire 는 **채널을 열기 전에** 거부한다. 열었다 닫으면(겹침 예외 후 close)
         * POSIX 는 첫 소유자의 락까지 푼다.
         */
        private val held = java.util.concurrent.ConcurrentHashMap.newKeySet<Path>()
        private fun key(p: Path): Path = p.toAbsolutePath().normalize()

        private fun fileKey(p: Path): Any? =
            runCatching { Files.readAttributes(p, BasicFileAttributes::class.java).fileKey() }.getOrNull()

        /**
         * @param shared §32 nativeLocking 모드 — shared 락. 기본 모드(exclusive)와 서로 거부한다.
         *
         * 정체성 재검증(잠근 inode 가 아직 경로의 inode 인가): **같은 파일을 다른 fd 로 열었다 닫으면 POSIX 는 이 프로세스의
         * 락을 전부 푼다** — 그래서 경로 stat 의 fileKey(dev, ino)를 열기 전·후·잠근 뒤 세 번 비교한다 (fd 를 새로 열지 않음).
         * fileKey 가 없는 파일시스템이면 토큰 왕복으로 하되 두 번째 fd 는 락을 놓을 때까지 닫지 않는다.
         */
        fun acquire(hostDir: Path, fileName: String, shared: Boolean = false): DbOwnerLock {
            val path = hostDir.resolve("$fileName.jvmlock")
            if (!held.add(key(path))) throw IllegalStateException("DB '$fileName' 은 같은 JVM 의 다른 런타임이 사용 중입니다")
            try {
                return acquire0(path, fileName, shared)
            } catch (t: Throwable) {
                held.remove(key(path))
                throw t
            }
        }

        private fun acquire0(path: Path, fileName: String, shared: Boolean): DbOwnerLock {
            repeat(16) {
                val k0 = fileKey(path)
                val ch = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
                val k1 = fileKey(path)
                val fl = try {
                    var l = ch.tryLock(0, Long.MAX_VALUE, shared)
                    // shared: 마지막 opt-in 프로세스가 지우려고 잠깐 exclusive 를 잡는 틈일 수 있다 — 잠시 기다린다
                    var tries = 0
                    while (l == null && shared && tries++ < 50) { Thread.sleep(10); l = ch.tryLock(0, Long.MAX_VALUE, true) }
                    l
                } catch (e: OverlappingFileLockException) {
                    ch.close()
                    throw IllegalStateException("DB '$fileName' 은 같은 JVM 의 다른 런타임이 사용 중입니다", e)
                }
                if (fl == null) {
                    val msg = if (shared) {
                        "DB '$fileName' 는 다른 프로세스가 기본(단독 소유) 모드로 쓰는 중입니다 (nativeLocking 과 섞어 쓸 수 없음)"
                    } else {
                        val byNative = runCatching { ch.tryLock(0, Long.MAX_VALUE, true)?.also { it.release() } != null }.getOrDefault(false)
                        if (byNative) "DB '$fileName' 은 다른 프로세스가 사용 중입니다 (네이티브 락(nativeLocking) 모드 프로세스가 사용 중)"
                        else "DB '$fileName' 은 다른 프로세스가 사용 중입니다"
                    }
                    ch.close()
                    throw IllegalStateException(msg)
                }
                if (k1 != null) {
                    if (k0 == null) { runCatching { fl.release() }; ch.close(); return@repeat }   // 방금 만들었다 — 한 번 더 (k0 확보)
                    if (k0 == k1 && fileKey(path) == k1) return DbOwnerLock(path, ch, fl, shared, null)
                } else if (!shared) {
                    // fileKey 없음: 토큰 왕복 (verifier 는 닫지 않는다 — 닫으면 POSIX 에선 락이 풀린다)
                    val token = ThreadLocalRandom.current().nextLong()
                    ch.write(ByteBuffer.allocate(8).putLong(0, token), 0)
                    ch.force(false)
                    val v = runCatching { FileChannel.open(path, StandardOpenOption.READ) }.getOrNull()
                    val seen = v?.let { c2 -> runCatching { ByteBuffer.allocate(8).also { c2.read(it, 0) }.getLong(0) }.getOrNull() }
                    if (seen == token) return DbOwnerLock(path, ch, fl, shared, v)
                    runCatching { v?.close() }
                } else {
                    return DbOwnerLock(path, ch, fl, shared, null)   // fileKey 없는 FS 의 shared: 재검증 생략 (nativeLocking 은 POSIX 전용)
                }
                // 고아 inode (직전 소유자가 close 에서 삭제) — 정리하고 재시도
                runCatching { fl.release() }
                runCatching { ch.close() }
            }
            throw IllegalStateException("DB '$fileName' 소유 락 획득 실패 (삭제/재생성 경합 지속)")
        }
    }
}

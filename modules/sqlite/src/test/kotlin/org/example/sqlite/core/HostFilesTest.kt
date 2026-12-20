package org.example.sqlite.core

import java.io.BufferedReader
import java.io.Writer
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** §32 HostFiles — 프로세스 수준 fcntl 바이트 락 (자식 JVM [LockProbe] 와 겨룸). */
class HostFilesTest {
    private val dir: Path = Files.createTempDirectory("hostfiles")
    private val db: Path = dir.resolve("a.db")
    private val shm: Path = dir.resolve("a.db-shm")
    private val probes = ArrayList<Probe>()

    inner class Probe(first: Path = db) {
        private val p = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", System.getProperty("java.class.path"), "org.example.sqlite.core.LockProbeKt", first.toString(), shm.toString(),
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        private val r: BufferedReader = p.inputStream.bufferedReader()
        private val w: Writer = p.outputStream.bufferedWriter()
        init { assertEquals("ready", r.readLine()); probes += this }
        fun cmd(c: String): String { w.write(c + "\n"); w.flush(); return r.readLine() }
        fun kill() { p.destroyForcibly(); p.waitFor() }
    }

    @AfterTest
    fun cleanup() { probes.forEach { it.kill() } }

    @Test
    fun `SHARED 공존`() {
        val h = HostFiles.open(db)
        try {
            assertEquals(0, HostFiles.dbLockTo(h, 1))
            assertEquals("ok", Probe().cmd("shared"))
        } finally { HostFiles.dbUnlockTo(h, 0); HostFiles.close(h) }
    }

    @Test
    fun `RESERVED 배타`() {
        val c = Probe()
        assertEquals("ok", c.cmd("shared")); assertEquals("ok", c.cmd("reserved"))
        val h = HostFiles.open(db)
        try {
            assertEquals(0, HostFiles.dbLockTo(h, 1))
            assertEquals(5, HostFiles.dbLockTo(h, 2))
            assertTrue(HostFiles.dbOtherReserved(h))
            c.cmd("unlock 1")
            assertFalse(HostFiles.dbOtherReserved(h))
        } finally { HostFiles.dbUnlockTo(h, 0); HostFiles.close(h) }
    }

    @Test
    fun `PENDING 이 새 SHARED 를 막음`() {
        val c = Probe()
        assertEquals("ok", c.cmd("shared")); assertEquals("ok", c.cmd("reserved")); assertEquals("ok", c.cmd("pending"))
        val h = HostFiles.open(db)
        try {
            assertEquals(5, HostFiles.dbLockTo(h, 1))
        } finally { HostFiles.dbUnlockTo(h, 0); HostFiles.close(h) }
    }

    @Test
    fun `EXCLUSIVE 승격 - 남이 SHARED 면 BUSY 이고 우리 SHARED 유지`() {
        val c1 = Probe()
        assertEquals("ok", c1.cmd("shared"))
        val h = HostFiles.open(db)
        try {
            assertEquals(0, HostFiles.dbLockTo(h, 1))
            assertEquals(0, HostFiles.dbLockTo(h, 2))
            assertEquals(0, HostFiles.dbLockTo(h, 3))
            assertEquals(5, HostFiles.dbLockTo(h, 4))
            assertEquals("busy", Probe().cmd("rawx ${HostFiles.SHARED_FIRST} ${HostFiles.SHARED_SIZE}"))
            assertEquals("ok", c1.cmd("unlock 0"))
            assertEquals(0, HostFiles.dbLockTo(h, 4))
            assertEquals("busy", c1.cmd("shared"))
            assertEquals(0, HostFiles.dbUnlockTo(h, 1))
            assertEquals("ok", c1.cmd("shared"))
        } finally { HostFiles.dbUnlockTo(h, 0); HostFiles.close(h) }
    }

    @Test
    fun `shm 슬롯`() {
        val c = Probe()
        assertEquals("ok", c.cmd("shm 3 s"))
        val h = HostFiles.open(shm)
        try {
            assertEquals(5, HostFiles.shmLock(h, 3, true))
            assertEquals(0, HostFiles.shmLock(h, 3, false))
            HostFiles.shmUnlock(h, 3)
            assertEquals("ok", c.cmd("shmun 3"))
            assertEquals(0, HostFiles.shmLock(h, 3, true))
            assertEquals("busy", c.cmd("shm 3 s"))
            HostFiles.shmUnlock(h, 3)
        } finally { HostFiles.close(h) }
    }

    @Test
    fun `DMS 첫 사용자 절단`() {
        Files.write(shm, ByteArray(100) { 7 })
        val h = HostFiles.open(shm)
        try {
            assertEquals(0, HostFiles.dmsAttach(h))
            assertEquals(0L, Files.size(shm))
            HostFiles.write(h, ByteBuffer.wrap(ByteArray(100) { 9 }), 0)
            assertEquals("ok", Probe().cmd("dms"))
            assertEquals(100L, Files.size(shm))   // 다른 프로세스(우리)가 쓰는 중이라 자르지 않는다
        } finally { HostFiles.dmsDetach(h); HostFiles.close(h) }
    }

    @Test
    fun `close 함정 없음`() {
        val h1 = HostFiles.open(db)
        val h2 = HostFiles.open(db)
        assertEquals(0, HostFiles.dbLockTo(h1, 1))
        assertEquals(0, HostFiles.dbLockTo(h1, 2))
        HostFiles.close(h2)
        assertEquals("busy", Probe().let { it.cmd("shared"); it.cmd("reserved") })
        HostFiles.dbUnlockTo(h1, 0)
        HostFiles.close(h1)
        assertFalse(HostFiles.isOpen(db))
    }

    @Test
    fun `-shm 확장은 끝에 덧붙이기만 - 남이 쓰기 중이어도 읽기 쪽이 늘리고 기존 바이트는 그대로`() {
        // 네이티브는 32KiB region 단위로 키우고 우리는 64KiB 쌍으로 매핑한다 — 홀수 region 에서 읽기 쪽이 늘려야 한다 (리뷰 I1)
        Files.write(shm, ByteArray(32768) { 7 })
        val c = Probe()
        assertEquals("ok", c.cmd("shm 0 x"))            // 다른 프로세스가 WAL 쓰기 중
        val h = HostFiles.open(shm)
        try {
            assertEquals(0, HostFiles.extendShm(h, 65536))
            assertEquals(65536L, Files.size(shm))
            val bytes = readAround(shm, HostFiles.SHM_BASE)   // 자식이 슬롯 0 을 exclusive — Windows 는 그 바이트를 읽을 수도 없다
            assertTrue((0 until 32768).all { it == HostFiles.SHM_BASE.toInt() || bytes[it] == 7.toByte() })
            assertTrue((32768 until 65536).all { bytes[it] == 0.toByte() })
            assertEquals(0, HostFiles.extendShm(h, 65536))   // 이미 충분 — 그대로
            assertEquals(65536L, Files.size(shm))
        } finally { HostFiles.close(h) }
    }

    /** 파일 전체를 읽되 [skip] 바이트 하나는 건너뛴다 (0 으로) — Windows 강제 락이 걸린 바이트. */
    private fun readAround(p: Path, skip: Long): ByteArray {
        val out = ByteArray(Files.size(p).toInt())
        java.io.RandomAccessFile(p.toFile(), "r").use { f ->
            f.seek(0); f.readFully(out, 0, skip.toInt())
            f.seek(skip + 1); f.readFully(out, skip.toInt() + 1, out.size - skip.toInt() - 1)
        }
        return out
    }

    @Test
    fun `빈 -shm 의 첫 확장 - 우리가 DMS 를 쥔 채여도 된다 (Windows 강제 락 바이트를 쓰지 않는다)`() {
        // 첫 writer 가 빈 -shm 을 늘릴 때 모든 연결 프로세스가 DMS(128) 를 shared 로 쥐고 있다. 0 덧붙이기는 그 바이트를 덮어
        // Windows 에서 거부된다 (os_win 은 SetEndOfFile 로 늘린다). 빈 파일을 늘리는 쪽은 WAL 쓰기 락을 쥔 writer 뿐이라 경합 없음.
        val h = HostFiles.open(shm)
        try {
            assertEquals(0, HostFiles.dmsAttach(h))
            assertEquals(0L, Files.size(shm))
            assertEquals(0, HostFiles.extendShm(h, 65536))
            assertEquals(65536L, Files.size(shm))
            assertEquals("ok", Probe().cmd("dms"))   // 다른 프로세스도 그대로 붙는다 (자르지 않음)
            assertEquals(65536L, Files.size(shm))
        } finally { HostFiles.dmsDetach(h); HostFiles.close(h) }
    }

    @Test
    fun `fileKey 없는 FS 에서도 shared 사이드카는 정체성을 확인한다 (지워진 옛 파일을 잠그지 않게)`() {
        val noFileKey = java.nio.file.Files.readAttributes(dir, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey() == null
        org.junit.jupiter.api.Assumptions.assumeTrue(noFileKey, "fileKey 가 있는 FS (POSIX) — 그쪽은 stat 재검증")
        DbOwnerLock.acquire(dir, "a.db", shared = true).use { assertTrue(it.identityChecked) }
        DbOwnerLock.acquire(dir, "b.db").use { assertTrue(it.identityChecked) }
    }

    @Test
    fun `-shm 매핑은 이 JVM 에서 즉시 풀린다 (§39 - 22+ Arena, 21 invokeCleaner) 그리고 풀린 뒤 자를 수 있다`() {
        assertTrue(ShmMapping.immediateRelease(), "java ${Runtime.version()}")
        val h = HostFiles.open(shm)
        try {
            assertEquals(0, HostFiles.dmsAttach(h))
            HostFiles.extendShm(h, 32768)
            val m = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor().use { HostFiles.mapBuffer(h, 0, 32768, it) }
            m.buffer().putInt(200, 42)
            assertTrue(m.release())
            assertTrue(m.release())   // 멱등
            java.io.RandomAccessFile(shm.toFile(), "rw").use { it.channel.truncate(0) }   // Windows: 매핑이 남았으면 실패
            assertEquals(0L, Files.size(shm))
        } finally { HostFiles.dmsDetach(h); HostFiles.close(h) }
    }

    @Test
    fun `DMS 초기화 - 자르기 대신 0 채우기 대체 경로도 처음 상태가 된다 (§39)`() {
        Files.write(shm, ByteArray(70000) { 7 })
        HostFiles.forceZeroFillForTest = true
        val h = HostFiles.open(shm)
        try {
            assertEquals(0, HostFiles.dmsAttach(h))
            assertEquals(70000L, Files.size(shm))   // 자르지 않았다
            assertTrue(readAround(shm, HostFiles.SHM_DMS).all { it == 0.toByte() })
        } finally { HostFiles.forceZeroFillForTest = false; HostFiles.dmsDetach(h); HostFiles.close(h) }
    }

    @Test
    fun `인터럽트된 스레드의 I-O 가 공유 채널을 닫지 않는다`() {
        val h = HostFiles.open(db)
        try {
            assertEquals(0, HostFiles.dbLockTo(h, 1))
            assertEquals(0, HostFiles.dbLockTo(h, 2))
            Thread.currentThread().interrupt()
            try {
                HostFiles.write(h, ByteBuffer.wrap(ByteArray(4096) { 1 }), 0)
                val b = ByteBuffer.allocate(4096)
                HostFiles.read(h, b, 0)
                HostFiles.size(h); HostFiles.sync(h, false); HostFiles.truncate(h, 4096)
            } finally { Thread.interrupted() }
            assertEquals("busy", Probe().let { it.cmd("shared"); it.cmd("reserved") })   // 우리 RESERVED 가 그대로
        } finally { HostFiles.dbUnlockTo(h, 0); HostFiles.close(h) }
    }

    @Test
    fun `같은 JVM 의 두 번째 사이드카 acquire 가 첫 락을 풀지 않는다`() {
        val a = DbOwnerLock.acquire(dir, "a.db")
        try {
            kotlin.test.assertFailsWith<IllegalStateException> { DbOwnerLock.acquire(dir, "a.db") }
            val c = Probe(dir.resolve("a.db.jvmlock"))
            assertEquals("busy", c.cmd("rawx 0 ${Long.MAX_VALUE}"))
        } finally { a.close() }
    }

    @Test
    fun `shared 사이드카는 잠깐의 exclusive (마지막 shared 의 삭제) 를 기다린다`() {
        Files.createFile(dir.resolve("a.db.jvmlock"))
        val c = Probe(dir.resolve("a.db.jvmlock"))
        assertEquals("ok", c.cmd("holdx 0 ${Long.MAX_VALUE} 100"))
        DbOwnerLock.acquire(dir, "a.db", shared = true).close()
    }

    @Test
    fun `별칭 경로(심볼릭 링크 디렉터리)의 두 번째 acquire 도 첫 락을 풀지 않는다`() {
        val alias = Files.createSymbolicLink(Files.createTempDirectory("hostfiles-alias").resolve("d"), dir)
        val a = DbOwnerLock.acquire(dir, "a.db")
        try {
            kotlin.test.assertFailsWith<IllegalStateException> { DbOwnerLock.acquire(alias, "a.db") }
            assertEquals("busy", Probe(dir.resolve("a.db.jvmlock")).cmd("rawx 0 ${Long.MAX_VALUE}"))
        } finally { a.close() }
    }

    @Test
    fun `인터럽트된 스레드의 shared acquire 는 기다림을 마치고 인터럽트 플래그를 남긴다`() {
        Files.createFile(dir.resolve("a.db.jvmlock"))
        val c = Probe(dir.resolve("a.db.jvmlock"))
        assertEquals("ok", c.cmd("holdx 0 ${Long.MAX_VALUE} 100"))
        Thread.currentThread().interrupt()
        try {
            DbOwnerLock.acquire(dir, "a.db", shared = true).close()
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }
}

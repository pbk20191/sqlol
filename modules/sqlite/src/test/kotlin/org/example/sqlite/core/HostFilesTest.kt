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

    inner class Probe {
        private val p = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", System.getProperty("java.class.path"), "org.example.sqlite.core.LockProbeKt", db.toString(), shm.toString(),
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
}

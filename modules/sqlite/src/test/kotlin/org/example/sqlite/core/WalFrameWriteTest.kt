package org.example.sqlite.core

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** §58 WAL 프레임 쓰기 합치기 — 페이지를 들고 있다가 앞의 헤더와 한 번에, 그 밖의 동작 앞에선 먼저 쓴다. */
class WalFrameWriteTest {
    private val dir: Path = Files.createTempDirectory("walframe")

    private fun bytes(n: Int, v: Int) = ByteArray(n) { (v + it).toByte() }
    private fun write(h: HostFiles.Handle, a: ByteArray, pos: Long) = HostFiles.write(h, ByteBuffer.wrap(a), pos)
    private fun read(h: HostFiles.Handle, n: Int, pos: Long): ByteArray {
        val b = ByteBuffer.allocate(n); HostFiles.read(h, b, pos); return b.array()
    }
    private fun onDisk(p: Path, pos: Int, n: Int) = Files.readAllBytes(p).copyOfRange(pos, pos + n)

    @Test
    fun `페이지 다음 헤더 - 한 번에 쓴다`() {
        val p = dir.resolve("a.db-wal"); val h = HostFiles.open(p)
        try {
            val page = bytes(4096, 1); val hdr = bytes(24, 7)
            write(h, page, 32 + 24)
            assertEquals(0L, Files.size(p), "헤더가 오기 전엔 들고 있다")
            write(h, hdr, 32)
            assertEquals(32L + 24 + 4096, Files.size(p))
            assertContentEquals(hdr, onDisk(p, 32, 24))
            assertContentEquals(page, onDisk(p, 56, 4096))
        } finally { HostFiles.close(h) }
    }

    @Test
    fun `들고 있는 동안 읽기·크기·sync·다른 쓰기는 먼저 쓴다`() {
        val p = dir.resolve("b.db-wal"); val h = HostFiles.open(p)
        try {
            val page = bytes(4096, 3)
            write(h, page, 1000)
            assertContentEquals(page, read(h, 4096, 1000), "읽기 전에 쓴다")

            write(h, bytes(4096, 4), 6000)
            assertEquals(6000L + 4096, HostFiles.size(h), "크기 전에 쓴다")

            write(h, bytes(4096, 5), 20000)
            HostFiles.sync(h, false)
            assertEquals(20000L + 4096, Files.size(p), "sync 전에 쓴다")

            // 헤더 자리가 아닌 쓰기: 들고 있던 것 먼저, 순서대로
            write(h, bytes(4096, 6), 30000)
            write(h, bytes(24, 9), 50000)
            assertContentEquals(bytes(4096, 6), onDisk(p, 30000, 4096))
            assertContentEquals(bytes(24, 9), onDisk(p, 50000, 24))

            // 같은 자리를 다시 쓰면 나중 것이 남는다
            write(h, bytes(4096, 10), 60000)
            write(h, bytes(4096, 11), 60000)
            HostFiles.truncate(h, 60000L + 4096)
            assertContentEquals(bytes(4096, 11), onDisk(p, 60000, 4096))
        } finally { HostFiles.close(h) }
    }

    @Test
    fun `닫을 때 들고 있던 것을 쓴다`() {
        val p = dir.resolve("c.db-wal"); val h = HostFiles.open(p)
        write(h, bytes(4096, 2), 100)
        HostFiles.close(h)
        assertContentEquals(bytes(4096, 2), onDisk(p, 100, 4096))
    }

    @Test
    fun `WAL 이 아닌 파일은 들고 있지 않는다`() {
        val p = dir.resolve("d.db"); val h = HostFiles.open(p)
        try {
            write(h, bytes(4096, 1), 0)
            assertEquals(4096L, Files.size(p))
        } finally { HostFiles.close(h) }
    }
}

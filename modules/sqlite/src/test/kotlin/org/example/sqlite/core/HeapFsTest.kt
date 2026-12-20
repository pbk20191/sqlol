package org.example.sqlite.core

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.NonReadableChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.DELETE_ON_CLOSE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** §40 HeapFileSystem — endive WASI 가 쓰는 범위의 계약 (jimfs 대체). */
class HeapFsTest {
    private val fs = HeapFileSystem.create()
    private val tmp = fs.getPath("/tmp").also { Files.createDirectories(it) }
    private val B = HeapFileSystem.BLOCK

    private fun FileChannel.readAll(pos: Long, n: Int): ByteArray {
        val b = ByteBuffer.allocate(n)
        while (b.hasRemaining()) if (read(b, pos + b.position()) < 0) break
        return b.array().copyOf(b.position())
    }

    @Test
    fun `블록 경계를 걸친 쓰기·읽기 - 무작위 대조`() {
        val ref = ByteArray(5 * B + 123)
        FileChannel.open(tmp.resolve("a"), CREATE, READ, WRITE).use { ch ->
            val rnd = Random(1)
            repeat(400) {
                val pos = rnd.nextInt(ref.size - 1)
                val len = rnd.nextInt(1, minOf(3 * B, ref.size - pos) + 1)
                val d = rnd.nextBytes(len)
                assertEquals(len, ch.write(ByteBuffer.wrap(d), pos.toLong()))
                d.copyInto(ref, pos)
            }
            val size = ch.size().toInt()
            assertContentEquals(ref.copyOf(size), ch.readAll(0, size))
            ch.position(B - 7L)
            val part = ByteBuffer.allocate(20)
            assertEquals(20, ch.read(part))
            assertContentEquals(ref.copyOfRange(B - 7, B + 13), part.array())
            assertEquals(B + 13L, ch.position())
        }
    }

    @Test
    fun `구멍은 0 으로 읽히고 끝 너머는 -1`() {
        FileChannel.open(tmp.resolve("s"), CREATE, READ, WRITE).use { ch ->
            ch.write(ByteBuffer.wrap(byteArrayOf(9)), 3L * B + 5)
            assertEquals(3L * B + 6, ch.size())
            assertTrue(ch.readAll(0, 3 * B + 5).all { it == 0.toByte() })
            assertEquals(-1, ch.read(ByteBuffer.allocate(1), ch.size()))
            assertEquals(0, ch.read(ByteBuffer.allocate(0), 0))
        }
    }

    @Test
    fun `절단 후 다시 늘리면 잘린 꼬리는 0`() {
        FileChannel.open(tmp.resolve("t"), CREATE, READ, WRITE).use { ch ->
            ch.write(ByteBuffer.wrap(ByteArray(2 * B + 100) { 7 }), 0)
            ch.position(2L * B + 50)
            ch.truncate(B + 10L)
            assertEquals(B + 10L, ch.size())
            assertEquals(B + 10L, ch.position())          // 위치도 당겨진다
            ch.truncate(5L * B)                            // 늘리기는 무시 (FileChannel 계약)
            assertEquals(B + 10L, ch.size())
            ch.write(ByteBuffer.wrap(byteArrayOf(1)), 2L * B + 99)
            val all = ch.readAll(0, 2 * B + 100)
            assertTrue(all.copyOfRange(0, B + 10).all { it == 7.toByte() })
            assertTrue(all.copyOfRange(B + 10, 2 * B + 99).all { it == 0.toByte() })
            assertEquals(1, all[2 * B + 99].toInt())
        }
    }

    @Test
    fun `열기 옵션 - CREATE_NEW·TRUNCATE·APPEND·없는 파일·읽기 전용`() {
        val p = tmp.resolve("o")
        assertFailsWith<NoSuchFileException> { FileChannel.open(p, READ) }
        FileChannel.open(p, CREATE_NEW, WRITE).use { it.write(ByteBuffer.wrap(byteArrayOf(1, 2, 3))) }
        assertFailsWith<FileAlreadyExistsException> { FileChannel.open(p, CREATE_NEW, WRITE) }
        FileChannel.open(p, APPEND).use { it.write(ByteBuffer.wrap(byteArrayOf(4))) }
        FileChannel.open(p, READ).use { ch ->
            assertContentEquals(byteArrayOf(1, 2, 3, 4), ch.readAll(0, 4))
            assertFailsWith<NonWritableChannelException> { ch.write(ByteBuffer.allocate(1)) }
        }
        FileChannel.open(p, WRITE).use { assertFailsWith<NonReadableChannelException> { it.read(ByteBuffer.allocate(1)) } }
        FileChannel.open(p, WRITE, TRUNCATE_EXISTING).use { assertEquals(0L, it.size()) }
    }

    @Test
    fun `지운 파일도 열린 채널로는 계속 쓰인다, DELETE_ON_CLOSE`() {
        val p = tmp.resolve("d")
        val ch = FileChannel.open(p, CREATE, READ, WRITE)
        ch.write(ByteBuffer.wrap(byteArrayOf(5)), 0)
        Files.delete(p)
        assertFalse(Files.exists(p))
        assertContentEquals(byteArrayOf(5), ch.readAll(0, 1))
        ch.close()
        FileChannel.open(p, CREATE, WRITE, DELETE_ON_CLOSE).use { assertTrue(Files.exists(p)) }
        assertFalse(Files.exists(p))
        assertEquals(0, fs.fileCount())
    }

    @Test
    fun `디렉터리 - 생성·목록·삭제·이동과 오류`() {
        val d = tmp.resolve("dir")
        Files.createDirectory(d)
        assertFailsWith<FileAlreadyExistsException> { Files.createDirectory(d) }
        Files.write(d.resolve("x"), byteArrayOf(1))
        Files.write(d.resolve("y"), byteArrayOf(2, 2))
        assertEquals(listOf("x", "y"), Files.list(d).use { s -> s.map { it.fileName.toString() }.sorted().toList() })
        assertFailsWith<DirectoryNotEmptyException> { Files.delete(d) }
        assertFailsWith<NotDirectoryException> { Files.list(d.resolve("x")).close() }
        assertFailsWith<NoSuchFileException> { Files.delete(d.resolve("z")) }
        assertFailsWith<NoSuchFileException> { Files.write(tmp.resolve("no/such"), byteArrayOf(1)) }
        Files.move(d.resolve("x"), d.resolve("z"))
        assertFailsWith<FileAlreadyExistsException> { Files.move(d.resolve("z"), d.resolve("y")) }
        Files.move(d.resolve("z"), d.resolve("y"), StandardCopyOption.REPLACE_EXISTING)
        assertContentEquals(byteArrayOf(1), Files.readAllBytes(d.resolve("y")))
        Files.copy(d.resolve("y"), tmp.resolve("copy"))
        Files.write(d.resolve("y"), byteArrayOf(3))
        assertContentEquals(byteArrayOf(1), Files.readAllBytes(tmp.resolve("copy")))   // 복사본은 독립
        Files.delete(d.resolve("y"))
        Files.delete(d)
        assertFalse(Files.exists(d))
    }

    @Test
    fun `속성 - basic 만 알리고 fileKey 는 inode 번호`() {
        assertEquals(setOf("basic"), fs.supportedFileAttributeViews())   // endive 가 unix:* 대신 basic 경로를 탄다
        val p = tmp.resolve("attr")
        Files.write(p, ByteArray(1000))
        val a = Files.readAttributes(p, BasicFileAttributes::class.java)
        assertTrue(a.isRegularFile); assertFalse(a.isDirectory); assertEquals(1000L, a.size())
        assertTrue(a.fileKey() is Long)
        assertEquals(1000L, Files.readAttributes(p, "basic:size,isDirectory")["size"])
        assertEquals(a.fileKey(), Files.readAttributes(p, "*")["fileKey"])
        assertFailsWith<UnsupportedOperationException> { Files.readAttributes(p, "unix:ino") }
        assertTrue(Files.isDirectory(tmp)); assertNull(fs.getPath("/").fileName)
    }

    @Test
    fun `경로 - resolve·relativize·normalize·realPath`() {
        val p = fs.getPath("/tmp/a/../b/./c")
        assertEquals("/tmp/b/c", p.normalize().toString())
        assertEquals("b/c", tmp.relativize(p.normalize()).toString())
        assertEquals(p.normalize(), tmp.resolve("b").resolve("c"))
        assertTrue(p.normalize().startsWith(tmp)); assertTrue(p.endsWith("c"))
        assertEquals("/tmp", fs.getPath("tmp").toRealPath().toString())
        assertFailsWith<NoSuchFileException> { fs.getPath("/nope").toRealPath() }
    }

    @Test
    fun `닫힌 FS 는 새 작업을 거부`() {
        fs.close()
        assertFalse(fs.isOpen)
        assertFailsWith<java.nio.file.ClosedFileSystemException> { Files.exists(tmp) || throw AssertionError() }
    }
}

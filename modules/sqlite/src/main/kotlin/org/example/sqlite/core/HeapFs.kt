package org.example.sqlite.core

import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.NonReadableChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.channels.ReadableByteChannel
import java.nio.channels.SeekableByteChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.AccessMode
import java.nio.file.ClosedFileSystemException
import java.nio.file.CopyOption
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.DirectoryStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileStore
import java.nio.file.FileSystem
import java.nio.file.FileSystemException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.NotLinkException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.ProviderMismatchException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileAttributeView
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.UserPrincipalLookupService
import java.nio.file.spi.FileSystemProvider
import java.util.concurrent.atomic.AtomicLong

/**
 * JVM 힙 인메모리 파일시스템 — [TempStore.JVM_HEAP] 의 WASI "/tmp" preopen (BUILD §40, jimfs+guava 대체).
 *
 * **endive WASI 가 실제로 부르는 것만** 구현한다 (WasiPreview1 바이트코드에서 확인):
 * 파일 채널 (읽기·쓰기·위치·크기·절단), 디렉터리 생성·삭제·목록·이동, basic 속성.
 *  - 속성 뷰는 `basic` 만 알린다 → endive 는 `unix:*` 대신 basic + `fileKey()`(= inode 번호 Long) 로 filestat 을 만든다.
 *  - 심볼릭·하드 링크 없음 (`UnsupportedOperationException` / `NotLinkException` — endive 가 errno 로 바꾼다).
 *  - 오류는 전부 endive 가 잡는 표준 예외 (NoSuchFile·FileAlreadyExists·DirectoryNotEmpty·NotDirectory·NonReadable/NonWritable…)
 *    — wasm 을 관통하면 SQLite 뮤텍스가 고아가 되므로 (§jimfs unix 뷰 NPE 교훈) 다른 예외를 내지 않는다.
 *
 * 파일 내용 = 64 KiB `byte[]` 블록의 배열 (구멍은 null = 0 으로 읽힘). 접근은 전부 벌크 복사라 정렬·원자성이 필요 없다.
 * 지워진 파일은 열린 채널이 닫히면 GC 대상. 파일 동시성 = 파일마다 모니터, 디렉터리 트리 = FS 하나의 모니터.
 */
internal class HeapFileSystem private constructor() : FileSystem() {
    private val provider = Provider(this)
    private val lock = Any()
    private val inodes = AtomicLong(1)
    private var root: Dir? = Dir(inodes.getAndIncrement())

    companion object {
        const val SCHEME = "sqlol-heap"
        const val BLOCK = 64 * 1024
        private val ZEROS = ByteArray(BLOCK)

        fun create(): HeapFileSystem = HeapFileSystem()
    }

    // ---- FileSystem ----
    override fun provider(): FileSystemProvider = provider
    override fun close() = synchronized(lock) { root = null }
    override fun isOpen(): Boolean = synchronized(lock) { root != null }
    override fun isReadOnly() = false
    override fun getSeparator() = "/"
    override fun getRootDirectories(): Iterable<Path> = listOf(HeapPath(this, true, emptyList()))
    override fun getFileStores(): Iterable<FileStore> = emptyList()
    override fun supportedFileAttributeViews(): Set<String> = setOf("basic")
    override fun getPath(first: String, vararg more: String): Path {
        val all = (sequenceOf(first) + more.asSequence()).filter { it.isNotEmpty() }.joinToString("/")
        return HeapPath(this, all.startsWith("/"), all.split('/').filter { it.isNotEmpty() })
    }
    override fun getPathMatcher(syntaxAndPattern: String): PathMatcher = throw UnsupportedOperationException()
    override fun getUserPrincipalLookupService(): UserPrincipalLookupService = throw UnsupportedOperationException()
    override fun newWatchService(): WatchService = throw UnsupportedOperationException()

    /** 열린 파일 수 (진단·테스트). */
    internal fun fileCount(): Int = synchronized(lock) {
        fun count(d: Dir): Int = d.entries.values.sumOf { if (it is Dir) count(it) else 1 }
        root?.let(::count) ?: 0
    }

    // ---- 노드 ----
    private sealed class Node(val ino: Long) {
        val created = System.currentTimeMillis()
        @Volatile var modified = created
        @Volatile var accessed = created
    }

    private class Dir(ino: Long) : Node(ino) {
        val entries = LinkedHashMap<String, Node>()
    }

    private class FileNode(ino: Long) : Node(ino) {
        private var blocks = arrayOfNulls<ByteArray>(0)
        private var size = 0L

        @Synchronized fun size(): Long = size

        @Synchronized fun read(dst: ByteBuffer, pos: Long): Int {
            if (!dst.hasRemaining()) return 0
            if (pos >= size) return -1
            val n = minOf(dst.remaining().toLong(), size - pos).toInt()
            var p = pos
            var left = n
            while (left > 0) {
                val bi = (p ushr 16).toInt()
                val off = (p and 0xFFFF).toInt()
                val c = minOf(left, BLOCK - off)
                val b = if (bi < blocks.size) blocks[bi] else null
                dst.put(b ?: ZEROS, if (b == null) 0 else off, c)
                p += c; left -= c
            }
            accessed = System.currentTimeMillis()
            return n
        }

        @Synchronized fun write(src: ByteBuffer, pos: Long): Int {
            val n = src.remaining()
            if (n == 0) return 0
            val end = pos + n
            val need = ((end - 1) ushr 16).toInt() + 1
            if (need > blocks.size) blocks = blocks.copyOf(maxOf(need, blocks.size * 2))
            var p = pos
            var left = n
            while (left > 0) {
                val bi = (p ushr 16).toInt()
                val off = (p and 0xFFFF).toInt()
                val c = minOf(left, BLOCK - off)
                val b = blocks[bi] ?: ByteArray(BLOCK).also { blocks[bi] = it }
                src.get(b, off, c)
                p += c; left -= c
            }
            if (end > size) size = end
            modified = System.currentTimeMillis()
            return n
        }

        /** 줄이기만 (FileChannel.truncate 계약). 남는 마지막 블록의 꼬리를 0 으로 — 나중에 늘어나면 0 으로 읽혀야 한다. */
        @Synchronized fun truncate(newSize: Long) {
            if (newSize >= size) return
            val keep = ((newSize + BLOCK - 1) ushr 16).toInt()
            for (i in keep until blocks.size) blocks[i] = null
            val tail = (newSize and 0xFFFF).toInt()
            if (tail != 0) blocks[keep - 1]?.fill(0, tail, BLOCK)
            if (blocks.size > keep * 2 + 4) blocks = blocks.copyOf(keep)
            size = newSize
            modified = System.currentTimeMillis()
        }

        @Synchronized fun copy(ino: Long): FileNode = FileNode(ino).also { c ->
            c.blocks = Array(blocks.size) { blocks[it]?.clone() }
            c.size = size
        }
    }

    // ---- 트리 (lock 아래) ----
    private fun rootOrThrow(): Dir = root ?: throw ClosedFileSystemException()

    private fun names(p: Path): List<String> {
        val hp = p as? HeapPath ?: throw ProviderMismatchException()
        if (hp.fs !== this) throw ProviderMismatchException()
        return (hp.toAbsolutePath().normalize() as HeapPath).names
    }

    private fun lookup(names: List<String>): Node? {
        var n: Node = rootOrThrow()
        for (s in names) n = (n as? Dir)?.entries?.get(s) ?: return null
        return n
    }

    private fun parentDir(p: Path, names: List<String>): Dir =
        when (val d = lookup(names.dropLast(1))) {
            is Dir -> d
            null -> throw NoSuchFileException(p.toString())
            else -> throw NotDirectoryException(p.toString())
        }

    private fun existing(p: Path): Node = synchronized(lock) { lookup(names(p)) ?: throw NoSuchFileException(p.toString()) }

    private class Attrs(private val n: Node, private val size: Long) : BasicFileAttributes {
        override fun lastModifiedTime(): FileTime = FileTime.fromMillis(n.modified)
        override fun lastAccessTime(): FileTime = FileTime.fromMillis(n.accessed)
        override fun creationTime(): FileTime = FileTime.fromMillis(n.created)
        override fun isRegularFile() = n is FileNode
        override fun isDirectory() = n is Dir
        override fun isSymbolicLink() = false
        override fun isOther() = false
        override fun size() = size
        override fun fileKey(): Any = n.ino
    }

    private fun attrs(n: Node) = Attrs(n, if (n is FileNode) n.size() else 0L)

    // ---- 채널 ----
    private inner class Channel(
        private val f: FileNode,
        private val readable: Boolean,
        private val writable: Boolean,
        private val append: Boolean,
        private val deleteOnClose: Path?,
    ) : FileChannel() {
        private var pos = 0L

        private fun open() { if (!isOpen) throw ClosedChannelException() }
        private fun r() { open(); if (!readable) throw NonReadableChannelException() }
        private fun w() { open(); if (!writable) throw NonWritableChannelException() }

        override fun read(dst: ByteBuffer): Int { r(); synchronized(this) { return f.read(dst, pos).also { if (it > 0) pos += it } } }
        override fun read(dsts: Array<out ByteBuffer>, offset: Int, length: Int): Long {
            r()
            synchronized(this) {
                var total = 0L
                for (i in offset until offset + length) {
                    val n = f.read(dsts[i], pos)
                    if (n < 0) return if (total == 0L) -1 else total
                    pos += n; total += n
                    if (dsts[i].hasRemaining()) break
                }
                return total
            }
        }
        override fun write(src: ByteBuffer): Int {
            w()
            synchronized(this) {
                if (append) pos = f.size()
                return f.write(src, pos).also { pos += it }
            }
        }
        override fun write(srcs: Array<out ByteBuffer>, offset: Int, length: Int): Long {
            var total = 0L
            for (i in offset until offset + length) total += write(srcs[i])
            return total
        }
        override fun position(): Long { open(); synchronized(this) { return pos } }
        override fun position(newPosition: Long): FileChannel {
            open(); require(newPosition >= 0) { "negative position" }
            synchronized(this) { pos = newPosition }
            return this
        }
        override fun size(): Long { open(); return f.size() }
        override fun truncate(size: Long): FileChannel {
            w(); require(size >= 0) { "negative size" }
            f.truncate(size)
            synchronized(this) { if (pos > size) pos = size }
            return this
        }
        override fun force(metaData: Boolean) = open()
        override fun read(dst: ByteBuffer, position: Long): Int { r(); require(position >= 0); return f.read(dst, position) }
        override fun write(src: ByteBuffer, position: Long): Int { w(); require(position >= 0); return f.write(src, position) }
        override fun transferTo(position: Long, count: Long, target: WritableByteChannel): Long {
            r()
            val buf = ByteBuffer.allocate(minOf(count, BLOCK.toLong()).toInt().coerceAtLeast(1))
            var done = 0L
            while (done < count) {
                buf.clear().limit(minOf(buf.capacity().toLong(), count - done).toInt())
                val n = f.read(buf, position + done)
                if (n <= 0) break
                buf.flip()
                while (buf.hasRemaining()) target.write(buf)
                done += n
            }
            return done
        }
        override fun transferFrom(src: ReadableByteChannel, position: Long, count: Long): Long {
            w()
            val buf = ByteBuffer.allocate(minOf(count, BLOCK.toLong()).toInt().coerceAtLeast(1))
            var done = 0L
            while (done < count) {
                buf.clear().limit(minOf(buf.capacity().toLong(), count - done).toInt())
                val n = src.read(buf)
                if (n <= 0) break
                buf.flip()
                f.write(buf, position + done)
                done += n
            }
            return done
        }
        override fun map(mode: MapMode, position: Long, size: Long) = throw UnsupportedOperationException("heap file")
        override fun lock(position: Long, size: Long, shared: Boolean): FileLock { open(); return HeapLock(this, position, size, shared) }
        override fun tryLock(position: Long, size: Long, shared: Boolean): FileLock { open(); return HeapLock(this, position, size, shared) }
        override fun implCloseChannel() {
            deleteOnClose?.let { p -> synchronized(lock) { if (root != null) removeIfSame(p, f) } }
        }
    }

    /** 임시 파일은 한 연결 전용 — 프로세스 간 락이 의미 없다 (토큰만). */
    private class HeapLock(ch: FileChannel, pos: Long, size: Long, shared: Boolean) : FileLock(ch, pos, size, shared) {
        @Volatile private var valid = true
        override fun isValid() = valid && channel().isOpen
        override fun release() { valid = false }
    }

    private fun removeIfSame(p: Path, n: Node) {
        val names = names(p)
        val d = lookup(names.dropLast(1)) as? Dir ?: return
        if (d.entries[names.last()] === n) d.entries.remove(names.last())
    }

    // ---- provider ----
    private class Provider(private val fs: HeapFileSystem) : FileSystemProvider() {
        override fun getScheme() = SCHEME
        override fun newFileSystem(uri: URI, env: Map<String, *>): FileSystem = throw UnsupportedOperationException()
        override fun getFileSystem(uri: URI): FileSystem = throw UnsupportedOperationException()
        override fun getPath(uri: URI): Path = throw UnsupportedOperationException()

        override fun newByteChannel(path: Path, options: Set<OpenOption>, vararg attrs: FileAttribute<*>): SeekableByteChannel =
            newFileChannel(path, options, *attrs)

        override fun newFileChannel(path: Path, options: Set<OpenOption>, vararg attrs: FileAttribute<*>): FileChannel {
            val append = StandardOpenOption.APPEND in options
            val write = StandardOpenOption.WRITE in options || append
            val read = StandardOpenOption.READ in options || !write
            synchronized(fs.lock) {
                val names = fs.names(path)
                if (names.isEmpty()) throw FileSystemException(path.toString(), null, "Is a directory")
                val dir = fs.parentDir(path, names)
                val name = names.last()
                val f = when (val n = dir.entries[name]) {
                    null -> {
                        if (!write || (StandardOpenOption.CREATE !in options && StandardOpenOption.CREATE_NEW !in options))
                            throw NoSuchFileException(path.toString())
                        FileNode(fs.inodes.getAndIncrement()).also { dir.entries[name] = it; dir.modified = it.created }
                    }
                    is Dir -> throw FileSystemException(path.toString(), null, "Is a directory")
                    is FileNode -> {
                        if (write && StandardOpenOption.CREATE_NEW in options) throw FileAlreadyExistsException(path.toString())
                        n
                    }
                }
                if (write && !append && StandardOpenOption.TRUNCATE_EXISTING in options) f.truncate(0)
                val doc = if (StandardOpenOption.DELETE_ON_CLOSE in options) path else null
                return fs.Channel(f, read, write, append, doc)
            }
        }

        override fun newDirectoryStream(dir: Path, filter: DirectoryStream.Filter<in Path>): DirectoryStream<Path> {
            val children = synchronized(fs.lock) {
                val d = fs.lookup(fs.names(dir)) ?: throw NoSuchFileException(dir.toString())
                if (d !is Dir) throw NotDirectoryException(dir.toString())
                d.entries.keys.map { dir.resolve(it) }
            }.filter { filter.accept(it) }
            return object : DirectoryStream<Path> {
                private var taken = false
                override fun iterator(): MutableIterator<Path> {
                    check(!taken) { "iterator already obtained" }
                    taken = true
                    return children.toMutableList().iterator()
                }
                override fun close() {}
            }
        }

        override fun createDirectory(dir: Path, vararg attrs: FileAttribute<*>) = synchronized(fs.lock) {
            val names = fs.names(dir)
            if (names.isEmpty()) throw FileAlreadyExistsException(dir.toString())
            val parent = fs.parentDir(dir, names)
            if (names.last() in parent.entries) throw FileAlreadyExistsException(dir.toString())
            parent.entries[names.last()] = Dir(fs.inodes.getAndIncrement())
            parent.modified = System.currentTimeMillis()
        }

        override fun delete(path: Path) = synchronized(fs.lock) {
            val names = fs.names(path)
            if (names.isEmpty()) throw FileSystemException(path.toString(), null, "cannot delete root")
            val parent = fs.parentDir(path, names)
            val n = parent.entries[names.last()] ?: throw NoSuchFileException(path.toString())
            if (n is Dir && n.entries.isNotEmpty()) throw DirectoryNotEmptyException(path.toString())
            parent.entries.remove(names.last())
            parent.modified = System.currentTimeMillis()
        }

        override fun copy(source: Path, target: Path, vararg options: CopyOption) = transfer(source, target, options, move = false)
        override fun move(source: Path, target: Path, vararg options: CopyOption) = transfer(source, target, options, move = true)

        private fun transfer(source: Path, target: Path, options: Array<out CopyOption>, move: Boolean) = synchronized(fs.lock) {
            val sn = fs.names(source)
            val tn = fs.names(target)
            val sp = fs.parentDir(source, sn.ifEmpty { throw FileSystemException(source.toString(), null, "root") })
            val src = sp.entries[sn.last()] ?: throw NoSuchFileException(source.toString())
            if (sn == tn) return@synchronized
            if (tn.isEmpty()) throw FileAlreadyExistsException(target.toString())
            if (move && src is Dir && tn.size > sn.size && tn.subList(0, sn.size) == sn)
                throw FileSystemException(source.toString(), target.toString(), "cannot move a directory into itself")
            val tp = fs.parentDir(target, tn)
            val existing = tp.entries[tn.last()]
            if (existing != null) {
                if (StandardCopyOption.REPLACE_EXISTING !in options) throw FileAlreadyExistsException(target.toString())
                if (existing is Dir && existing.entries.isNotEmpty()) throw DirectoryNotEmptyException(target.toString())
            }
            val placed = when {
                move -> src.also { sp.entries.remove(sn.last()) }
                src is FileNode -> src.copy(fs.inodes.getAndIncrement())
                else -> Dir(fs.inodes.getAndIncrement())
            }
            tp.entries[tn.last()] = placed
            val now = System.currentTimeMillis()
            sp.modified = now; tp.modified = now
        }

        override fun isSameFile(path: Path, path2: Path): Boolean = path == path2 || fs.existing(path) === fs.existing(path2)
        override fun isHidden(path: Path) = false
        override fun getFileStore(path: Path): FileStore = throw UnsupportedOperationException()
        override fun checkAccess(path: Path, vararg modes: AccessMode) { fs.existing(path) }

        @Suppress("UNCHECKED_CAST")
        override fun <V : FileAttributeView> getFileAttributeView(path: Path, type: Class<V>, vararg options: LinkOption): V? {
            if (type != BasicFileAttributeView::class.java) return null
            return object : BasicFileAttributeView {
                override fun name() = "basic"
                override fun readAttributes(): BasicFileAttributes = fs.attrs(fs.existing(path))
                override fun setTimes(lastModifiedTime: FileTime?, lastAccessTime: FileTime?, createTime: FileTime?) {
                    val n = fs.existing(path)
                    lastModifiedTime?.let { n.modified = it.toMillis() }
                    lastAccessTime?.let { n.accessed = it.toMillis() }
                }
            } as V
        }

        @Suppress("UNCHECKED_CAST")
        override fun <A : BasicFileAttributes> readAttributes(path: Path, type: Class<A>, vararg options: LinkOption): A {
            if (!type.isAssignableFrom(Attrs::class.java)) throw UnsupportedOperationException("attributes: $type")
            return fs.attrs(fs.existing(path)) as A
        }

        override fun readAttributes(path: Path, attributes: String, vararg options: LinkOption): Map<String, Any> {
            val colon = attributes.indexOf(':')
            val view = if (colon < 0) "basic" else attributes.substring(0, colon)
            if (view != "basic") throw UnsupportedOperationException("view: $view")
            val a = fs.attrs(fs.existing(path))
            val all = linkedMapOf<String, Any>(
                "lastModifiedTime" to a.lastModifiedTime(), "lastAccessTime" to a.lastAccessTime(), "creationTime" to a.creationTime(),
                "size" to a.size(), "isRegularFile" to a.isRegularFile, "isDirectory" to a.isDirectory,
                "isSymbolicLink" to false, "isOther" to false, "fileKey" to a.fileKey(),
            )
            val want = attributes.substring(colon + 1).split(',')
            if ("*" in want) return all
            return want.associateWith { all[it] ?: throw IllegalArgumentException("'$it' not recognized") }
        }

        override fun setAttribute(path: Path, attribute: String, value: Any?, vararg options: LinkOption) {
            val view = getFileAttributeView(path, BasicFileAttributeView::class.java)!!
            when (attribute.removePrefix("basic:")) {
                "lastModifiedTime" -> view.setTimes(value as FileTime, null, null)
                "lastAccessTime" -> view.setTimes(null, value as FileTime, null)
                "creationTime" -> {}
                else -> throw UnsupportedOperationException("attribute: $attribute")
            }
        }

        override fun readSymbolicLink(link: Path): Path { fs.existing(link); throw NotLinkException(link.toString()) }
        override fun createSymbolicLink(link: Path, target: Path, vararg attrs: FileAttribute<*>) = throw UnsupportedOperationException("symlink")
        override fun createLink(link: Path, existing: Path) = throw UnsupportedOperationException("hard link")
    }
}

/** [HeapFileSystem] 의 경로 — "/" 구분, 현재 디렉터리 = 루트. */
internal class HeapPath(internal val fs: FileSystem, private val absolute: Boolean, internal val names: List<String>) : Path {
    override fun getFileSystem() = fs
    override fun isAbsolute() = absolute
    override fun getRoot(): Path? = if (absolute) HeapPath(fs, true, emptyList()) else null
    override fun getFileName(): Path? = names.lastOrNull()?.let { HeapPath(fs, false, listOf(it)) }
    override fun getParent(): Path? = when {
        names.isEmpty() -> null
        names.size == 1 -> getRoot()
        else -> HeapPath(fs, absolute, names.dropLast(1))
    }
    override fun getNameCount() = names.size
    override fun getName(index: Int): Path = HeapPath(fs, false, listOf(names[index]))
    override fun subpath(beginIndex: Int, endIndex: Int): Path = HeapPath(fs, false, names.subList(beginIndex, endIndex).toList())

    private fun other(p: Path): HeapPath = (p as? HeapPath)?.takeIf { it.fs === fs } ?: throw ProviderMismatchException()

    override fun startsWith(other: Path): Boolean {
        val o = (other as? HeapPath)?.takeIf { it.fs === fs } ?: return false
        return o.absolute == absolute && o.names.size <= names.size && names.subList(0, o.names.size) == o.names
    }
    override fun endsWith(other: Path): Boolean {
        val o = (other as? HeapPath)?.takeIf { it.fs === fs } ?: return false
        if (o.absolute) return this == o
        return o.names.size <= names.size && names.subList(names.size - o.names.size, names.size) == o.names
    }
    override fun normalize(): Path {
        val out = ArrayList<String>()
        for (s in names) when {
            s == "." -> {}
            s == ".." && out.isNotEmpty() && out.last() != ".." -> out.removeAt(out.size - 1)
            s == ".." && absolute -> {}
            else -> out.add(s)
        }
        return HeapPath(fs, absolute, out)
    }
    override fun resolve(other: Path): Path {
        val o = other(other)
        return if (o.absolute) o else if (o.names.isEmpty()) this else HeapPath(fs, absolute, names + o.names)
    }
    override fun resolve(other: String): Path = resolve(fs.getPath(other))
    override fun relativize(other: Path): Path {
        val o = other(other)
        require(o.absolute == absolute) { "relativize: one path is absolute and the other is not" }
        var i = 0
        while (i < names.size && i < o.names.size && names[i] == o.names[i]) i++
        return HeapPath(fs, false, List(names.size - i) { ".." } + o.names.subList(i, o.names.size))
    }
    override fun toUri(): URI = URI(HeapFileSystem.SCHEME, null, toAbsolutePath().toString(), null)
    override fun toAbsolutePath(): Path = if (absolute) this else HeapPath(fs, true, names)
    override fun toRealPath(vararg options: LinkOption): Path {
        val p = toAbsolutePath().normalize()
        fs.provider().checkAccess(p)
        return p
    }
    override fun register(watcher: WatchService, events: Array<out WatchEvent.Kind<*>>, vararg modifiers: WatchEvent.Modifier): WatchKey =
        throw UnsupportedOperationException()
    override fun compareTo(other: Path): Int = toString().compareTo(other.toString())
    override fun equals(other: Any?) = other is HeapPath && other.fs === fs && other.absolute == absolute && other.names == names
    override fun hashCode() = names.hashCode() * 31 + if (absolute) 1 else 0
    override fun toString() = (if (absolute) "/" else "") + names.joinToString("/")
}

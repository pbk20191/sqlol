package org.example.sqlite.core

import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * §32 프로세스 간 락 테스트용 자식 JVM — `LockProbeKt <db> <shm>`. stdin 한 줄 = 명령, stdout 한 줄 = 결과 (`ok`/`busy`/`rc N`).
 * 명령: shared|reserved|pending|exclusive|unlock N|rawx START LEN|holdx START LEN MS|shm S x|shm S s|shmun S|dms|close
 * `rawx` 는 자기 채널을 따로 열었다 닫는다 — POSIX close 가 이 프로세스의 락을 전부 풀므로 HostFiles 락을 쥐지 않은 자식에서만.
 */
fun main(args: Array<String>) {
    val db = HostFiles.open(Path.of(args[0]))
    val shm = HostFiles.open(Path.of(args[1]))
    fun rc(r: Int) = when (r) { 0 -> "ok"; 5 -> "busy"; else -> "rc $r" }
    println("ready")
    while (true) {
        val line = readLine() ?: break
        val w = line.trim().split(' ')
        val out = when (w[0]) {
            "shared" -> rc(HostFiles.dbLockTo(db, 1))
            "reserved" -> rc(HostFiles.dbLockTo(db, 2))
            "pending" -> rc(HostFiles.dbLockTo(db, 3))
            "exclusive" -> rc(HostFiles.dbLockTo(db, 4))
            "unlock" -> rc(HostFiles.dbUnlockTo(db, w[1].toInt()))
            "rawx" -> FileChannel.open(Path.of(args[0]), StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
                val l = ch.tryLock(w[1].toLong(), w[2].toLong(), false)
                if (l == null) "busy" else { l.release(); "ok" }
            }
            "holdx" -> {   // 자기 채널로 exclusive 를 MS 동안 쥐었다 놓는다 (ok = 잡음, 응답 후 백그라운드에서 놓음)
                val ch = FileChannel.open(Path.of(args[0]), StandardOpenOption.READ, StandardOpenOption.WRITE)
                val l = ch.tryLock(w[1].toLong(), w[2].toLong(), false)
                if (l == null) { ch.close(); "busy" } else {
                    Thread { Thread.sleep(w[3].toLong()); l.release(); ch.close() }.start(); "ok"
                }
            }
            "shm" -> rc(HostFiles.shmLock(shm, w[1].toInt(), w[2] == "x"))
            "shmun" -> { HostFiles.shmUnlock(shm, w[1].toInt()); "ok" }
            "dms" -> rc(HostFiles.dmsAttach(shm))
            "close" -> break
            else -> "unknown"
        }
        println(out)
        System.out.flush()
    }
}

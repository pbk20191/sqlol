package org.example.sqlite.core

import java.nio.file.Path

/**
 * §32 통합 테스트용 자식 JVM — `SqlolChildKt <dir> <file> <native|default> <cmd...>`.
 * 명령: `open` (연결 하나 열고 "opened"), `insert N` (행 N 개를 하나씩 커밋, 커밋마다 "C <i>"), `hold` (stdin 이 닫힐 때까지 유지).
 * 실패하면 "ERR <메시지>" 를 내고 끝난다.
 */
fun main(args: Array<String>) {
    val dir = Path.of(args[0]); val file = args[1]; val native = args[2] == "native"
    try {
        SqliteDataSource(dir, file, SqliteOptions(locking = if (native) Locking.NATIVE else Locking.JVM, memoryMode = MemoryMode.SHARED)).use { ds ->
            ds.getConnection().use { c ->
                c.execute("PRAGMA wal_autocheckpoint=0")
                c.execute("CREATE TABLE IF NOT EXISTS t(id INTEGER PRIMARY KEY, who TEXT, v BLOB)")
                println("opened"); System.out.flush()
                var i = 3
                while (i < args.size) {
                    when (args[i]) {
                        "insert" -> {
                            val n = args[i + 1].toInt(); i++
                            for (k in 1..n) {
                                c.execute("INSERT INTO t(who, v) VALUES ('child', randomblob(200))")
                                println("C $k"); System.out.flush()
                            }
                        }
                        "hold" -> { while (readLine() != null) { } }
                    }
                    i++
                }
                println("done"); System.out.flush()
            }
        }
    } catch (t: Throwable) {
        println("ERR ${t.message}"); System.out.flush()
    }
}

package org.example.sqlite.jdbc

import org.example.sqlite.core.LinearMemory
import org.example.sqlite.core.Locking
import org.example.sqlite.core.MemoryMode
import org.example.sqlite.core.SqliteExtension
import org.example.sqlite.core.SqliteOptions
import org.example.sqlite.core.TempStore
import java.io.File
import java.nio.file.Path
import java.sql.SQLException
import java.util.Properties
import java.util.concurrent.ExecutorService

/**
 * JDBC 에서 sqlol 옵션([SqliteOptions]) 받기 (§48) — `sqlol.` 접두사 키. 대소문자 무관.
 *
 * URL: `jdbc:sqlite:/data/app.db?sqlol.memoryMode=SHARED&sqlol.locking=NATIVE`
 * Properties: `props["sqlol.memoryMode"] = "SHARED"`, 실행기는 객체 그대로 `props["sqlol.executor"] = myExecutorService`
 * ([Properties] 는 Hashtable 이라 문자열이 아닌 값도 담는다 — URL 로는 줄 수 없다).
 *
 * | 키 | 값 |
 * |---|---|
 * | `sqlol.memoryMode` | `SHARED` · `PER_CONNECTION` |
 * | `sqlol.locking` | `JVM` · `NATIVE` |
 * | `sqlol.linearMemory` | `HEAP` · `DIRECT_BUFFER` |
 * | `sqlol.tempStore` | `DISK` · `JVM_HEAP` |
 * | `sqlol.fixedHeapMiB` · `sqlol.yieldEveryOps` | 정수 |
 * | `sqlol.jvmPageCache` | `true` · `false` |
 * | `sqlol.attachDirs` | 디렉터리들 ([File.pathSeparator] 로 구분) |
 * | `sqlol.extensions` | 정적 링크 확장: `DEFAULT`(CSV 뺀 전부, 기본) · `NONE` · 이름 목록 (`,` 구분, 예 `DEFAULT,CSV` · `REGEXP,UUID`) |
 * | `sqlol.executor` | [ExecutorService] 객체 (Properties 로만) |
 *
 * 페이지 캐시 크기는 커넥션마다 거는 것이라 여기 없다 — 드라이버의 `cache_size` 를 쓴다.
 *
 * 모르는 `sqlol.*` 키·잘못된 값은 [SQLException] — 오타가 조용히 기본값이 되지 않게.
 *
 * 같은 JVM 에서 한 파일은 락·wal-index·페이지 캐시를 하나 같이 쓴다 (§51 — `locking=NATIVE` 도 다른 **프로세스**와의
 * 호환용이지 같은 JVM 의 두 조정 상태끼리는 조정되지 않는다). 그 위의 런타임은 커넥션 옵션대로 만들어지므로:
 * - 런타임 옵션 (`memoryMode`·`linearMemory`·`fixedHeapMiB`·`yieldEveryOps`·`extensions`·`executor`) 은 커넥션마다 달라도 된다.
 * - 파일 단위 옵션 (`locking`·`jvmPageCache`·`tempStore`·`attachDirs`) 이 이미 열린 것과 다르면 [SQLException].
 * - 옵션을 지정하지 않은 커넥션은 열린 쪽 옵션으로 합류한다.
 */
object SqlolProperties {
    const val PREFIX = "sqlol."

    /** `sqlol.*` 키가 하나도 없으면 null (= 지정 안 함). */
    @JvmStatic
    @Throws(SQLException::class)
    fun parse(p: Properties): SqliteOptions? {
        val m = LinkedHashMap<String, Any?>()
        for ((k, v) in p.entries) {
            val key = k.toString()
            if (key.startsWith(PREFIX, ignoreCase = true)) m[key.substring(PREFIX.length).lowercase()] = v
        }
        if (m.isEmpty()) return null
        var o = SqliteOptions()
        for ((k, v) in m) {
            o = when (k) {
                "memorymode" -> o.copy(memoryMode = enumOf<MemoryMode>(k, v))
                "locking" -> o.copy(locking = enumOf<Locking>(k, v))
                "linearmemory" -> o.copy(linearMemory = enumOf<LinearMemory>(k, v))
                "tempstore" -> o.copy(tempStore = enumOf<TempStore>(k, v))
                "cachesizekib" -> throw SQLException("$PREFIX$k 대신 cache_size 를 쓴다 (커넥션마다 거는 PRAGMA, 음수 = KiB)")
                "fixedheapmib" -> o.copy(fixedHeapMiB = int(k, v))
                "yieldeveryops" -> o.copy(yieldEveryOps = int(k, v))
                "jvmpagecache" -> o.copy(jvmPageCache = bool(k, v))
                "attachdirs" -> o.copy(attachDirs = v.toString().split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it.trim()) })
                "extensions" -> o.copy(extensions = extensions(k, v))
                "executor" -> o.copy(executor = v as? ExecutorService
                    ?: throw SQLException("sqlol.executor 는 ExecutorService 객체여야 한다 (Properties.put 으로, URL 로는 불가): $v"))
                else -> throw SQLException("알 수 없는 sqlol 옵션: $PREFIX$k")
            }
        }
        return o
    }

    private inline fun <reified E : Enum<E>> enumOf(k: String, v: Any?): E =
        enumValues<E>().firstOrNull { it.name.equals(v.toString().trim(), ignoreCase = true) }
            ?: throw SQLException("$PREFIX$k=$v — 가능한 값: ${enumValues<E>().joinToString { it.name }}")

    /** `DEFAULT`·`NONE`·확장 이름을 `,` 로 — 합집합. 빈 값은 NONE. */
    private fun extensions(k: String, v: Any?): Set<SqliteExtension> {
        val out = java.util.EnumSet.noneOf(SqliteExtension::class.java)
        for (t in v.toString().split(',').map { it.trim() }.filter { it.isNotEmpty() }) when (t.uppercase()) {
            "DEFAULT" -> out += SqliteExtension.DEFAULT
            "NONE" -> {}
            else -> out += enumOf<SqliteExtension>(k, t)
        }
        return java.util.Collections.unmodifiableSet(out)
    }

    private fun int(k: String, v: Any?): Int =
        v.toString().trim().toIntOrNull() ?: throw SQLException("$PREFIX$k=$v — 정수여야 한다")

    private fun bool(k: String, v: Any?): Boolean = when (v.toString().trim().lowercase()) {
        "true", "1", "yes", "on" -> true
        "false", "0", "no", "off" -> false
        else -> throw SQLException("$PREFIX$k=$v — true/false")
    }
}

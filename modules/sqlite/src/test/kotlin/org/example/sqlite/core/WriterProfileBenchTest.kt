package org.example.sqlite.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.lang.management.ManagementFactory
import java.nio.file.Files
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile
import kotlin.test.Test

/**
 * §58: 쓰기 혼자 — 자동 커밋 INSERT 의 처리량·트랜잭션당 CPU 와, JFR 표본(1ms)으로 본 CPU 분류. `-Dsqlol.bench=true`.
 * 스레드 덤프 표본(ThreadMXBean) 대신 JFR 을 쓰는 건 CPU 가 모자랄 때 safepoint 표본이 결과를 왜곡해서다 (§58).
 * 패딩을 `printf` 로 만들어 `sqlite3_str_vappendf` 가 ~11% 를 차지한다 — 부하의 몫이지 sqlol 의 비용이 아니다.
 */
class WriterProfileBenchTest {
    @Test
    fun profile() {
        assumeTrue(System.getProperty("sqlol.bench") == "true")
        val mode = MemoryMode.valueOf(System.getProperty("sqlol.memoryMode") ?: "PER_CONNECTION")
        val dir = Files.createTempDirectory("prof")
        SqliteDataSource(dir, "m.db", SqliteOptions(memoryMode = mode)).use { ds ->
            ds.getConnection().use { it.execute("CREATE TABLE t(id INTEGER PRIMARY KEY, w INTEGER, k INTEGER, pad TEXT)") }
            ds.getConnection().use { c ->
                var k = 0
                fun burst(ms: Long): Int { val end = System.nanoTime() + ms * 1_000_000; var n = 0
                    while (System.nanoTime() < end) { c.execute("INSERT INTO t(w,k,pad) VALUES (?,?,printf('%.200c','x'))", 0, k++); n++ }; return n }
                burst(4000)   // 워밍업 (JIT)
                val tmx = ManagementFactory.getThreadMXBean()
                val jfr = dir.resolve("w.jfr")
                val rec = Recording()
                rec.enable("jdk.ExecutionSample").withPeriod(java.time.Duration.ofMillis(1))
                rec.enable("jdk.NativeMethodSample").withPeriod(java.time.Duration.ofMillis(1))
                rec.enable("jdk.GarbageCollection")
                rec.start()
                val cpu0 = tmx.currentThreadCpuTime; val t0 = System.nanoTime()
                val n = burst(10_000)
                val sec = (System.nanoTime() - t0) / 1e9; val cpu = (tmx.currentThreadCpuTime - cpu0) / 1e9
                rec.stop(); rec.dump(jfr); rec.close()
                println("[prof $mode] ${"%.0f".format(n / sec)} tx/s, CPU ${"%.0f".format(100 * cpu / sec)}%, ${"%.1f".format(cpu * 1e6 / n)}µs CPU/tx, " +
                    "wal ${Files.size(dir.resolve("m.db-wal")) / 1024}KiB")
                report(jfr, Thread.currentThread().name)
            }
        }
    }

    /** `func_N`, 또는 endive 함수 쪼개기(§59)의 조각 `chunkK_func_N`. */
    private fun isWasm(f: jdk.jfr.consumer.RecordedFrame) = WASM.matches(f.method.name)

    private companion object { val WASM = Regex("(chunk\\d+_)?func_\\d+") }

    private fun cat(f: jdk.jfr.consumer.RecordedFrame): String {
        val c = f.method.type.name; val m = f.method.name
        return when {
            isWasm(f) -> "wasm 코드"
            c.endsWith("HostFiles") || c.startsWith("sun.nio") || c.startsWith("java.nio") || c.contains("FileDispatcher") || c.contains("FileChannel") -> "파일 I/O"
            c.endsWith("PagedMemory") || c.contains("SegmentPage") || c.contains("Memory") -> "linear memory"
            c.contains("JvmPageCache") -> "JvmPageCache"
            c.contains("JvmVfsLocks") || c.contains("locks.") -> "락"
            c.contains("SqliteWorker") || c.contains("SqliteConnection") || c.contains("Binder") || c.contains("CStrings") -> "커넥션·바인딩"
            c.startsWith("org.example") || c.startsWith("com.example") -> "sqlol 기타 (${c.substringAfterLast('.')})"
            else -> "JDK 기타 (${c.substringAfterLast('.')}.$m)"
        }
    }

    private fun report(jfr: java.nio.file.Path, thread: String) {
        val self = HashMap<String, Int>(); val selfFrame = HashMap<String, Int>(); val incl = HashMap<String, Int>()
        val wasmSelf = HashMap<String, Int>(); val hostFromWasm = HashMap<String, Int>()
        val interpreted = HashMap<String, Int>()   // JIT 되지 않은 채 돈 메서드 (§59)
        var total = 0; var native = 0; var gcMs = 0.0
        RecordingFile(jfr).use { rf ->
            while (rf.hasMoreEvents()) {
                val e = rf.readEvent()
                if (e.eventType.name == "jdk.GarbageCollection") { gcMs += e.duration.toNanos() / 1e6; continue }
                val t = e.getThread("sampledThread") ?: continue
                if (t.javaName != thread) continue
                val fs = e.stackTrace?.frames ?: continue
                if (fs.isEmpty()) continue
                total++; if (e.eventType.name == "jdk.NativeMethodSample") native++
                val top = fs[0]
                self.merge(cat(top), 1, Int::plus)
                selfFrame.merge("${top.method.type.name.substringAfterLast('.')}.${top.method.name}:${top.lineNumber}", 1, Int::plus)
                if (top.type == "Interpreted") interpreted.merge(top.method.name, 1, Int::plus)
                if (isWasm(top)) wasmSelf.merge(top.method.name, 1, Int::plus)
                fs.map { cat(it) }.toSet().forEach { incl.merge(it, 1, Int::plus) }
                // wasm 에서 부른 호스트 함수 — 첫 func_ 프레임 바로 위 (호출된 쪽) 의 sqlol 프레임
                val wi = fs.indexOfFirst { isWasm(it) }
                if (wi > 0) fs.subList(0, wi).lastOrNull { it.method.type.name.startsWith("org.example") }
                    ?.let { hostFromWasm.merge("${it.method.type.name.substringAfterLast('.')}.${it.method.name}", 1, Int::plus) }
            }
        }
        fun pct(v: Int) = "%.1f%%".format(100.0 * v / total)
        val sb = StringBuilder("[prof] 표본 $total (네이티브 메서드 $native), 기록 중 GC ${"%.0f".format(gcMs)}ms\n")
        sb.append("  자기 시간(분류): ").append(self.entries.sortedByDescending { it.value }.take(14).joinToString { "${it.key}=${pct(it.value)}" }).append('\n')
        sb.append("  포함 시간(분류): ").append(incl.entries.sortedByDescending { it.value }.take(10).joinToString { "${it.key}=${pct(it.value)}" }).append('\n')
        sb.append("  wasm 에서 부른 호스트 (포함): ").append(hostFromWasm.entries.sortedByDescending { it.value }.take(12).joinToString { "${it.key}=${pct(it.value)}" }).append('\n')
        sb.append("  자기 프레임 상위:\n").append(selfFrame.entries.sortedByDescending { it.value }.take(25).joinToString("\n") { "    ${pct(it.value)} ${it.key}" }).append('\n')
        sb.append("  wasm 자기 함수 상위: ").append(wasmSelf.entries.sortedByDescending { it.value }.take(15).joinToString { "${it.key}=${pct(it.value)}" })
        sb.append("\n  인터프리터로 돈 몫: ${pct(interpreted.values.sum())} — ").append(interpreted.entries.sortedByDescending { it.value }.take(8).joinToString { "${it.key}=${pct(it.value)}" })
        println(sb)
    }
}

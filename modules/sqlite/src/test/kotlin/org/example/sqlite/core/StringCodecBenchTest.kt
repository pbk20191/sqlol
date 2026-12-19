package org.example.sqlite.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

/**
 * String ↔ C 문자열 변환 마이크로 벤치 (BUILD.md §18) — endive [run.endive.runtime.Memory] 기본 경로 대 [LinearStrings].
 * 평소엔 건너뜀: `./gradlew :modules:sqlite:test --tests StringCodecBenchTest -Dsqlol.bench=true --info`
 */
class StringCodecBenchTest {

    private inline fun nsPerOp(n: Int, body: () -> Unit): Double {
        repeat(n / 4) { body() }   // 워밍업
        var best = Double.MAX_VALUE
        repeat(3) {
            val t0 = System.nanoTime()
            repeat(n) { body() }
            best = minOf(best, (System.nanoTime() - t0).toDouble() / n)
        }
        return best
    }

    @Test
    fun bench() {
        assumeTrue(System.getProperty("sqlol.bench") == "true", "벤치는 -Dsqlol.bench=true 일 때만")
        JvmVfsRuntime().use { rt ->
            val ls = LinearStrings(rt.mem)
            val p = rt.malloc(70_000)
            var sink = 0
            for ((label, s) in listOf("16B" to "customer_name_01", "100B" to "x".repeat(100),
                    "1KiB" to "y".repeat(1024), "한글 60자" to "가나다라마바사아자차".repeat(6))) {
                val b = s.toByteArray(Charsets.UTF_8)
                ls.write(p, b, nulTerminate = true)
                val n = if (b.size > 500) 300_000 else 2_000_000
                val oldC = nsPerOp(n) { sink += rt.mem.readCString(p).length }
                val newC = nsPerOp(n) { sink += ls.cstr(p)!!.length }
                val oldS = nsPerOp(n) { sink += rt.mem.readString(p, b.size).length }
                val newS = nsPerOp(n) { sink += ls.utf8(p, b.size).length }
                val oldW = nsPerOp(n) { rt.mem.writeCString(p, s) }
                val newW = nsPerOp(n) { ls.write(p, s.toByteArray(Charsets.UTF_8), nulTerminate = true) }
                println("BENCH %-8s readCString %7.1f → %6.1f ns | readString %6.1f → %6.1f ns | writeCString %6.1f → %6.1f ns"
                    .format(label, oldC, newC, oldS, newS, oldW, newW))
            }
            println("sink=$sink")
        }
    }
}

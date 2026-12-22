package org.example.sqlite.core

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import run.endive.runtime.Instance
import run.endive.runtime.Memory
import run.endive.wasm.types.MemoryLimits
import java.lang.reflect.Method
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** §60: WAL 체크섬 빠른 경로 — 생성 코드에 끼워졌는지, 그리고 **원래 wasm 코드**와 결과가 같은지. */
class WalChecksumTest {
    private val group: Class<*> = Class.forName("com.example.wasm.JvmVfsModuleMachineFuncGroup_0")

    /** 빠른 경로를 부르는 생성 메서드 = `walChecksumBytes`. */
    private fun patchedNames(): List<String> {
        val found = ArrayList<String>()
        val bytes = group.getResourceAsStream("/" + group.name.replace('.', '/') + ".class")!!.use { it.readBytes() }
        ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(a: Int, name: String, d: String, s: String?, e: Array<String>?) = object : MethodVisitor(Opcodes.ASM9) {
                override fun visitMethodInsn(op: Int, owner: String, n: String, desc: String, itf: Boolean) {
                    if (owner == "org/example/sqlite/core/WalChecksum" && n == "tryRun") found += name
                }
            }
        }, 0)
        return found
    }

    private fun checksum(): Method = group.getDeclaredMethod(patchedNames().single(), Int::class.java, Int::class.java, Int::class.java,
        Int::class.java, Int::class.java, Memory::class.java, Instance::class.java).apply { isAccessible = true }

    @Test
    fun `생성 코드에 한 번 끼워져 있다`() {
        // 실패하면 빌드 경고 "walChecksumBytes 를 못 찾아" 를 볼 것 — 지문 갱신이 필요하다 (build.gradle.kts WAL_CHECKSUM_SHA256)
        assertEquals(1, patchedNames().size, "빠른 경로가 끼워진 메서드: ${patchedNames()}")
    }

    @Test
    fun `원래 wasm 코드와 결과가 같다`() {
        val f = checksum(); val rnd = Random(60)
        for (alloc in listOf(HeapPages.heap(), BufferPage.direct(), ArrayPage.allocator())) {
            val fast = PagedMemory(MemoryLimits(3, 3), alloc)
            val slowBase = PagedMemory(MemoryLimits(3, 3), alloc)
            val slow = SegmentLocalMemory(slowBase)   // PagedMemory 가 아니라 빠른 경로가 거절 → 원래 본문
            val data = rnd.nextBytes(3 * 65536)
            var taken = 0
            repeat(2000) { i ->
                fast.write(0, data, 0, data.size); slowBase.write(0, data, 0, data.size)
                val n = listOf(8, 40, 64, 512, 1024, 4096, 4104, 32768, 65536)[i % 9]
                val a = 64 + 4 * rnd.nextInt((3 * 65536 - 64 - n) / 4 + 1)
                val aIn = if (i % 5 == 0) 0 else 16
                val aOut = if (i % 3 == 0) 32 else 16   // SQLite 는 aIn == aOut 으로도 부른다
                val native = if (i % 7 == 0) 0 else 1
                f.invoke(null, native, a, n, aIn, aOut, fast, null)
                f.invoke(null, native, a, n, aIn, aOut, slow, null)
                assertContentEquals(slowBase.readBytes(0, data.size), fast.readBytes(0, data.size), "$alloc native=$native a=$a n=$n aIn=$aIn aOut=$aOut")
                if (WalChecksum.tryRun(native, a, n, aIn, aOut, fast)) taken++
            }
            assertTrue(taken > 500, "빠른 경로가 실제로 쓰였다: $taken")
        }
    }

    @Test
    fun `거절할 때는 아무것도 쓰지 않는다`() {
        val m = PagedMemory(MemoryLimits(2, 4), HeapPages.heap())
        val data = Random(1).nextBytes(2 * 65536); m.write(0, data, 0, data.size)
        assertFalse(WalChecksum.tryRun(0, 1024, 4096, 0, 16, m), "바이트 순서가 다름")
        assertFalse(WalChecksum.tryRun(1, 65536 - 8, 4096, 0, 16, m), "페이지를 걸침")
        assertFalse(WalChecksum.tryRun(1, 2 * 65536, 4096, 0, 16, m), "할당 안 된 페이지")
        assertFalse(WalChecksum.tryRun(1, -4096, 4096, 0, 16, m), "표 밖")
        assertFalse(WalChecksum.tryRun(1, 1024, 60, 0, 16, m), "8의 배수가 아님")
        assertContentEquals(data, m.readBytes(0, data.size))
    }
}

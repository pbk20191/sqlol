package org.example.sqlite.core

import com.example.wasm.JvmVfsModule_ModuleExports
import run.endive.runtime.GlobalInstance
import run.endive.runtime.ImportGlobal
import run.endive.runtime.ImportMemory
import run.endive.runtime.Instance
import run.endive.runtime.Machine
import run.endive.runtime.Memory
import run.endive.runtime.Store
import run.endive.wasm.Parser
import run.endive.wasm.WasmModule
import run.endive.wasm.types.MutabilityType
import run.endive.wasm.types.UnknownCustomSection
import run.endive.wasm.types.Value
import java.util.function.Function

/**
 * 런타임 로드 SQLite 확장 — dylink side module (`-fPIC -shared`) 시제품 (BUILD.md §28).
 *
 * 불변 이미지: 파싱한 모듈 + `dylink.0` 의 메모리/테이블 크기 + (있으면) 런타임 컴파일한 머신 팩토리. JVM 당 1회 만들어
 * 여러 커넥션에 [attach] 한다. 커넥션마다: 그 child 테이블을 늘려 함수 자리를 만들고, 공유 메모리에 정적 데이터 자리를 잡고,
 * `Store.register("env", child)` 로 그 child 의 export(sqlite3_*, 테이블, 메모리)에 묶어 인스턴스를 만든 뒤 진입점을 부른다.
 *
 * 지금의 한계: 확장이 import 하는 sqlite3 함수는 main 이 export 하는 것만 (SQLITE_CORE 방식, `sqlite3_api_routines` 아님),
 * 스택을 쓰는 확장은 `env.__stack_pointer` 로 그 child 의 SP 에 묶인다, libc 를 쓰는 확장은 PIC libc 가 없어 링크가 안 된다,
 * 정적 데이터는 커넥션마다 따로 (네이티브와 달리 프로세스 전역이 아니다).
 */
class WasmExtension private constructor(
    val name: String,
    private val module: WasmModule,
    private val memSize: Int,
    private val memAlign: Int,
    private val tableSize: Int,
    private val entry: String,
    private val machine: Function<Instance, Machine>?,
) {
    /** 확장 인스턴스를 만들 때 런타임 컴파일 머신을 썼는가 (false = 인터프리터). */
    val compiled: Boolean get() = machine != null

    internal fun attach(child: Instance, x: JvmVfsModule_ModuleExports, mem: Memory, db: Int): Attached {
        val table = child.exports().table("__indirect_function_table")
        val tableBase = table.size()
        if (tableSize > 0) check(table.grow(tableSize, Value.REF_NULL_VALUE, child) == tableBase) { "함수 테이블을 늘릴 수 없다 (--growable-table?)" }
        val align = 1 shl memAlign
        var memBase = 0
        var raw = 0
        if (memSize > 0) {
            raw = x.malloc(memSize + align)
            check(raw != 0) { "확장 정적 데이터 malloc 실패" }
            memBase = (raw + align - 1) and (align - 1).inv()
            mem.fill(0, memBase, memBase + memSize)   // bss 는 0 이어야 한다 (data 세그먼트는 인스턴스화 때 덮어쓴다)
        }
        try {
            val imports = Store().register("env", child)
                // main 과 같은 메모리 객체를 주면 확장의 data 세그먼트 표가 main 의 표를 덮는다 → 세그먼트 표만 따로 갖는 뷰
                .addMemory(ImportMemory("env", "memory", SegmentLocalMemory(mem)))
                .addGlobal(   // register 가 넣은 main 의 0 값 base 를 덮어쓴다
                    ImportGlobal("env", "__memory_base", GlobalInstance.builder().value(Value.i32(memBase.toLong())).mutabilityType(MutabilityType.Const).build()),
                    ImportGlobal("env", "__table_base", GlobalInstance.builder().value(Value.i32(tableBase.toLong())).mutabilityType(MutabilityType.Const).build()),
                )
                .toImportValues()
            val b = Instance.builder(module).withImportValues(imports).withStart(false)
            machine?.let { b.withMachineFactory(it) }
            val inst = b.build()
            val ex = inst.exports()
            runCatching { ex.function("__wasm_apply_data_relocs") }.getOrNull()?.apply()
            runCatching { ex.function("__wasm_call_ctors") }.getOrNull()?.apply()
            return Attached(ex.function(entry).apply(db.toLong(), 0, 0)[0].toInt(), raw)
        } catch (e: Throwable) {
            if (raw != 0) x.free(raw)   // 인스턴스화·생성자 실패 — 정적 데이터를 바로 돌려준다
            throw e
        }
    }

    /** [rc] = 진입점 반환값, [staticData] = 커넥션이 닫힐 때 free 할 정적 데이터 블록 (없으면 0). */
    internal class Attached(val rc: Int, val staticData: Int)

    companion object {
        /**
         * [wasm] = dylink side module. [entry] 기본 `sqlite3_<name>_init`. [compile] = 런타임 컴파일
         * (`run.endive:compiler` 가 클래스패스에 있을 때만, 없으면 인터프리터).
         */
        @JvmStatic
        @JvmOverloads
        fun load(name: String, wasm: ByteArray, entry: String = "sqlite3_${name}_init", compile: Boolean = true): WasmExtension {
            val module = Parser.parse(wasm)
            val dylink = module.customSection("dylink.0") as? UnknownCustomSection
                ?: error("$name: dylink.0 섹션이 없다 (-fPIC -shared 로 빌드한 side module 이 아님)")
            val info = memInfo(dylink.bytes())
            val machine = if (compile) runtimeCompiler(module) else null
            return WasmExtension(name, module, info[0], info[1], info[2], entry, machine)
        }

        /** `dylink.0` 의 WASM_DYLINK_MEM_INFO(1): mem_size, mem_align, table_size, table_align (LEB128). */
        private fun memInfo(b: ByteArray): IntArray {
            var p = 0
            fun leb(): Int { var r = 0; var s = 0; while (true) { val c = b[p++].toInt() and 0xff; r = r or ((c and 0x7f) shl s); if (c and 0x80 == 0) return r; s += 7 } }
            while (p < b.size) {
                val id = b[p++].toInt(); val len = leb(); val end = p + len
                if (id == 1) return intArrayOf(leb(), leb(), leb(), leb())
                p = end
            }
            return intArrayOf(0, 0, 0, 0)
        }

        @Suppress("UNCHECKED_CAST")
        private fun runtimeCompiler(module: WasmModule): Function<Instance, Machine>? = runCatching {
            Class.forName("run.endive.compiler.MachineFactoryCompiler")
                .getMethod("compile", WasmModule::class.java).invoke(null, module) as Function<Instance, Machine>
        }.getOrNull()
    }
}

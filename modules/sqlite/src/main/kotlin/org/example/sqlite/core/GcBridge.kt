package org.example.sqlite.core

import com.example.wasm.GcBridgeModule
import com.example.wasm.GcBridgeModule_Env
import com.example.wasm.GcBridgeModule_Host
import com.example.wasm.GcBridgeModule_ModuleExports
import com.example.wasm.GcBridgeModule_ModuleImports
import com.example.wasm.GcBridgeModule_Sqlite
import com.example.wasm.JvmVfsModule_ModuleExports
import run.endive.runtime.Instance
import run.endive.runtime.Memory
import run.endive.runtime.WasmArray
import run.endive.runtime.WasmExternRef
import run.endive.runtime.WasmI31Ref
import run.endive.runtime.WasmStruct
import run.endive.wasm.types.DataSegment
import java.lang.invoke.MethodHandles
import java.nio.ByteOrder

/**
 * WasmGC 브리지 인스턴스 1개 — `wasm-lib/gc-bridge/sqlite_gc_bridge.wat` (AOT: [GcBridgeModule]).
 *
 * SQLite 본체(wasi-sdk 산출 linear-memory 코드)와 **같은 공유 메모리**([mem], memory 0)를 import 하고,
 * SQLite C API 는 [x] = **그 커넥션의 wasm pthread child exports** 로 연결된다. 그래서 브리지는
 * child 마다 1개다 (child 의 `__stack_pointer` 위에서 돌아야 하므로 — 불변식 1 과 같은 이유).
 *
 * 브리지가 만드는 값(행/인자/누적기)은 endive 에서 **JVM 객체**다 (WasmStruct/WasmArray/externref =
 * Java 참조). linear memory 에 결과용 malloc/free 가 없고, 수명은 JVM GC 가 관리한다.
 *
 * 스레드: per-child 락 하 단일 스레드 사용 전제 (Session / 그 child 위의 콜백 재진입).
 */
internal class GcBridge(x: JvmVfsModule_ModuleExports, mem: Memory) {

    /** 스트리밍 싱크 — [forEach] 동안만 설정. 반환 비0 = 중단. */
    private var sink: ((Any?) -> Int)? = null

    private val instance: Instance

    /**
     * 공유 메모리를 그대로 넘기면 안 된다: endive 는 인스턴스 생성 시 `Memory.initialize(inst, 그 모듈의
     * data segments)` 로 **메모리 객체에 passive segment 표를 덮어쓴다**. 브리지 모듈은 data segment 가
     * 0개라, 그대로 넘기면 SQLite 본체의 표가 빈 배열로 바뀌어 다음 pthread_create 의 `memory.init`
     * (TLS 이미지 복사)이 터진다 (동시 커넥션 생성 시 재현). → initialize 만 무시하는 위임 뷰.
     */
    private val sharedView: Memory = object : Memory by mem {
        override fun initialize(instance: Instance?, dataSegments: Array<out DataSegment>?) = Unit
        override fun initialize(instance: Instance?, dataSegments: Array<out DataSegment>?, memIdx: Int) = Unit
    }
    val exports: GcBridgeModule_ModuleExports

    init {
        val sqliteImports = object : GcBridgeModule_Sqlite {
            override fun step(arg0: Int) = x.sqlite3Step(arg0)
            override fun columnCount(arg0: Int) = x.sqlite3ColumnCount(arg0)
            override fun columnType(arg0: Int, arg1: Int) = x.sqlite3ColumnType(arg0, arg1)
            override fun columnInt64(arg0: Int, arg1: Int) = x.sqlite3ColumnInt64(arg0, arg1)
            override fun columnDouble(arg0: Int, arg1: Int) = x.sqlite3ColumnDouble(arg0, arg1)
            override fun columnText(arg0: Int, arg1: Int) = x.sqlite3ColumnText(arg0, arg1)
            override fun columnBlob(arg0: Int, arg1: Int) = x.sqlite3ColumnBlob(arg0, arg1)
            override fun columnBytes(arg0: Int, arg1: Int) = x.sqlite3ColumnBytes(arg0, arg1)
            override fun valueType(arg0: Int) = x.sqlite3ValueType(arg0)
            override fun valueInt64(arg0: Int) = x.sqlite3ValueInt64(arg0)
            override fun valueDouble(arg0: Int) = x.sqlite3ValueDouble(arg0)
            override fun valueText(arg0: Int) = x.sqlite3ValueText(arg0)
            override fun valueBlob(arg0: Int) = x.sqlite3ValueBlob(arg0)
            override fun valueBytes(arg0: Int) = x.sqlite3ValueBytes(arg0)
            override fun aggregateContext(arg0: Int, arg1: Int) = x.sqlite3AggregateContext(arg0, arg1)
        }
        val imports = object : GcBridgeModule_ModuleImports {
            override fun sqlite() = sqliteImports
            override fun host() = GcBridgeModule_Host { r -> (sink ?: error("stream 밖 sink 호출"))(r) }
            override fun env() = GcBridgeModule_Env { sharedView }
        }
        instance = Instance.builder(GcBridgeModule.load())
            .withMachineFactory(GcBridgeModule::create)
            .withImportValues(imports.toImportValues())
            .build()
        exports = GcBridgeModule_ModuleExports(instance)
        ALL.add(this)
    }

    // ------------------------------------------------------------------ 행

    /** stmt 를 끝까지 step 하며 GC 행으로 수집. @return rc (101=DONE) 와 행 (rc!=DONE 이면 부분 결과). */
    fun collect(st: Int): Pair<Int, List<Array<Any?>>> {
        val rc = exports.collect(st)
        val vec = exports.take() as WasmArray
        return rc to List(vec.length()) { decodeRow(vec.getRef(it)) }
    }

    /**
     * 스트리밍 — 같은 wasm step 루프에 호스트 싱크를 typed function ref 로 꽂는다 (call_ref).
     * [f] 가 false 를 반환하면 중단. @return rc (101=DONE, 100=중단, 그 외 오류).
     */
    fun forEach(st: Int, f: (Array<Any?>) -> Boolean): Int {
        check(sink == null) { "forEach 재진입" }
        sink = { r -> if (f(decodeRow(r))) 0 else 1 }
        try {
            return exports.stream(st)
        } finally {
            sink = null
        }
    }

    /** UDF/UDAF 인자 argv → 디코드된 값 배열 (wasm 1회 호출로 전 인자). */
    fun args(argc: Int, argv: Int): Array<Any?> = decodeRow(exports.args(argc, argv))

    // ------------------------------------------------------------------ externref 객체 테이블 / 누적기

    fun objPut(o: Any): Int = exports.objPut(o)
    fun objGet(h: Int): Any? = unwrapExtern(exports.objGet(h))
    fun objDrop(h: Int) = exports.objDrop(h)

    /** 브리지 테이블이 쥐고 있는 Java 객체 수 (누수 감시용). */
    fun liveObjects(): Int = exports.objLive()

    fun aggGet(ctx: Int): Any? = unwrapExtern(exports.aggGet(ctx))
    fun aggSet(ctx: Int, o: Any): Boolean = exports.aggSet(ctx, o) != 0
    fun aggTake(ctx: Int): Any? = unwrapExtern(exports.aggTake(ctx))

    companion object {
        /** 진단/테스트용 — 살아 있는 모든 브리지(약참조). */
        private val ALL: MutableSet<GcBridge> =
            java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(java.util.WeakHashMap()))

        /** 모든 브리지의 externref 테이블에 남은 객체 수 합 — 누적기 누수 검사용. */
        fun totalLiveObjects(): Int = synchronized(ALL) { ALL.sumOf { it.liveObjects() } }

        // sqlite_gc_bridge.wat 의 rec 그룹 순서 (wasm-tools 출력 type 0..7 — GcBridgeTest 가 고정 검증)
        const val T_WORDS = 0
        const val T_TEXT = 1
        const val T_BLOB = 2
        const val T_INT = 3
        const val T_REAL = 4
        const val T_ROW = 5

        private val LONG_LE = MethodHandles.byteArrayViewVarHandle(LongArray::class.java, ByteOrder.LITTLE_ENDIAN)

        private fun unwrapExtern(o: Any?): Any? = if (o is WasmExternRef && o.isObjectRef) o.objectValue() else o

        fun decodeRow(r: Any?): Array<Any?> {
            val a = r as WasmArray
            return Array(a.length()) { decodeValue(a.getRef(it)) }
        }

        /** GC 값 → storage class 그대로 (Long/Double/String/ByteArray/null) — [SqliteRow] 와 동일 규약. */
        fun decodeValue(v: Any?): Any? = when (v) {
            null -> null
            is WasmI31Ref -> ((v.value() shl 1) shr 1).toLong()   // 31비트 부호 확장
            is WasmStruct -> when (v.typeIdx()) {
                T_INT -> v.field(0)
                T_REAL -> Double.fromBits(v.field(0))
                T_TEXT -> String(bytes(v.fieldRef(1) as WasmArray, v.field(0).toInt()), Charsets.UTF_8)
                T_BLOB -> bytes(v.fieldRef(0) as WasmArray, v.field(1).toInt())
                else -> error("알 수 없는 GC struct typeIdx=${v.typeIdx()}")
            }
            else -> error("알 수 없는 GC 값: ${v.javaClass.name}")
        }

        /** $words(8바이트/원소 LE 패킹) → 정확히 [len] 바이트. */
        fun bytes(w: WasmArray, len: Int): ByteArray {
            val out = ByteArray(len)
            val full = len ushr 3
            for (i in 0 until full) LONG_LE.set(out, i shl 3, w.get(i))
            val rem = len and 7
            if (rem != 0) {
                val tail = w.get(full)
                val base = full shl 3
                for (k in 0 until rem) out[base + k] = (tail ushr (k shl 3)).toByte()
            }
            return out
        }
    }
}

package org.example.sqlite.core

import org.example.sqlite.lowlevel.*

import kotlin.concurrent.withLock
import com.example.wasm.JvmVfsModule_ModuleExports
import run.endive.runtime.WasmArray
import run.endive.runtime.WasmExternRef
import run.endive.runtime.WasmI31Ref
import run.endive.runtime.WasmStruct
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * WasmGC 브리지 — `wasm-lib/gc-bridge/sqlite_gc_bridge.wat` 의 `gc_*` export 파사드.
 *
 * 브리지 WAT 는 빌드 때 SQLite 본체와 **한 모듈로 합성**된다 (wasm-merge, `sqlite3-jvm.wasm`). 그래서 브리지
 * 함수는 [x] = 그 커넥션의 wasm pthread child 인스턴스 안에서 직접 돈다 — 별도 인스턴스/import 왕복 없음.
 * 브리지의 전역·externref 테이블·전용 메모리(memory 2)도 child 마다 따로다 (per-child 상태, 락 불필요).
 *
 * 브리지가 만드는 값(행/인자/누적기)은 endive 에서 **JVM 객체**다 (WasmStruct/WasmArray/externref = Java
 * 참조). 결과용 malloc/free 가 없고 수명은 JVM GC 가 관리한다.
 *
 * 스레드: per-child 락 하 단일 스레드 사용 전제 (Session / 그 child 위의 콜백 재진입).
 */
internal class GcBridge(private val x: JvmVfsModule_ModuleExports) {

    // 합성 모듈의 type 인덱스 — wasm-merge 가 재번호하므로 탐침으로 얻는다 (WAT gc_probe)
    private val tInt: Int
    private val tReal: Int
    private val tText: Int
    private val tBlob: Int

    init {
        val p = x.gcProbe() as WasmArray
        tInt = (p.getRef(0) as WasmStruct).typeIdx()
        tReal = (p.getRef(1) as WasmStruct).typeIdx()
        tText = (p.getRef(2) as WasmStruct).typeIdx()
        tBlob = (p.getRef(3) as WasmStruct).typeIdx()
        ALL_LOCK.withLock { ALL.add(this) }
    }

    // ------------------------------------------------------------------ 행

    /** stmt 를 끝까지 step 하며 GC 행으로 수집. @return rc (101=DONE) 와 행 (rc!=DONE 이면 부분 결과). */
    fun collect(st: Int): Pair<Int, List<Array<Any?>>> {
        // 중간에 예외로 빠지면 이 collect 가 쌓은 누적기 단계를 걷는다 — 중첩된 바깥 collect 가 자기 누적기로 계속하도록 (§47)
        val rc = try { x.gcCollect(st) } catch (t: Throwable) { runCatching { x.gcAbort() }; throw t }
        val vec = x.gcTake() as WasmArray
        return rc to List(vec.length()) { decodeRow(vec.getRef(it)) }
    }

    /**
     * 스트리밍 — 같은 wasm step 루프에 호스트 싱크(import `host.sink`)를 typed function ref 로 꽂는다
     * (call_ref). 소비자 [f] 는 `gc_stream` 의 컨텍스트 인자(externref)로 wasm 에 넘어가고, 행마다 싱크의 첫
     * 인자로 그대로 돌아온다 — C 콜백의 `void *pArg` 와 같은 방식이라 ThreadLocal·전역 레지스트리가 없고,
     * 재진입(싱크 안에서 같은 커넥션으로 또 forEach)도 각 호출이 자기 컨텍스트를 들고 다닌다.
     * [f] 가 false 를 반환하면 중단. @return rc (101=DONE, 100=중단, 그 외 오류).
     */
    fun forEach(st: Int, f: (Array<Any?>) -> Boolean): Int =
        x.gcStream(st, RowSink { r -> if (f(decodeRow(r))) 0 else 1 })

    /** UDF/UDAF 인자 argv → 디코드된 값 배열 (wasm 1회 호출로 전 인자). */
    fun args(argc: Int, argv: Int): Array<Any?> = decodeRow(x.gcArgs(argc, argv))

    // ------------------------------------------------------------------ externref 객체 테이블 / 누적기

    fun objPut(o: Any): Int = x.gcObjPut(o)
    fun objGet(h: Int): Any? = unwrapExtern(x.gcObjGet(h))
    fun objDrop(h: Int) = x.gcObjDrop(h)

    /** 브리지 테이블이 쥐고 있는 일시 객체(행 컨텍스트·누적기) 수 (누수 감시용, 등록 UDF 제외). */
    fun liveObjects(): Int = x.gcObjLive()

    /**
     * UDF 객체를 이 child 의 테이블에 넣고 핸들을 돌려준다 — `sqlite3_create_function` 의 user_data 로 쓴다 (§19).
     * 슬롯은 sqlite 가 xDestroy 를 부를 때(교체·삭제·close·등록 실패) 브리지가 비운다.
     */
    fun fnPut(udf: JvmCallbacks.Udf): Int = x.gcFnPut(udf)

    /** 가상 테이블 모듈·테이블 객체도 같은 "등록" 슬롯 (§30) — 해제는 sqlite 의 소멸자 / xDisconnect·xDestroy. */
    fun fnPutObject(o: Any): Int = x.gcFnPut(o)

    /** 이 child 에 등록돼 있는 UDF 수. */
    fun liveFunctions(): Int = x.gcFnLive()

    fun aggGet(ctx: Int): Any? = unwrapExtern(x.gcAggGet(ctx))
    fun aggSet(ctx: Int, o: Any): Boolean = x.gcAggSet(ctx, o) != 0
    fun aggTake(ctx: Int): Any? = unwrapExtern(x.gcAggTake(ctx))

    // ------------------------------------------------------------------ 디코드

    fun decodeRow(r: Any?): Array<Any?> {
        val a = r as WasmArray
        return Array(a.length()) { decodeValue(a.getRef(it)) }
    }

    /** GC 값 → storage class 그대로 (Long/Double/String/ByteArray/null) — [SqliteRow] 와 동일 규약. */
    fun decodeValue(v: Any?): Any? = when (v) {
        null -> null
        is WasmI31Ref -> ((v.value() shl 1) shr 1).toLong()   // endive 는 31비트로 마스킹 → 부호 확장
        is WasmStruct -> when (v.typeIdx()) {
            tInt -> v.field(0)
            tReal -> Double.fromBits(v.field(0))
            tText -> String(bytes(v.fieldRef(1) as WasmArray, v.field(0).toInt()), Charsets.UTF_8)
            tBlob -> bytes(v.fieldRef(0) as WasmArray, v.field(1).toInt())
            else -> error("알 수 없는 GC struct typeIdx=${v.typeIdx()}")
        }
        else -> error("알 수 없는 GC 값: ${v.javaClass.name}")
    }

    companion object {
        /** 진단/테스트용 — 살아 있는 모든 브리지(약참조). */
        private val ALL_LOCK = java.util.concurrent.locks.ReentrantLock()
        private val ALL: MutableSet<GcBridge> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())   // guarded by ALL_LOCK

        /** 모든 브리지의 externref 테이블에 남은 객체 수 합 — 누적기 누수 검사용. */
        fun totalLiveObjects(): Int = ALL_LOCK.withLock { ALL.sumOf { it.liveObjects() } }

        /** `gc_stream` 컨텍스트로 wasm 을 왕복하는 소비자. */
        internal fun interface RowSink {
            fun accept(row: Any?): Int
        }

        /** import `host.sink` 본체 — 컨텍스트(= [forEach] 가 넘긴 [RowSink])로 행 1개 전달. 반환 비0 = 중단. */
        internal fun dispatchSink(ctx: Any?, row: Any?): Int =
            (unwrapExtern(ctx) as? RowSink ?: error("host.sink 컨텍스트가 RowSink 가 아님: $ctx")).accept(row)

        private fun unwrapExtern(o: Any?): Any? = if (o is WasmExternRef && o.isObjectRef) o.objectValue() else o

        /**
         * $words(8바이트/원소 LE 패킹) → 정확히 [len] 바이트. endive [WasmArray] 는 원소를 `long[]` 로 들고
         * [WasmArray.elements] 로 그 배열을 그대로 내준다 → 원소별 `get(i)` 호출 대신 LongBuffer 벌크 복사 1회 (§18).
         */
        fun bytes(w: WasmArray, len: Int): ByteArray {
            val out = ByteArray(len)
            val full = len ushr 3
            val el = w.elements()
            ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).asLongBuffer().put(el, 0, full)
            val rem = len and 7
            if (rem != 0) {
                val tail = el[full]
                val base = full shl 3
                for (k in 0 until rem) out[base + k] = (tail ushr (k shl 3)).toByte()
            }
            return out
        }
    }
}

package org.example.sqlite.core

import org.example.sqlite.lowlevel.*

import java.math.BigDecimal
import java.math.BigInteger

/*
 * 자바/코틀린 람다로 SQL 함수를 정의하는 표면 (스칼라 / 집계 UDAF / 윈도우).
 *
 * 인자 디코드와 그룹별 누적기 보관은 WasmGC 브리지([GcBridge])가 맡는다:
 *  - 인자: argv(sqlite3_value**) 를 wasm 안에서 한 번에 GC 배열로 만들어 넘김 (인자당 export 왕복 없음)
 *  - 누적기: sqlite3_aggregate_context 의 4바이트엔 핸들만, 실제 Java 객체는 브리지의 externref 테이블이
 *    쥔다. 그룹이 끝나면(xFinal) 슬롯을 비워 JVM GC 가 회수한다 — HashMap<ctx, acc> 수동 관리 없음.
 *
 * 콜백은 그 문장을 실행 중인 스레드(커넥션 워커의 caller)에서 돈다. 람다가 던진 예외는
 * sqlite3_result_error 로 바뀌어 그 SQL 문장이 오류로 끝난다 (예외가 wasm 프레임을 관통하지 않음).
 */

/** 스칼라 함수. 반환값 매핑: null/Long·Int·Short·Byte/Boolean/Double·Float/String/ByteArray/BigDecimal·BigInteger(텍스트). */
fun interface SqlScalarFunction {
    fun apply(args: SqliteArgs): Any?
}

/** 그룹 시작 시 누적기 생성 (행이 0개인 그룹은 init → finish 만 호출 — SQL 의 count()=0 같은 경우). */
fun interface SqlAggInit<A> {
    fun init(): A
}

/** 행 1개 반영. 새 누적기를 반환 (가변 객체면 그대로 반환해도 됨 — 불변 누적기도 지원하려는 형태). */
fun interface SqlAggStep<A> {
    fun step(acc: A, args: SqliteArgs): A
}

/** 누적기 → 결과값 (매핑은 [SqlScalarFunction] 과 동일). */
fun interface SqlAggFinish<A> {
    fun finish(acc: A): Any?
}

/** 집계 함수 정의 — [SqliteConnection.createAggregate] 에 넘긴다. */
class SqlAggregate<A>(
    val init: SqlAggInit<A>,
    val step: SqlAggStep<A>,
    val finish: SqlAggFinish<A>,
    /** 윈도우 함수용 (null 이면 일반 집계). 프레임에서 빠지는 행을 되돌린다. */
    val inverse: SqlAggStep<A>? = null,
    /** 윈도우 함수의 현재 값 (기본 = [finish] 를 누적기 소모 없이 호출). */
    val value: SqlAggFinish<A>? = null,
)

/** UDF 인자 — 값은 storage class 그대로 (Long/Double/String/ByteArray/null), 접근자는 [SqliteRow] 와 같은 변환 규약. */
open class SqliteArgs internal constructor(private val values: Array<Any?>) {
    val size: Int get() = values.size
    fun value(i: Int): Any? = values[i]
    fun isNull(i: Int): Boolean = values[i] == null
    fun getLong(i: Int): Long = when (val v = values[i]) {
        null -> 0L
        is Long -> v
        is Double -> v.toLong()
        is String -> v.trim().toLongOrNull() ?: v.trim().toDoubleOrNull()?.toLong() ?: 0L
        else -> 0L
    }
    fun getInt(i: Int): Int = getLong(i).toInt()
    fun getDouble(i: Int): Double = when (val v = values[i]) {
        null -> 0.0
        is Long -> v.toDouble()
        is Double -> v
        is String -> v.trim().toDoubleOrNull() ?: 0.0
        else -> 0.0
    }
    fun getText(i: Int): String? = when (val v = values[i]) {
        null -> null
        is String -> v
        is ByteArray -> String(v, Charsets.UTF_8)
        else -> v.toString()
    }
    fun getBlob(i: Int): ByteArray? = when (val v = values[i]) {
        null -> null
        is ByteArray -> v
        is String -> v.toByteArray(Charsets.UTF_8)
        else -> v.toString().toByteArray(Charsets.UTF_8)
    }
    override fun toString(): String = values.joinToString(prefix = "(", postfix = ")") {
        if (it is ByteArray) "blob(${it.size}B)" else it.toString()
    }
}

/** 람다 → helpers.c 콜백 어댑터. 누적기는 브리지 externref 테이블에 산다. */
internal class LambdaUdf(
    private val scalar: SqlScalarFunction?,
    private val agg: SqlAggregate<Any?>?,
) : JvmCallbacks.Udf {

    val isScalar: Boolean get() = scalar != null

    override fun xFunc(env: CallbackEnv, ctx: Int, argc: Int, argv: Int) = guarded(env, ctx) {
        env.result(ctx, scalar!!.apply(SqliteArgs(env.gc.args(argc, argv))))
    }

    override fun xStep(env: CallbackEnv, ctx: Int, argc: Int, argv: Int) = guarded(env, ctx) {
        val a = agg!!
        val gc = env.gc
        val cur = gc.aggGet(ctx)
        val acc = if (cur == null) a.init.init() else unbox(cur)
        val next = a.step.step(acc, SqliteArgs(gc.args(argc, argv)))
        if (cur == null || next !== acc) {
            if (!gc.aggSet(ctx, box(next))) env.resultError(ctx, "out of memory (aggregate_context)")
        }
    }

    override fun xInverse(env: CallbackEnv, ctx: Int, argc: Int, argv: Int) = guarded(env, ctx) {
        val a = agg!!
        val gc = env.gc
        val acc = gc.aggGet(ctx)?.let(::unbox) ?: a.init.init()
        val next = a.inverse!!.step(acc, SqliteArgs(gc.args(argc, argv)))
        if (!gc.aggSet(ctx, box(next))) env.resultError(ctx, "out of memory (aggregate_context)")   // 조용히 틀린 값을 내지 않게 (§48)
    }

    override fun xValue(env: CallbackEnv, ctx: Int) = guarded(env, ctx) {
        val a = agg!!
        val acc = env.gc.aggGet(ctx)?.let(::unbox) ?: a.init.init()
        env.result(ctx, (a.value ?: a.finish).finish(acc))
    }

    override fun xFinal(env: CallbackEnv, ctx: Int) {
        val a = agg!!
        // 누적기를 먼저 꺼내 슬롯을 반납한다 — finish 가 던져도 externref 루트는 이미 풀려 있다.
        val taken = env.gc.aggTake(ctx)
        guarded(env, ctx) {
            val acc = if (taken == null) a.init.init() else unbox(taken)
            env.result(ctx, a.finish.finish(acc))
        }
    }

    private inline fun guarded(env: CallbackEnv, ctx: Int, body: () -> Unit) {
        try {
            body()
        } catch (t: Throwable) {
            if (t is VirtualMachineError) throw t
            env.resultError(ctx, t.message ?: t.javaClass.name)
        }
    }

    /** externref null 과 "누적기가 Java null" 을 구분하기 위한 표식. */
    private object NullAcc

    private fun box(v: Any?): Any = v ?: NullAcc
    private fun unbox(v: Any): Any? = if (v === NullAcc) null else v
}

/** 람다 반환값 → sqlite3_result_* */
internal fun CallbackEnv.result(ctx: Int, v: Any?) {
    when (v) {
        null -> resultNull(ctx)
        is Long -> resultLong(ctx, v)
        is Int -> resultLong(ctx, v.toLong())
        is Short -> resultLong(ctx, v.toLong())
        is Byte -> resultLong(ctx, v.toLong())
        is Boolean -> resultLong(ctx, if (v) 1L else 0L)
        is Double -> resultDouble(ctx, v)
        is Float -> resultDouble(ctx, v.toDouble())
        is String -> resultText(ctx, v)
        is ByteArray -> resultBlob(ctx, v)
        is BigInteger -> if (v.bitLength() < 64) resultLong(ctx, v.toLong()) else resultText(ctx, v.toString())
        is BigDecimal -> resultText(ctx, v.toPlainString())
        is CharSequence -> resultText(ctx, v.toString())
        else -> resultText(ctx, v.toString())
    }
}

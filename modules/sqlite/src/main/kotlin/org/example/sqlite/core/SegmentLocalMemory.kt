package org.example.sqlite.core

import run.endive.runtime.ConstantEvaluators
import run.endive.runtime.Instance
import run.endive.runtime.Memory
import run.endive.wasm.types.ActiveDataSegment
import run.endive.wasm.types.DataSegment
import run.endive.wasm.types.PassiveDataSegment

/**
 * 공유 선형 메모리를 다른 모듈(확장)에 import 시킬 때 쓰는 뷰.
 *
 * endive 의 [Memory] 는 data 세그먼트 표를 메모리 객체 하나에 들고 있다 (`initialize` 가 덮어쓰고
 * `memory.init` / `data.drop` 이 그 표를 본다). 그래서 확장 모듈을 같은 메모리 객체로 인스턴스화하면
 * main 모듈의 표(TLS 세그먼트 포함)가 확장의 표로 바뀌어, 다음 pthread spawn 의 `__wasm_init_tls` 가 깨진다.
 * 이 뷰는 세그먼트 표만 자기 것으로 갖고, 바이트 읽기·쓰기·원자 연산은 전부 [base] 로 보낸다.
 */
internal class SegmentLocalMemory(private val base: Memory) : Memory by base {
    private var segments: Array<DataSegment> = emptyArray()

    override fun initialize(instance: Instance?, dataSegments: Array<DataSegment>?) = initialize(instance, dataSegments, 0)

    override fun initialize(instance: Instance?, dataSegments: Array<DataSegment>?, memoryIndex: Int) {
        segments = dataSegments?.copyOf() ?: emptyArray()
        for (s in segments) {
            // PIC side module 의 data 는 passive (`__wasm_init_memory` 가 __memory_base 로 복사) — active 가 있으면 그대로 쓴다.
            if (s is ActiveDataSegment && s.index() == memoryIndex.toLong()) {
                val off = ConstantEvaluators.computeConstantValue(instance, s.offsetInstructions())[0].toInt()
                base.write(off, s.data(), 0, s.data().size)
            }
        }
    }

    override fun initPassiveSegment(segmentId: Int, dest: Int, offset: Int, size: Int) =
        base.write(dest, segments[segmentId].data(), offset, size)

    // Kotlin 의 `by` 는 Java 인터페이스의 default 메서드를 위임하지 않는다 — 원자 연산 등은 직접 넘긴다.
    override fun atomicFence() = base.atomicFence()
    override fun atomicWait(addr: Int, expected: Int, timeout: Long): Int = base.atomicWait(addr, expected, timeout)
    override fun atomicWait(addr: Int, expected: Long, timeout: Long): Int = base.atomicWait(addr, expected, timeout)
    override fun atomicNotify(addr: Int, maxThreads: Int): Int = base.atomicNotify(addr, maxThreads)
    override fun atomicReadInt(addr: Int): Int = base.atomicReadInt(addr)
    override fun atomicReadLong(addr: Int): Long = base.atomicReadLong(addr)
    override fun atomicReadShort(addr: Int): Short = base.atomicReadShort(addr)
    override fun atomicReadByte(addr: Int): Byte = base.atomicReadByte(addr)
    override fun atomicWriteInt(addr: Int, value: Int) = base.atomicWriteInt(addr, value)
    override fun atomicWriteLong(addr: Int, value: Long) = base.atomicWriteLong(addr, value)
    override fun atomicWriteShort(addr: Int, value: Short) = base.atomicWriteShort(addr, value)
    override fun atomicWriteByte(addr: Int, value: Byte) = base.atomicWriteByte(addr, value)
    override fun atomicAddInt(addr: Int, delta: Int): Int = base.atomicAddInt(addr, delta)
    override fun atomicAndInt(addr: Int, mask: Int): Int = base.atomicAndInt(addr, mask)
    override fun atomicOrInt(addr: Int, mask: Int): Int = base.atomicOrInt(addr, mask)
    override fun atomicXorInt(addr: Int, mask: Int): Int = base.atomicXorInt(addr, mask)
    override fun atomicXchgInt(addr: Int, value: Int): Int = base.atomicXchgInt(addr, value)
    override fun atomicCmpxchgInt(addr: Int, expected: Int, replacement: Int): Int = base.atomicCmpxchgInt(addr, expected, replacement)
    override fun atomicAddLong(addr: Int, delta: Long): Long = base.atomicAddLong(addr, delta)
    override fun atomicAndLong(addr: Int, mask: Long): Long = base.atomicAndLong(addr, mask)
    override fun atomicOrLong(addr: Int, mask: Long): Long = base.atomicOrLong(addr, mask)
    override fun atomicXorLong(addr: Int, mask: Long): Long = base.atomicXorLong(addr, mask)
    override fun atomicXchgLong(addr: Int, value: Long): Long = base.atomicXchgLong(addr, value)
    override fun atomicCmpxchgLong(addr: Int, expected: Long, replacement: Long): Long = base.atomicCmpxchgLong(addr, expected, replacement)
    override fun atomicAddShort(addr: Int, delta: Short): Short = base.atomicAddShort(addr, delta)
    override fun atomicAndShort(addr: Int, mask: Short): Short = base.atomicAndShort(addr, mask)
    override fun atomicOrShort(addr: Int, mask: Short): Short = base.atomicOrShort(addr, mask)
    override fun atomicXorShort(addr: Int, mask: Short): Short = base.atomicXorShort(addr, mask)
    override fun atomicXchgShort(addr: Int, value: Short): Short = base.atomicXchgShort(addr, value)
    override fun atomicCmpxchgShort(addr: Int, expected: Short, replacement: Short): Short = base.atomicCmpxchgShort(addr, expected, replacement)
    override fun atomicAddByte(addr: Int, delta: Byte): Byte = base.atomicAddByte(addr, delta)
    override fun atomicAndByte(addr: Int, mask: Byte): Byte = base.atomicAndByte(addr, mask)
    override fun atomicOrByte(addr: Int, mask: Byte): Byte = base.atomicOrByte(addr, mask)
    override fun atomicXorByte(addr: Int, mask: Byte): Byte = base.atomicXorByte(addr, mask)
    override fun atomicXchgByte(addr: Int, value: Byte): Byte = base.atomicXchgByte(addr, value)
    override fun atomicCmpxchgByte(addr: Int, expected: Byte, replacement: Byte): Byte = base.atomicCmpxchgByte(addr, expected, replacement)
    override fun writeString(offset: Int, data: String, charSet: java.nio.charset.Charset) = base.writeString(offset, data, charSet)
    override fun writeString(offset: Int, data: String) = base.writeString(offset, data)
    override fun readString(addr: Int, len: Int): String = base.readString(addr, len)
    override fun readString(addr: Int, len: Int, charSet: java.nio.charset.Charset): String = base.readString(addr, len, charSet)
    override fun writeCString(offset: Int, str: String) = base.writeCString(offset, str)
    override fun writeCString(offset: Int, str: String, charSet: java.nio.charset.Charset) = base.writeCString(offset, str, charSet)
    override fun readCString(addr: Int, charSet: java.nio.charset.Charset): String = base.readCString(addr, charSet)
    override fun readCString(addr: Int): String = base.readCString(addr)
    override fun write(addr: Int, data: ByteArray) = base.write(addr, data)
    override fun readI32(addr: Int): Long = base.readI32(addr)
    override fun readU32(addr: Int): Long = base.readU32(addr)
    override fun readI64(addr: Int): Long = base.readI64(addr)
    override fun readI16(addr: Int): Long = base.readI16(addr)
    override fun readU8(addr: Int): Long = base.readU8(addr)
    override fun readI8(addr: Int): Long = base.readI8(addr)
    override fun copy(dest: Int, src: Int, size: Int) = base.copy(dest, src, size)

    override fun drop(segment: Int) { segments[segment] = PassiveDataSegment.EMPTY }
}

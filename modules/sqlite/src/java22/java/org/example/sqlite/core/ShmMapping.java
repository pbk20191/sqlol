package org.example.sqlite.core;

import org.jspecify.annotations.NullMarked;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * {@code -shm} region 쌍 하나의 파일 매핑 — BUILD §39 Multi-Release JAR 의 <b>Java 22+ 판</b>: 쌍마다 {@link Arena#ofShared()},
 * {@link #release()} 가 닫아 즉시 푼다 (풀린 뒤 접근은 {@code IllegalStateException}). {@code asByteBuffer()} 는 일반
 * {@code DirectByteBuffer} 라 DIRECT 페이지와 같은 클래스 (§32 C2 교훈).
 */
@NullMarked
final class ShmMapping {
    private final Arena arena;
    private final ByteBuffer buffer;
    private boolean released;

    private ShmMapping(Arena arena, ByteBuffer buffer) {
        this.arena = arena;
        this.buffer = buffer;
    }

    static ShmMapping map(FileChannel ch, long pos, long size) throws IOException {
        Arena a = Arena.ofShared();
        try {
            return new ShmMapping(a, ch.map(FileChannel.MapMode.READ_WRITE, pos, size, a).asByteBuffer());
        } catch (Throwable t) {
            a.close();
            throw t;
        }
    }

    ByteBuffer buffer() {
        return buffer;
    }

    synchronized boolean release() {
        if (!released) {
            arena.close();
            released = true;
        }
        return true;
    }

    static boolean immediateRelease() {
        return true;
    }
}

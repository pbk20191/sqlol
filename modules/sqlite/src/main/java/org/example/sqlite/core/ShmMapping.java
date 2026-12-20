package org.example.sqlite.core;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * {@code -shm} region 쌍 하나의 파일 매핑 (§32, §34) — BUILD §39 Multi-Release JAR 의 <b>Java 21 기본본</b>.
 * <p>
 * 매핑은 <b>즉시</b> 풀어야 한다: Windows 는 매핑이 남은 파일을 자를 수 없어 다음 연결의 DMS 절단이 실패하고, POSIX 에서도
 * 네이티브가 지운 {@code -shm}(옛 inode)을 쥐게 된다. Java 21 엔 공개 API 가 없어 {@code sun.misc.Unsafe.invokeCleaner}
 * (21 에선 경고·폐기 예정 표시 없음, {@code jdk.unsupported})를 쓴다. 없으면 (jlink 런타임 등) GC 에 맡기고 {@link #release()} 가
 * false — 호출측은 절단 대신 0 채우기로 대체한다 ({@code HostFiles.dmsAttach}).
 * Java 22+ 는 {@code META-INF/versions/22} 의 같은 이름 클래스({@code Arena})가 로드되어 Unsafe 를 부르지 않는다.
 * <p>
 * 주의: 풀린 뒤 버퍼에 닿으면 22+ 는 예외지만 여기(Unsafe)는 프로세스 오류다. 호출측({@code WalIndexShm})은 페이지를 먼저 되돌리고,
 * 그 쌍을 쓰는 연결이 없을 때만 (마지막 사용자의 unmap / 런타임 close) 부른다.
 */
@NullMarked
final class ShmMapping {
    private static final @Nullable MethodHandle INVOKE_CLEANER = findInvokeCleaner();

    private final ByteBuffer buffer;
    private boolean released;

    private ShmMapping(ByteBuffer buffer) {
        this.buffer = buffer;
    }

    static ShmMapping map(FileChannel ch, long pos, long size) throws IOException {
        return new ShmMapping(ch.map(FileChannel.MapMode.READ_WRITE, pos, size));
    }

    ByteBuffer buffer() {
        return buffer;
    }

    /** 즉시 풀었으면 true (멱등). false = GC 에 맡김. */
    synchronized boolean release() {
        if (released) return true;
        MethodHandle h = INVOKE_CLEANER;
        if (h == null) return false;
        try {
            h.invokeExact(buffer);
            released = true;
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 이 JVM 에서 즉시 해제가 되는가 (진단·테스트). */
    static boolean immediateRelease() {
        return INVOKE_CLEANER != null;
    }

    private static @Nullable MethodHandle findInvokeCleaner() {
        try {
            Class<?> c = Class.forName("sun.misc.Unsafe");
            Field f = c.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            Object unsafe = f.get(null);
            return MethodHandles.lookup()
                    .findVirtual(c, "invokeCleaner", MethodType.methodType(void.class, ByteBuffer.class))
                    .bindTo(unsafe)
                    .asType(MethodType.methodType(void.class, ByteBuffer.class));
        } catch (Throwable t) {
            return null;
        }
    }
}

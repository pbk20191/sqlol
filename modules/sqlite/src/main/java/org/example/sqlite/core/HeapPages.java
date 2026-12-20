package org.example.sqlite.core;

import org.jspecify.annotations.NullMarked;

/**
 * JVM 힙 linear memory 페이지 ({@link LinearMemory#HEAP}) — BUILD §39 Multi-Release JAR 의 <b>Java 21 기본본</b>.
 * <p>
 * Java 21 은 {@code byte[]} 뷰 VarHandle 의 int/long 원자 연산이 된다 (22 부터 막힘, §25) → {@link ArrayPage}.
 * Java 22+ 는 {@code META-INF/versions/22} 의 같은 이름 클래스가 로드되어 {@code SegmentPage.heap()} (힙 {@code long[]} 세그먼트) 을 쓴다.
 */
@NullMarked
final class HeapPages {
    private HeapPages() {}

    static PageAllocator heap() {
        return ArrayPage.allocator();
    }
}

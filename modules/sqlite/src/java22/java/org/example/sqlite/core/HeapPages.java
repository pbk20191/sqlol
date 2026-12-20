package org.example.sqlite.core;

import org.jspecify.annotations.NullMarked;

/** {@link LinearMemory#HEAP} 페이지 — BUILD §39 Multi-Release JAR 의 <b>Java 22+ 판</b>: 힙 {@code long[]} 세그먼트 (원자 연산 락 없음). */
@NullMarked
final class HeapPages {
    private HeapPages() {}

    static PageAllocator heap() {
        return SegmentPage.heap();
    }
}

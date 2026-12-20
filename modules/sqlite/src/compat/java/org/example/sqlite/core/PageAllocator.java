package org.example.sqlite.core;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** {@link PagedMemory} 가 새 페이지(초기·grow)를 만들 때 쓰는 백엔드 선택. */
@NullMarked
public interface PageAllocator {
    /** 0 으로 채워진 새 64KiB 페이지. */
    Page allocate();

    /** 이 allocator 의 페이지가 진짜 원자 연산을 하는가 — false 면 공유 메모리에 쓸 수 없다. */
    boolean atomic();
}

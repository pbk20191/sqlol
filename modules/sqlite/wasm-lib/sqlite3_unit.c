/*
 * sqlite3_unit.c — SQLite 아말감 + 아말감 안쪽 구조체가 필요한 작은 export (BUILD.md §27).
 * 두 빌드(스레드 / 스레드 없는 전문화)가 같은 번역 단위를 쓴다.
 */
#include "sqlite3.c"
#include <stddef.h>

/* sqlite3.u1.isInterrupted 의 바이트 오프셋. 스레드 없는 전문화 빌드에선 sqlite3_interrupt export 를 다른 스레드에서
 * 부를 수 없다 (인스턴스 하나의 __stack_pointer 를 실행 중인 문장과 같이 씀). 그래서 JVM 이 이 오프셋에 직접 1 을 쓴다. */
__attribute__((export_name("jvm_db_interrupt_offset")))
int jvm_db_interrupt_offset(void) { return (int)offsetof(sqlite3, u1.isInterrupted); }

/* 커넥션별 잠금 페이지 캐시 + 고정 힙 캐시 간 회수 (BUILD.md §54, 실험) */
#include "jvm_pcache.c"

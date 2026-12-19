/*
 * helpers.c — JVM 쪽이 쓰는 libc 심볼 keep-alive + wasm→JVM 콜백 테이블.
 *
 * 콜백 패턴 (BUILD.md §10 ① — sqlite4j sqlite3_helpers.c 와 같은 import/export 이름):
 * extern 선언을 env import 로 박고 주소를 취하는 *Ptr() export 를 두면, LLD 가 그 import 에
 * 타입드 테이블 슬롯을 등재한다. JVM 은 *Ptr() 로 인덱스를 얻어 sqlite3_create_function_v2 등에
 * 함수 포인터로 넘기고, 호출은 env 호스트 함수(JvmVfsRuntime.buildImports)로 들어온다.
 *
 * keep-alive: sqlite3.c 가 참조하지 않는 심볼은 링커 GC 로 제거되어 --export-all 에도 안 잡힌다.
 *  - pthread_detach: JVM 발 워커 detached 전환 (§9.1 — 종료 동기화는 JVM Thread.join).
 */
#include <stdint.h>
#include "sqlite3.h"

#ifndef SQLOL_SINGLE_THREAD   /* 스레드 없는 전문화 빌드(§27)엔 pthread 가 필요 없다 */
#include <pthread.h>
__attribute__((used)) void *sqlite_jvm_keepalive[] = {
    (void *)&pthread_detach,
};
#endif

#define JVM_IMPORT(name) __attribute__((__import_module__("env"), __import_name__(#name)))
#define PTR_EXPORT(name) void *name##Ptr(void) { return (void *)&name; }

/* ---- UDF (스칼라/집계/윈도) — user_data 디스패치 (BUILD.md §19) ----
 * user_data = WasmGC 브리지 $objs 테이블 핸들 (그 커넥션 child 의 테이블, 값 = Java Udf 객체).
 * 트램펄린은 같은 합성 모듈의 브리지 함수(gc_udf_call)로 바로 넘긴다 — 브리지가 user_data 로 Udf 객체를 꺼내
 * 이 child 의 CallbackEnv 와 함께 호스트에 externref 로 전달. 런타임 전역 맵·락·sqlite3_user_data export 왕복이 없다.
 * (UDF 는 등록한 커넥션의 child 에서만 실행된다 — sorter 보조 스레드는 비교만 하므로 콜레이션은 아래 기존 경로.) */
#define GC_IMPORT(name) __attribute__((__import_module__("gc"), __import_name__(#name)))
extern void gc_udf_call(int kind, sqlite3_context *ctx, int argc, sqlite3_value **argv) GC_IMPORT(gc_udf_call);
extern void gc_udf_destroy(int handle) GC_IMPORT(gc_udf_destroy);

static void xFunc(sqlite3_context *ctx, int argc, sqlite3_value **argv) { gc_udf_call(0, ctx, argc, argv); }
PTR_EXPORT(xFunc)

static void xStep(sqlite3_context *ctx, int argc, sqlite3_value **argv) { gc_udf_call(1, ctx, argc, argv); }
PTR_EXPORT(xStep)

static void xFinal(sqlite3_context *ctx) { gc_udf_call(2, ctx, 0, 0); }
PTR_EXPORT(xFinal)

static void xValue(sqlite3_context *ctx) { gc_udf_call(3, ctx, 0, 0); }
PTR_EXPORT(xValue)

static void xInverse(sqlite3_context *ctx, int argc, sqlite3_value **argv) { gc_udf_call(4, ctx, argc, argv); }
PTR_EXPORT(xInverse)

static void xDestroy(void *userData) { gc_udf_destroy((int)(intptr_t)userData); }
PTR_EXPORT(xDestroy)

/* ---- 콜레이션 (주의: sorter 보조 스레드에서도 호출될 수 있음 — JVM 쪽 디스패치는 스레드 무관) ---- */
extern int xCompare(void *userData, int len1, const void *s1, int len2, const void *s2) JVM_IMPORT(xCompare);
PTR_EXPORT(xCompare)

extern void xDestroyCollation(void *userData) JVM_IMPORT(xDestroyCollation);
PTR_EXPORT(xDestroyCollation)

/* ---- 커넥션 훅 ---- */
extern int xBusy(void *userData, int nPrev) JVM_IMPORT(xBusy);
PTR_EXPORT(xBusy)

extern int xProgress(void *userData) JVM_IMPORT(xProgress);
PTR_EXPORT(xProgress)

extern int xCommit(void *userData) JVM_IMPORT(xCommit);
PTR_EXPORT(xCommit)

extern void xRollback(void *userData) JVM_IMPORT(xRollback);
PTR_EXPORT(xRollback)

extern void xUpdate(void *userData, int op, const char *dbName, const char *table, sqlite3_int64 rowid) JVM_IMPORT(xUpdate);
PTR_EXPORT(xUpdate)

/* ---- 고정 C 힙 (memsys5, BUILD.md §17) ----
 * SQLite 의 모든 할당(페이지 캐시·lookaside·스키마·VDBE·sorter 버퍼…)을 런타임 시작 때 한 번 잡은
 * nByte 고정 풀 안에서 처리한다 → SQLite 가 공유 선형 메모리를 더 키우지 않는다 (wasm 메모리는 줄지 않음).
 * C 힙은 포인터로 접근되므로 선형 메모리를 벗어날 수 없다. 대신 상한을 고정하고, soft heap limit 에
 * 닿으면 pcache1 이 새 페이지를 할당하지 않고 LRU 를 재활용한다 → 그 미스는 JVM 힙 페이지 캐시(§16)가,
 * sorter 스필은 JVM 힙 임시 저장소(§15)가 받는다.
 * sqlite3_config 는 가변 인자라 JVM 에서 직접 못 부른다 → 래퍼. sqlite3_initialize 전에(=install_jvm_vfs
 * 전에) 1회만. MEMSTATUS=1: soft heap limit 이 사용량 통계를 요구한다. memsys5 는 MEMSTATUS 가 켜져 있으면
 * mem0 뮤텍스만 쓰고 자기 뮤텍스는 따로 안 잡으므로 이중 잠금은 없다. */
#include <stdlib.h>

__attribute__((export_name("jvm_config_fixed_heap")))
int jvm_config_fixed_heap(int nByte, int mnReq) {
    if (nByte <= 0) return SQLITE_MISUSE;
    void *p = malloc((size_t)nByte);
    if (!p) return SQLITE_NOMEM;
    int rc = sqlite3_config(SQLITE_CONFIG_MEMSTATUS, 1);
    if (rc == SQLITE_OK) rc = sqlite3_config(SQLITE_CONFIG_HEAP, p, nByte, mnReq);
    if (rc != SQLITE_OK) free(p);
    return rc;
}

/* ---- 텍스트 포인터+길이 한 번에 (BUILD.md §18) ----
 * JVM 이 TEXT 값 하나를 읽으려면 sqlite3_column_text + sqlite3_column_bytes 두 export 를 불러야 했다
 * (endive export 호출은 인자/결과 long[] 를 매번 만든다). 한 호출로 (길이 << 32) | 포인터 를 돌려준다.
 * 순서는 SQLite 권장대로 text 먼저, bytes 나중 (형 변환이 일어나도 길이가 변환 후 값과 맞는다).
 * NULL 값이면 포인터 0. */
__attribute__((export_name("jvm_column_text")))
long long jvm_column_text(sqlite3_stmt *st, int col) {
    const unsigned char *p = sqlite3_column_text(st, col);
    int n = sqlite3_column_bytes(st, col);
    return ((long long)n << 32) | (unsigned int)(uintptr_t)p;
}

__attribute__((export_name("jvm_value_text")))
long long jvm_value_text(sqlite3_value *v) {
    const unsigned char *p = sqlite3_value_text(v);
    int n = sqlite3_value_bytes(v);
    return ((long long)n << 32) | (unsigned int)(uintptr_t)p;
}

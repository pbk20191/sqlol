/* 런타임 로드 확장 시제품 (§28): libc 없이, sqlite3 API 는 main(child) 의 export 를 import 한다 (SQLITE_CORE 방식).
 *
 * 빌드 (wasi-sdk 33):
 *   clang --target=wasm32-wasip1-threads -pthread -O2 -fPIC -shared -nostdlib -o half.wasm half.c \
 *     -Wl,--no-entry,--shared-memory,--import-memory,--max-memory=2147483648 \
 *     -Wl,--export=sqlite3_half_init -Wl,--unresolved-symbols=import-dynamic
 */
typedef struct sqlite3 sqlite3;
typedef struct sqlite3_context sqlite3_context;
typedef struct sqlite3_value sqlite3_value;
typedef long long sqlite3_int64;
extern int sqlite3_create_function_v2(sqlite3*, const char*, int, int, void*,
    void (*)(sqlite3_context*, int, sqlite3_value**), void (*)(sqlite3_context*, int, sqlite3_value**),
    void (*)(sqlite3_context*), void (*)(void*));
extern sqlite3_int64 sqlite3_value_int64(sqlite3_value*);
extern void sqlite3_result_int64(sqlite3_context*, sqlite3_int64);
static int calls;                       /* 정적 데이터 (data/bss — __memory_base 기준) */
static void half(sqlite3_context *c, int n, sqlite3_value **v) {
    calls++;
    sqlite3_result_int64(c, sqlite3_value_int64(v[0]) / 2);
}
static void ext_calls(sqlite3_context *c, int n, sqlite3_value **v) { sqlite3_result_int64(c, calls); }
int sqlite3_half_init(sqlite3 *db, char **err, const void *api) {
    int rc = sqlite3_create_function_v2(db, "half", 1, 1 /*UTF8*/ | 0x800 /*DETERMINISTIC*/, 0, half, 0, 0, 0);
    if (rc == 0) rc = sqlite3_create_function_v2(db, "ext_calls", 0, 1, 0, ext_calls, 0, 0, 0);
    return rc;
}

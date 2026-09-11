#!/bin/bash
# SQLite 아말감(sqlite3.c/h) → wasm 빌드. autoconf/configure 불필요 (BUILD.md §2).
#
# 산출물 2종:
#   out/sqlite3.wasm        — 단일 커넥션용 (non-threads, THREADSAFE=0) → AOT Sqlite3Module
#   out/sqlite3-jvmvfs.wasm — 다중 커넥션 WAL (wasm32-wasip1-threads + jvm_wasi_sqlite_extension) → AOT JvmVfsModule
#
# 사용: WASI_SDK=/path/to/wasi-sdk-33+ ./build.sh
# 아말감 위치: ../sqlite-amalgamation (공식 배포본 그대로). 갱신은 https://sqlite.org/download.html 의
#   sqlite-amalgamation-XXXXXXX.zip 을 그 폴더에 풀어 교체.
#
# 주의 (BUILD.md 스냅샷의 불변 전제):
#   - --export-all 필수: pthread_create/__indirect_function_table/TLS globals export 가
#     순수 JVM pthread 부트스트랩(§9)의 기반.
#   - threads 링크 플래그(공유메모리/initial/max)는 JvmVfsRuntime 의 MemoryLimits 와 짝.
#   - --growable-table 필수: 없으면 __indirect_function_table 이 min=max 로 고정돼 런타임에
#     함수 슬롯을 추가할 수 없다 (dylink side module 로드 시 elem 세그먼트 자리가 없음).
#   - 타깃 이름은 wasm32-wasip1[-threads] 를 쓴다. wasi-sdk 34 가 구 별칭(wasm32-wasi[-threads])의
#     **sysroot include 디렉터리를 제거**했다 — 드라이버는 별칭을 받지만 <stdio.h> 를 못 찾는다.
set -euxo pipefail

SCRIPT_DIR=$( cd -- "$( dirname -- "${BASH_SOURCE[0]}" )" &> /dev/null && pwd )
SDK="${WASI_SDK:-$HOME/Downloads/wasi-sdk-34.0-arm64-macos}"
CLANG="$SDK/bin/clang"
AMALG="$SCRIPT_DIR/../sqlite-amalgamation"
OUT="$SCRIPT_DIR/out"
mkdir -p "$OUT"

# 기능 정책 (BUILD.md §2): deprecated 비활성 + 실험/디버그 제외 + 안정 기능 전부 활성
FEATURES=(
  -DSQLITE_OMIT_DEPRECATED
  -DSQLITE_ENABLE_FTS3 -DSQLITE_ENABLE_FTS3_PARENTHESIS -DSQLITE_ENABLE_FTS4 -DSQLITE_ENABLE_FTS5
  -DSQLITE_ENABLE_RTREE -DSQLITE_ENABLE_GEOPOLY
  -DSQLITE_ENABLE_MATH_FUNCTIONS -DSQLITE_ENABLE_COLUMN_METADATA
  -DSQLITE_ENABLE_DBSTAT_VTAB -DSQLITE_ENABLE_DBPAGE_VTAB -DSQLITE_ENABLE_STMTVTAB -DSQLITE_ENABLE_BYTECODE_VTAB
  -DSQLITE_ENABLE_NORMALIZE -DSQLITE_ENABLE_PREUPDATE_HOOK -DSQLITE_ENABLE_SESSION
  -DSQLITE_ENABLE_STAT4 -DSQLITE_ENABLE_UPDATE_DELETE_LIMIT
  -DSQLITE_ENABLE_API_ARMOR -DSQLITE_ENABLE_EXPLAIN_COMMENTS -DSQLITE_ENABLE_OFFSET_SQL_FUNC
  -DSQLITE_ENABLE_QPSG -DSQLITE_ENABLE_RBU -DSQLITE_ENABLE_SORTER_REFERENCES
  -DSQLITE_ENABLE_NULL_TRIM -DSQLITE_ENABLE_PERCENTILE -DSQLITE_ENABLE_MEMORY_MANAGEMENT
  -DSQLITE_ENABLE_COLUMN_USED_MASK -DSQLITE_ENABLE_CARRAY
  -DSQLITE_OMIT_LOAD_EXTENSION=1 -DSQLITE_OMIT_SHARED_CACHE
  # 성능 (BUILD.md 후보 ①): 메모리 통계 추적 끄기 → THREADSAFE=1 빌드의 mem0 static mutex 를
  # malloc/free 핫패스에서 제거 (다중 pthread 동시 할당 경합 + uncontended enter/leave 오버헤드 소거).
  # 우리 코드/JDBC 코퍼스가 memory_used/soft_heap_limit/sqlite3_status 를 안 쓰므로 무손실.
  -DSQLITE_DEFAULT_MEMSTATUS=0
)

# ── ① 단일 커넥션용 (non-threads) ─────────────────────────────────────────────
"$CLANG" --target=wasm32-wasip1 -O2 -c "$AMALG/sqlite3.c" -o "$OUT/sqlite3-full.o" \
  -I"$AMALG" -DSQLITE_THREADSAFE=0 "${FEATURES[@]}"
"$CLANG" --target=wasm32-wasip1 -O2 -mexec-model=reactor \
  -o "$OUT/sqlite3.wasm" "$OUT/sqlite3-full.o" \
  -Wl,--export-all,--allow-undefined

# ── ② 다중 커넥션 WAL (threads + jvm_wasi_sqlite_extension) ─────────────────
#   우리 C 는 jvm_wasi_sqlite_extension.c 하나 — **표준 sqlite 확장 형태**의 VFS 다
#   (ext/misc/memvfs.c 와 같은 `sqlite3_<name>_init` 진입점).
#     - helpers.c 제거 (2026-09-07): pthread_detach keep-alive 는 아래 `-u,pthread_detach`,
#       콜백 13종은 CallbackShim 이 합성하는 코드 0줄 shim (C 없음, 그대로 유지)
#   `-DSQLITE_CORE` 필수: 정적 링크 확장이므로 sqlite3_api 간접층을 쓰지 않는다
#   (OMIT_LOAD_EXTENSION 에서 auto_extension 이 넘기는 pThunk 가 0 이다 — sqlite3.c 실측).
"$CLANG" --target=wasm32-wasip1-threads -pthread -O2 -c "$AMALG/sqlite3.c" -o "$OUT/sqlite3-ts.o" \
  -I"$AMALG" -DSQLITE_THREADSAFE=1 "${FEATURES[@]}"
"$CLANG" --target=wasm32-wasip1-threads -pthread -O2 -DSQLITE_CORE \
  -c "$SCRIPT_DIR/jvm_wasi_sqlite_extension.c" -o "$OUT/jvm_wasi_sqlite_extension.o" -I"$AMALG"
"$CLANG" --target=wasm32-wasip1-threads -pthread -mexec-model=reactor \
  -o "$OUT/sqlite3-jvmvfs.wasm" "$OUT/sqlite3-ts.o" "$OUT/jvm_wasi_sqlite_extension.o" \
  -Wl,--shared-memory,--import-memory,--export-all,--allow-undefined,--growable-table,-u,pthread_detach,--initial-memory=33554432,--max-memory=2147483648

ls -la "$OUT"/*.wasm
echo "다음 단계: out/*.wasm 을 ../chicory-aot/ 로 복사 후 gradle 빌드(AOT 자동 재생성) + 전체 테스트"

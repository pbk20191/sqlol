#!/bin/bash
# SQLite 아말감(sqlite3.c/h) → wasm 빌드. autoconf/configure 불필요 (BUILD.md §2).
#
# 산출물 1종 (2026-12: 단일 커넥션용 non-threads 변형과 별도 브리지 모듈 제거):
#   ../chicory-aot/sqlite3-jvm.wasm — wasm32-wasi-threads SQLite + os_jvm VFS + helpers
#                                     + WasmGC 브리지(gc-bridge/*.wat) 합성 → AOT JvmVfsModule
#
# 사용: WASI_SDK=/path/to/wasi-sdk-33+ WASM_MERGE=/path/to/binaryen/bin/wasm-merge ./build.sh
# 아말감 위치: ../sqlite-amalgamation (공식 배포본 그대로). 갱신은 https://sqlite.org/download.html 의
#   sqlite-amalgamation-XXXXXXX.zip 을 그 폴더에 풀어 교체.
#
# 주의 (BUILD.md 스냅샷의 불변 전제):
#   - --export-all 필수: pthread_create/__indirect_function_table/TLS globals export 가
#     순수 JVM pthread 부트스트랩(§9)의 기반.
#   - threads 링크 플래그(공유메모리/initial/max)는 JvmVfsRuntime 의 MemoryLimits 와 짝.
set -euxo pipefail

SCRIPT_DIR=$( cd -- "$( dirname -- "${BASH_SOURCE[0]}" )" &> /dev/null && pwd )
SDK="${WASI_SDK:-$HOME/Downloads/wasi-sdk-33.0-arm64-macos}"
CLANG="$SDK/bin/clang"
WASM_MERGE="${WASM_MERGE:-wasm-merge}"   # binaryen version_130+ (GC + threads + multi-memory)
WASM_TOOLS="${WASM_TOOLS:-wasm-tools}"   # cargo install wasm-tools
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
  # 고정 C 힙 옵션 (BUILD.md §17): memsys5 를 컴파일해 두고, SqliteOptions.fixedHeapMiB 를 줄 때만
  # 런타임에 SQLITE_CONFIG_HEAP 로 켠다 (helpers.c jvm_config_fixed_heap). 안 주면 지금처럼 dlmalloc.
  -DSQLITE_ENABLE_MEMSYS5
)

# ── ② 다중 커넥션 WAL (threads + os_jvm VFS + helpers keep-alive) ───────────
"$CLANG" --target=wasm32-wasi-threads -pthread -O2 -c "$SCRIPT_DIR/sqlite3_unit.c" -o "$OUT/sqlite3-ts.o" \
  -I"$AMALG" -DSQLITE_THREADSAFE=1 "${FEATURES[@]}"
"$CLANG" --target=wasm32-wasi-threads -pthread -O2 -c "$SCRIPT_DIR/os_jvm.c" -o "$OUT/os_jvm.o" \
  -I"$AMALG"
"$CLANG" --target=wasm32-wasi-threads -pthread -O2 -c "$SCRIPT_DIR/helpers.c" -o "$OUT/helpers.o" \
  -I"$AMALG"
# 정적 링크 확장 (BUILD.md §29): shell.c 의 ext/misc + uuid/csv → 한 번역 단위, 커넥션마다 jvm_register_extensions 로 켠다
"$SCRIPT_DIR/ext/gen_ext_misc.sh" "$AMALG/shell.c" "$OUT/ext_misc.c"
"$CLANG" --target=wasm32-wasi-threads -pthread -O2 -c "$OUT/ext_misc.c" -o "$OUT/ext_misc.o" -I"$AMALG"
"$CLANG" --target=wasm32-wasi-threads -pthread -mexec-model=reactor \
  -o "$OUT/sqlite3-jvmvfs.wasm" "$OUT/sqlite3-ts.o" "$OUT/os_jvm.o" "$OUT/helpers.o" "$OUT/ext_misc.o" \
  -Wl,--shared-memory,--import-memory,--export-memory,--export-all,--allow-undefined,--growable-table,--initial-memory=4194304,--max-memory=2147483648

# ── ③ WasmGC 브리지(WAT) 를 합성 → 단일 모듈 ───────────────────────────────
# clang 은 WasmGC 를 못 내므로 GC 쪽은 손으로 쓴 WAT. "sqlite" 이름으로 위 모듈의 export(sqlite3_*)를
# 브리지 import 에 연결해 한 모듈로 합친다 (브리지 함수가 각 pthread child 인스턴스 안에서 직접 돈다).
"$WASM_TOOLS" parse "$SCRIPT_DIR/gc-bridge/sqlite_gc_bridge.wat" -o "$OUT/gc-bridge.wasm"
"$WASM_MERGE" "$OUT/sqlite3-jvmvfs.wasm" sqlite "$OUT/gc-bridge.wasm" gc --all-features \
  -o "$SCRIPT_DIR/../chicory-aot/sqlite3-jvm.wasm"
"$WASM_TOOLS" validate --features all "$SCRIPT_DIR/../chicory-aot/sqlite3-jvm.wasm"

# ── ④ 커넥션별 메모리 모드 전문화 (BUILD.md §27): 스레드 없음 ───────────────────────
#   wasm32-wasip1 + SQLITE_THREADSAFE=0 + 비공유 메모리 → 원자 연산·뮤텍스·thread-spawn 없음.
#   커넥션 하나 = 런타임(메모리) 하나라 그 메모리를 동시에 쓰는 스레드가 없다 (main 인스턴스에서 직접 실행).
"$CLANG" --target=wasm32-wasip1 -O2 -c "$SCRIPT_DIR/sqlite3_unit.c" -o "$OUT/sqlite3-st.o" \
  -I"$AMALG" -DSQLITE_THREADSAFE=0 -DSQLITE_MAX_WORKER_THREADS=0 "${FEATURES[@]}"
"$CLANG" --target=wasm32-wasip1 -O2 -c "$SCRIPT_DIR/os_jvm.c" -o "$OUT/os_jvm-st.o" -I"$AMALG"
"$CLANG" --target=wasm32-wasip1 -O2 -c "$SCRIPT_DIR/helpers.c" -o "$OUT/helpers-st.o" -I"$AMALG" -DSQLOL_SINGLE_THREAD
"$CLANG" --target=wasm32-wasip1 -O2 -c "$OUT/ext_misc.c" -o "$OUT/ext_misc-st.o" -I"$AMALG"   # §29 같은 확장
"$CLANG" --target=wasm32-wasip1 -mexec-model=reactor \
  -o "$OUT/sqlite3-jvmvfs-st.wasm" "$OUT/sqlite3-st.o" "$OUT/os_jvm-st.o" "$OUT/helpers-st.o" "$OUT/ext_misc-st.o" \
  -Wl,--import-memory,--export-memory,--export-all,--allow-undefined,--initial-memory=4194304,--max-memory=2147483648
sed 's/(memory $heap 64 32768 shared)/(memory $heap 64 32768)/' "$SCRIPT_DIR/gc-bridge/sqlite_gc_bridge.wat" > "$OUT/gc-bridge-st.wat"
"$WASM_TOOLS" parse "$OUT/gc-bridge-st.wat" -o "$OUT/gc-bridge-st.wasm"
"$WASM_MERGE" "$OUT/sqlite3-jvmvfs-st.wasm" sqlite "$OUT/gc-bridge-st.wasm" gc --all-features \
  -o "$OUT/sqlite3-jvm-st-core.wasm"
# 호환 export: JVM 쪽은 두 모듈을 같은 export 래퍼(JvmVfsModule_ModuleExports — 이름으로 찾는다)로 쓴다.
# 스레드 빌드에만 있는 export(pthread_*, TLS 전역 등)를 이름만 같은 stub 으로 채운다 (부르면 unreachable — 전문화 런타임은 안 부른다).
"$WASM_TOOLS" print "$SCRIPT_DIR/../chicory-aot/sqlite3-jvm.wasm" | grep -oE '\(export "[^"]+" \((func|global)' | sort -u > "$OUT/exp-ts.txt"
"$WASM_TOOLS" print "$OUT/sqlite3-jvm-st-core.wasm" | grep -oE '\(export "[^"]+" \((func|global)' | sort -u > "$OUT/exp-st.txt"
{
  echo '(module'
  comm -23 "$OUT/exp-ts.txt" "$OUT/exp-st.txt" | awk -F'"' '{
    if ($3 ~ /func/) printf "  (func (export \"%s\") unreachable)\n", $2;
    else printf "  (global (export \"%s\") i32 (i32.const 0))\n", $2;
  }'
  echo ')'
} > "$OUT/compat-st.wat"
"$WASM_TOOLS" parse "$OUT/compat-st.wat" -o "$OUT/compat-st.wasm"
"$WASM_MERGE" "$OUT/sqlite3-jvm-st-core.wasm" main "$OUT/compat-st.wasm" compat --all-features \
  -o "$SCRIPT_DIR/../chicory-aot/sqlite3-jvm-st.wasm"
"$WASM_TOOLS" validate --features all "$SCRIPT_DIR/../chicory-aot/sqlite3-jvm-st.wasm"

ls -la "$SCRIPT_DIR/../chicory-aot/sqlite3-jvm.wasm" "$SCRIPT_DIR/../chicory-aot/sqlite3-jvm-st.wasm"
echo "다음 단계: gradle 빌드(AOT 자동 재생성) + 전체 테스트"

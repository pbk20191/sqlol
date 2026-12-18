#!/usr/bin/env bash
# WasmGC 브리지(WAT) → chicory-aot/sqlite-gc-bridge.wasm
# 필요: wasm-tools (cargo install wasm-tools) — GC/typed-funcref/multi-memory/threads 를 지원하는 어셈블러.
# (wabt/binaryen 구버전은 GC 최종 인코딩을 못 읽으므로 wasm-tools 를 쓴다.)
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
out="$here/../../chicory-aot/sqlite-gc-bridge.wasm"
wasm-tools parse "$here/sqlite_gc_bridge.wat" -o "$out"
wasm-tools validate --features all "$out"
echo "wrote $out ($(wc -c <"$out") bytes)"

#!/bin/bash
# 정적 링크 확장(BUILD.md §29) 한 덩어리 생성: shell.c 에 들어 있는 ext/misc 소스(아말감과 같은 버전)를 표식으로 잘라내고,
# shell.c 에 없는 uuid.c·csv.c(ext/ 에 같은 버전 사본)를 붙여 하나의 번역 단위로 만든다.
# 사용: gen_ext_misc.sh <shell.c> <출력.c>
set -euo pipefail
SHELL_C="$1"; OUT_C="$2"; HERE=$( cd -- "$( dirname -- "${BASH_SOURCE[0]}" )" &> /dev/null && pwd )
{
  echo '/* 생성 파일 — gen_ext_misc.sh. 고치지 말 것. */'
  echo '#include "sqlite3.h"'
  echo '#include <ctype.h>'
  # shell.c 앞부분이 이 조각들에 깔아 주는 정의 (shell.c 1~300행과 같게)
  echo 'typedef unsigned int u32; typedef unsigned short int u16;'
  echo 'typedef sqlite3_int64 i64; typedef sqlite3_uint64 u64; typedef unsigned char u8;'
  echo '#define UNUSED_PARAMETER(x) (void)(x)'
  echo '#define IsSpace(X) isspace((unsigned char)X)'
  echo '#define SQLITE_EXTENSION_INIT1'
  echo '#define SQLITE_EXTENSION_INIT2(X) (void)(X)'
  for f in shathree sha1 uint decimal base64 base85 ieee754 series regexp; do
    awk -v b="Begin ext/misc/$f.c " -v e="End ext/misc/$f.c " \
      'index($0,b){on=1; next} index($0,e){on=0} on' "$SHELL_C"
    grep -q "Begin ext/misc/$f.c " "$SHELL_C" || { echo "shell.c 에 ext/misc/$f.c 가 없다" >&2; exit 1; }
  done
  for f in uuid csv; do
    echo "/****** ext/misc/$f.c ******/"
    sed -E '/^#include [<"]sqlite3ext\.h[>"]/d' "$HERE/$f.c"
  done
  echo "#include \"$HERE/jvm_ext.c\""
} > "$OUT_C"

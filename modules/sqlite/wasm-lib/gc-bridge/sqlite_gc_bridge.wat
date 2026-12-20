;; sqlite_gc_bridge.wat — SQLite(linear memory, wasi-sdk 빌드) ↔ WasmGC(= JVM 힙) 브리지.
;;
;; 왜 WAT 인가: clang/wasi-sdk 는 C 를 linear memory 코드로만 내린다 (GC 타입을 C 로 표현할
;; 수단이 없음). 그래서 GC 쪽은 이 손으로 쓴 WAT 가 맡고, wasm-lib/build.sh 가 binaryen wasm-merge 로
;; SQLite 본체(wasi-sdk threads 빌드)와 **한 모듈로 합성**한다 ("sqlite" import = 본체의 sqlite3_* export):
;;   - memory 0 ($heap) = SQLite 의 공유 linear memory (본체가 export 한 "memory" — 합성 후 같은 memory 0)
;;   - memory 1 ($priv) = 이 브리지 전용 비공유 메모리 (multi-memory) — externref 슬롯 free-list
;;   - SQLite C API 는 "sqlite" import → 합성 후 같은 모듈 안의 직접 호출 (각 pthread child 인스턴스 안에서 돈다)
;;
;; endive 에서 WasmGC struct/array 는 **JVM 객체**(WasmStruct/WasmArray)이고 externref 는 Java
;; 객체 참조 그 자체다 → 여기서 만든 값은 전부 JVM GC 가 수거한다 (wasm 측 GC/free 없음).
;;
;; 사용 기능: GC(struct/array/i31/ref.test/ref.cast), typed function references(call_ref),
;;           reference types(externref table), multi-memory, threads(shared memory import).
(module
  (rec
    ;; 바이트 열 — endive 는 packed(i8/i16) 원소도 long 슬롯 1칸에 저장하므로 i8 배열은 8배 부풀어
    ;; 오른다. 그래서 8바이트를 i64 하나에 little-endian 으로 꽉 채운다 → long[] 크기 = 바이트 수/8.
    (type $words (array (mut i64)))
    ;; TEXT / BLOB 은 모양을 일부러 다르게 둔다 (호스트가 typeIdx 만으로도, wasm 이 ref.test 로도 구분).
    (type $text (struct (field $len i32) (field $w (ref $words))))
    (type $blob (struct (field $w (ref $words)) (field $len i32)))
    (type $int (struct (field i64)))          ;; 31비트를 넘는 정수만 박싱 (나머지는 i31ref — 할당 0)
    (type $real (struct (field f64)))
    (type $row (array (mut anyref)))          ;; 원소: i31 | $int | $real | $text | $blob | null
    (type $rowvec (array (mut (ref null $row))))
    ;; 행 싱크 — typed function reference 로 넘기는 콜백 시그니처 (call_ref 대상, 테이블/서명검사 없음).
    ;; 첫 인자 = 호출자 컨텍스트(externref) — C 의 `void *pArg` 콜백 패턴 (sqlite3_exec 의 4번째 인자와 같은 역할).
    ;; 호스트 싱크는 이 컨텍스트로 소비자 객체를 직접 받는다 → ThreadLocal/전역 레지스트리 없음.
    (type $sink (func (param externref) (param anyref) (result i32)))
    ;; gc_collect 중첩용 — 바깥 collect 의 누적기를 쌓아 둔다 (UDF 안에서 같은 커넥션으로 또 queryGc).
    (type $saved (struct (field $acc (ref null $rowvec)) (field $n i32) (field $prev (ref null $saved)))))

  (import "sqlite" "memory" (memory $heap 64 32768 shared))

  (import "sqlite" "sqlite3_step" (func $step (param i32) (result i32)))
  (import "sqlite" "sqlite3_column_count" (func $column_count (param i32) (result i32)))
  (import "sqlite" "sqlite3_column_type" (func $column_type (param i32 i32) (result i32)))
  (import "sqlite" "sqlite3_column_int64" (func $column_int64 (param i32 i32) (result i64)))
  (import "sqlite" "sqlite3_column_double" (func $column_double (param i32 i32) (result f64)))
  (import "sqlite" "sqlite3_column_text" (func $column_text (param i32 i32) (result i32)))
  (import "sqlite" "sqlite3_column_blob" (func $column_blob (param i32 i32) (result i32)))
  (import "sqlite" "sqlite3_column_bytes" (func $column_bytes (param i32 i32) (result i32)))
  (import "sqlite" "sqlite3_value_type" (func $value_type (param i32) (result i32)))
  (import "sqlite" "sqlite3_value_int64" (func $value_int64 (param i32) (result i64)))
  (import "sqlite" "sqlite3_value_double" (func $value_double (param i32) (result f64)))
  (import "sqlite" "sqlite3_value_text" (func $value_text (param i32) (result i32)))
  (import "sqlite" "sqlite3_value_blob" (func $value_blob (param i32) (result i32)))
  (import "sqlite" "sqlite3_value_bytes" (func $value_bytes (param i32) (result i32)))
  (import "sqlite" "sqlite3_aggregate_context" (func $aggregate_context (param i32 i32) (result i32)))
  (import "sqlite" "sqlite3_user_data" (func $user_data (param i32) (result i32)))
  ;; UDF 디스패치 (§19) — user_data 가 $objs 핸들이고, 그 슬롯의 Java Udf 객체를 이 child 의 CallbackEnv 와 함께
  ;; 호스트로 넘긴다: host.udf(env, udf, kind, ctx, argc, argv). kind 0=xFunc 1=xStep 2=xFinal 3=xValue 4=xInverse.
  (import "host" "udf" (func $host_udf (param externref externref i32 i32 i32 i32)))
  ;; 가상 테이블 (§30) — host.vt(env, obj, op, a, b, c, d, e) : rc. obj = 모듈/테이블/커서 Java 객체.
  (import "host" "vt" (func $host_vt (param externref externref i32 i32 i32 i32 i32 i32) (result i32)))
  ;; 이 child 의 CallbackEnv — 첫 UDF 호출 때 1회 받아 전역에 둔다 (이후 맵 조회 없음)
  (import "host" "env" (func $host_env (result externref)))
  ;; 스트리밍 싱크 — 행 1개를 JVM 으로 밀어낸다. 반환 비0 = 중단.
  (import "host" "sink" (func $host_sink (type $sink)))

  ;; multi-memory: 브리지 전용 메모리. [0] = free-list top, [4+4k] = 비어 있는 슬롯 번호.
  (memory $priv 1)
  ;; externref 테이블 = JVM 객체를 wasm 이 "강하게" 쥐는 GC 루트. 슬롯을 비우면 그 객체는 다시
  ;; JVM GC 대상이 된다 (정수 키 HashMap 대신 wasm 이 수명을 소유).
  (table $objs 0 externref)
  (global $live (mut i32) (i32.const 0))      ;; 행/누적기 등 일시 객체 수 (누수 감시)
  (global $fnlive (mut i32) (i32.const 0))    ;; 등록된 UDF 객체 수 (함수 수명 = 등록~xDestroy)
  (global $env (mut externref) (ref.null extern))

  ;; collect() 누적기 (call_ref 싱크가 쓰는 상태 — 함수 참조엔 클로저가 없으므로 전역)
  (global $acc (mut (ref null $rowvec)) (ref.null $rowvec))
  (global $accn (mut i32) (i32.const 0))
  ;; 중첩 collect: 바깥 누적기 스택, 끝난 collect 의 결과 (gc_take 가 가져간다)
  (global $stack (mut (ref null $saved)) (ref.null $saved))
  (global $out (mut (ref null $rowvec)) (ref.null $rowvec))

  (elem declare func $collect_sink $host_sink)

  ;; ---------------------------------------------------------------- 바이트 → $words
  (func $words_from (param $p i32) (param $n i32) (result (ref $words))
    (local $w (ref $words)) (local $i i32) (local $full i32) (local $k i32) (local $rem i32) (local $tail i64)
    (local.set $w (array.new_default $words (i32.shr_u (i32.add (local.get $n) (i32.const 7)) (i32.const 3))))
    (local.set $full (i32.shr_u (local.get $n) (i32.const 3)))
    (block $done
      (loop $l
        (br_if $done (i32.ge_u (local.get $i) (local.get $full)))
        (array.set $words (local.get $w) (local.get $i)
          (i64.load $heap (i32.add (local.get $p) (i32.shl (local.get $i) (i32.const 3)))))
        (local.set $i (i32.add (local.get $i) (i32.const 1)))
        (br $l)))
    (local.set $rem (i32.and (local.get $n) (i32.const 7)))
    (if (local.get $rem)
      (then
        (local.set $p (i32.add (local.get $p) (i32.shl (local.get $full) (i32.const 3))))
        (block $tdone
          (loop $t
            (br_if $tdone (i32.ge_u (local.get $k) (local.get $rem)))
            (local.set $tail
              (i64.or (local.get $tail)
                (i64.shl (i64.load8_u $heap (i32.add (local.get $p) (local.get $k)))
                         (i64.extend_i32_u (i32.shl (local.get $k) (i32.const 3))))))
            (local.set $k (i32.add (local.get $k) (i32.const 1)))
            (br $t)))
        (array.set $words (local.get $w) (local.get $full) (local.get $tail))))
    (local.get $w))

  ;; 정수 박싱 규칙: [-2^30, 2^30) 은 i31ref (힙 할당 없음), 그 밖은 $int
  (func $box_int (param $v i64) (result anyref)
    (if (result anyref)
      (i32.and (i64.ge_s (local.get $v) (i64.const -1073741824))
               (i64.lt_s (local.get $v) (i64.const 1073741824)))
      (then (ref.i31 (i32.wrap_i64 (local.get $v))))
      (else (struct.new $int (local.get $v)))))

  ;; ---------------------------------------------------------------- 결과 컬럼 → GC 값
  (func $col (param $st i32) (param $i i32) (result anyref)
    (local $t i32) (local $p i32)
    (local.set $t (call $column_type (local.get $st) (local.get $i)))
    (if (i32.eq (local.get $t) (i32.const 1))
      (then (return (call $box_int (call $column_int64 (local.get $st) (local.get $i))))))
    (if (i32.eq (local.get $t) (i32.const 2))
      (then (return (struct.new $real (call $column_double (local.get $st) (local.get $i))))))
    (if (i32.eq (local.get $t) (i32.const 3))
      (then
        ;; column_bytes 는 column_text 뒤에 (변환 후 길이 — sqlite 규약)
        (local.set $p (call $column_text (local.get $st) (local.get $i)))
        (return (struct.new $text
          (call $column_bytes (local.get $st) (local.get $i))
          (call $words_from (local.get $p) (call $column_bytes (local.get $st) (local.get $i)))))))
    (if (i32.eq (local.get $t) (i32.const 4))
      (then
        (local.set $p (call $column_blob (local.get $st) (local.get $i)))
        (return (struct.new $blob
          (call $words_from (local.get $p) (call $column_bytes (local.get $st) (local.get $i)))
          (call $column_bytes (local.get $st) (local.get $i))))))
    (ref.null none))

  (func $row_of (param $st i32) (result (ref $row))
    (local $n i32) (local $i i32) (local $r (ref $row))
    (local.set $n (call $column_count (local.get $st)))
    (local.set $r (array.new $row (ref.null none) (local.get $n)))
    (block $d
      (loop $l
        (br_if $d (i32.ge_u (local.get $i) (local.get $n)))
        (array.set $row (local.get $r) (local.get $i) (call $col (local.get $st) (local.get $i)))
        (local.set $i (i32.add (local.get $i) (i32.const 1)))
        (br $l)))
    (local.get $r))

  ;; ---------------------------------------------------------------- sqlite3_value → GC 값 (UDF 인자)
  (func $val (param $v i32) (result anyref)
    (local $t i32) (local $p i32)
    (local.set $t (call $value_type (local.get $v)))
    (if (i32.eq (local.get $t) (i32.const 1))
      (then (return (call $box_int (call $value_int64 (local.get $v))))))
    (if (i32.eq (local.get $t) (i32.const 2))
      (then (return (struct.new $real (call $value_double (local.get $v))))))
    (if (i32.eq (local.get $t) (i32.const 3))
      (then
        (local.set $p (call $value_text (local.get $v)))
        (return (struct.new $text (call $value_bytes (local.get $v))
                                  (call $words_from (local.get $p) (call $value_bytes (local.get $v)))))))
    (if (i32.eq (local.get $t) (i32.const 4))
      (then
        (local.set $p (call $value_blob (local.get $v)))
        (return (struct.new $blob (call $words_from (local.get $p) (call $value_bytes (local.get $v)))
                                  (call $value_bytes (local.get $v))))))
    (ref.null none))

  ;; 타입 탐침 — 합성(wasm-merge) 후 모듈 전체 type 인덱스가 바뀌므로, 호스트는 하드코딩 대신 이 값들의
  ;; typeIdx 를 읽어 디코드 표를 만든다: [$int, $real, $text, $blob]
  (func (export "gc_probe") (result (ref $row))
    (array.new_fixed $row 4
      (struct.new $int (i64.const 0))
      (struct.new $real (f64.const 0))
      (struct.new $text (i32.const 0) (array.new_fixed $words 0))
      (struct.new $blob (array.new_fixed $words 0) (i32.const 0))))

  ;; UDF/UDAF 인자 argv(sqlite3_value**, $heap) 를 한 번에 GC 행으로 — 인자당 export 왕복 제거
  (func (export "gc_args") (param $argc i32) (param $argv i32) (result (ref $row))
    (local $i i32) (local $r (ref $row))
    (local.set $r (array.new $row (ref.null none) (local.get $argc)))
    (block $d
      (loop $l
        (br_if $d (i32.ge_u (local.get $i) (local.get $argc)))
        (array.set $row (local.get $r) (local.get $i)
          (call $val (i32.load $heap (i32.add (local.get $argv) (i32.shl (local.get $i) (i32.const 2))))))
        (local.set $i (i32.add (local.get $i) (i32.const 1)))
        (br $l)))
    (local.get $r))

  ;; ---------------------------------------------------------------- 행 구동 (typed function refs)
  ;; step 루프 1개를 모든 소비자가 공유: 소비자는 (ref $sink) 로 꽂힌다 → call_ref.
  ;; 반환: 101=DONE, 100=싱크가 중단 요청, 그 외 = sqlite 오류 rc (호출측이 reset/재시도).
  (func $drive (param $st i32) (param $sink (ref $sink)) (param $ctx externref) (result i32)
    (local $rc i32)
    (loop $l
      (local.set $rc (call $step (local.get $st)))
      (if (i32.eq (local.get $rc) (i32.const 100))
        (then
          (if (call_ref $sink (local.get $ctx) (call $row_of (local.get $st)) (local.get $sink))
            (then (return (i32.const 100))))
          (br $l))))
    (local.get $rc))

  ;; 내부 싱크: 행을 $acc 에 누적 (2배 성장)
  (func $collect_sink (type $sink) (param $ctx externref) (param $r anyref) (result i32)
    (local $a (ref null $rowvec)) (local $b (ref $rowvec))
    (local.set $a (global.get $acc))
    (if (i32.ge_u (global.get $accn) (array.len (ref.as_non_null (local.get $a))))
      (then
        (local.set $b (array.new $rowvec (ref.null $row)
                        (i32.shl (i32.add (array.len (ref.as_non_null (local.get $a))) (i32.const 1)) (i32.const 1))))
        (array.copy $rowvec $rowvec (local.get $b) (i32.const 0) (local.get $a) (i32.const 0) (global.get $accn))
        (global.set $acc (local.get $b))
        (local.set $a (local.get $b))))
    (array.set $rowvec (local.get $a) (global.get $accn) (ref.cast (ref $row) (local.get $r)))
    (global.set $accn (i32.add (global.get $accn) (i32.const 1)))
    (i32.const 0))

  ;; 바깥 collect 의 누적기를 되돌린다 (정상 끝·중단 공통)
  (func $pop
    (local $s (ref $saved))
    (local.set $s (ref.as_non_null (global.get $stack)))
    (global.set $acc (struct.get $saved $acc (local.get $s)))
    (global.set $accn (struct.get $saved $n (local.get $s)))
    (global.set $stack (struct.get $saved $prev (local.get $s))))

  ;; 전 행 materialize → rc. 결과는 take() 로 수거. 재진입 가능 (§47): 바깥 collect 의 누적기를 스택에 두고 시작해
  ;; 끝나면 되돌린다 (UDF 본문이 같은 커넥션으로 또 collect 해도 바깥 결과가 섞이거나 사라지지 않는다).
  (func (export "gc_collect") (param $st i32) (result i32)
    (local $rc i32) (local $o (ref $rowvec))
    (global.set $stack (struct.new $saved (global.get $acc) (global.get $accn) (global.get $stack)))
    (global.set $acc (array.new $rowvec (ref.null $row) (i32.const 16)))
    (global.set $accn (i32.const 0))
    (local.set $rc (call $drive (local.get $st) (ref.func $collect_sink) (ref.null extern)))
    ;; 정확한 길이로 잘라 $out 에 둔다
    (local.set $o (array.new $rowvec (ref.null $row) (global.get $accn)))
    (array.copy $rowvec $rowvec (local.get $o) (i32.const 0) (global.get $acc) (i32.const 0) (global.get $accn))
    (global.set $out (local.get $o))
    (call $pop)
    (local.get $rc))

  ;; 끝난 collect 의 결과를 넘기고 비운다 (GC 루트 해제)
  (func (export "gc_take") (result (ref $rowvec))
    (local $o (ref $rowvec))
    (local.set $o (ref.as_non_null (global.get $out)))
    (global.set $out (ref.null $rowvec))
    (local.get $o))

  ;; collect 가 예외(호스트 콜백·trap)로 빠져나갔을 때 — 그 collect 가 쌓은 단계를 걷어 바깥 누적기를 되돌린다
  (func (export "gc_abort")
    (if (ref.is_null (global.get $stack)) (then (return)))
    (call $pop)
    (global.set $out (ref.null $rowvec)))

  ;; 스트리밍: 같은 drive 루프에 호스트 import 를 함수 참조로 꽂는다. $ctx 는 행마다 싱크에 그대로 돌려준다.
  (func (export "gc_stream") (param $st i32) (param $ctx externref) (result i32)
    (call $drive (local.get $st) (ref.func $host_sink) (local.get $ctx)))

  ;; ---------------------------------------------------------------- externref 핸들 테이블
  ;; 핸들 = 슬롯+1 (0 = NULL 과 겹치지 않게). free-list 는 $priv (memory 1) 에 둔다.
  (func $obj_put (export "gc_obj_put") (param $o externref) (result i32)
    (local $top i32) (local $slot i32)
    (local.set $top (i32.load $priv (i32.const 0)))
    (if (local.get $top)
      (then
        (local.set $top (i32.sub (local.get $top) (i32.const 1)))
        (local.set $slot (i32.load $priv (i32.add (i32.const 4) (i32.shl (local.get $top) (i32.const 2)))))
        (i32.store $priv (i32.const 0) (local.get $top))
        (table.set $objs (local.get $slot) (local.get $o)))
      (else
        (local.set $slot (table.grow $objs (local.get $o) (i32.const 1)))
        (if (i32.lt_s (local.get $slot) (i32.const 0)) (then (unreachable)))))
    (global.set $live (i32.add (global.get $live) (i32.const 1)))
    (i32.add (local.get $slot) (i32.const 1)))

  (func $obj_get (export "gc_obj_get") (param $h i32) (result externref)
    (if (i32.eqz (local.get $h)) (then (return (ref.null extern))))
    (table.get $objs (i32.sub (local.get $h) (i32.const 1))))

  (func $obj_drop (export "gc_obj_drop") (param $h i32)
    (local $top i32) (local $need i32)
    (if (i32.eqz (local.get $h)) (then (return)))
    (table.set $objs (i32.sub (local.get $h) (i32.const 1)) (ref.null extern))
    (local.set $top (i32.load $priv (i32.const 0)))
    ;; free-list 가 $priv 를 넘으면 그 메모리만 키운다 (SQLite 힙과 독립 — multi-memory 의 이점)
    (local.set $need (i32.add (i32.const 8) (i32.shl (local.get $top) (i32.const 2))))
    (if (i32.gt_u (local.get $need) (i32.shl (memory.size $priv) (i32.const 16)))
      (then (if (i32.lt_s (memory.grow $priv (i32.const 1)) (i32.const 0)) (then (unreachable)))))
    (i32.store $priv (i32.add (i32.const 4) (i32.shl (local.get $top) (i32.const 2))) (i32.sub (local.get $h) (i32.const 1)))
    (i32.store $priv (i32.const 0) (i32.add (local.get $top) (i32.const 1)))
    (global.set $live (i32.sub (global.get $live) (i32.const 1))))

  (func (export "gc_obj_live") (result i32) (global.get $live))

  ;; ---------------------------------------------------------------- UDF: user_data = 핸들 (§19)
  ;; 같은 $objs 테이블을 쓰되 세는 곳만 따로 ($live 는 일시 객체 누수 감시용이라 등록 함수는 빼고 센다).
  (func (export "gc_fn_put") (param $f externref) (result i32)
    (local $h i32)
    (local.set $h (call $obj_put (local.get $f)))
    (global.set $live (i32.sub (global.get $live) (i32.const 1)))
    (global.set $fnlive (i32.add (global.get $fnlive) (i32.const 1)))
    (local.get $h))

  ;; sqlite 의 xDestroy(user_data) — 함수 교체/삭제, 커넥션 close, 등록 실패 때 sqlite 가 부른다 (helpers.c 트램펄린)
  (func (export "gc_udf_destroy") (param $h i32)
    (if (i32.eqz (local.get $h)) (then (return)))
    (call $obj_drop (local.get $h))
    (global.set $live (i32.add (global.get $live) (i32.const 1)))
    (global.set $fnlive (i32.sub (global.get $fnlive) (i32.const 1))))

  (func (export "gc_fn_live") (result i32) (global.get $fnlive))

  ;; helpers.c 트램펄린 xFunc/xStep/... 가 부른다. 레지스트리 맵·export 왕복 없이 user_data → Udf 객체.
  (func (export "gc_udf_call") (param $kind i32) (param $ctx i32) (param $argc i32) (param $argv i32)
    (if (ref.is_null (global.get $env)) (then (global.set $env (call $host_env))))
    (call $host_udf (global.get $env) (call $obj_get (call $user_data (local.get $ctx)))
      (local.get $kind) (local.get $ctx) (local.get $argc) (local.get $argv)))

  ;; ---------------------------------------------------------------- 가상 테이블 (§30)
  ;; helpers.c 트램펄린(jvm_vt*)이 부른다. h = 모듈(pAux)/테이블(jvm_vtab.h)/커서(jvm_vcursor.h) 핸들.
  (func (export "gc_vt") (param $op i32) (param $h i32) (param $a i32) (param $b i32) (param $c i32) (param $d i32) (param $e i32) (result i32)
    (if (ref.is_null (global.get $env)) (then (global.set $env (call $host_env))))
    (call $host_vt (global.get $env) (call $obj_get (local.get $h))
      (local.get $op) (local.get $a) (local.get $b) (local.get $c) (local.get $d) (local.get $e)))

  ;; ---------------------------------------------------------------- UDAF 누적기 (aggregate context ↔ externref)
  ;; sqlite3_aggregate_context 는 그룹마다 $heap 에 4바이트를 준다 → 거기에 핸들(i32)만 둔다.
  ;; 실제 누적기는 Java 객체이고 $objs 테이블이 쥔다. take 로 슬롯을 비우면 JVM GC 가 회수.
  (func (export "gc_agg_get") (param $ctx i32) (result externref)
    (local $p i32)
    (local.set $p (call $aggregate_context (local.get $ctx) (i32.const 0)))
    (if (i32.eqz (local.get $p)) (then (return (ref.null extern))))
    (call $obj_get (i32.load $heap (local.get $p))))

  ;; 반환 0 = aggregate_context 할당 실패 (SQLITE_NOMEM 상황)
  (func (export "gc_agg_set") (param $ctx i32) (param $o externref) (result i32)
    (local $p i32) (local $h i32)
    (local.set $p (call $aggregate_context (local.get $ctx) (i32.const 4)))
    (if (i32.eqz (local.get $p)) (then (return (i32.const 0))))
    (local.set $h (i32.load $heap (local.get $p)))
    (if (local.get $h)
      (then (table.set $objs (i32.sub (local.get $h) (i32.const 1)) (local.get $o)))
      (else (i32.store $heap (local.get $p) (call $obj_put (local.get $o)))))
    (i32.const 1))

  ;; xFinal 용: 누적기를 꺼내고 슬롯을 반납 (그룹 종료 = 그 Java 객체의 wasm 루트 소멸)
  (func (export "gc_agg_take") (param $ctx i32) (result externref)
    (local $p i32) (local $h i32) (local $o externref)
    (local.set $p (call $aggregate_context (local.get $ctx) (i32.const 0)))
    (if (i32.eqz (local.get $p)) (then (return (ref.null extern))))
    (local.set $h (i32.load $heap (local.get $p)))
    (local.set $o (call $obj_get (local.get $h)))
    (call $obj_drop (local.get $h))
    (i32.store $heap (local.get $p) (i32.const 0))
    (local.get $o))
)

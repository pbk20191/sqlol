;; __stack_pointer 대역 실험 — 공유 테이블에서 call_indirect 가 "누구의 글로벌"로 도는가.
;; $g 가 __stack_pointer 자리다: 모듈이 **정의**하므로 인스턴스마다 사본이다.
(module
  (import "env" "t" (table $t 4 funcref))
  (type $to_i32 (func (result i32)))
  (global $g (mut i32) (i32.const 0))
  (func $get (type $to_i32) (global.get $g))
  (func (export "set") (param i32) (local.get 0) (global.set $g))
  (func (export "install") (param i32) (local.get 0) (ref.func $get) (table.set $t))
  (func (export "call") (param i32) (result i32)
    (local.get 0) (call_indirect $t (type $to_i32)))
  (elem declare func $get)
)

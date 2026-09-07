;; callbacks.wat — helpers.c 의 콜백 13종을 대체하는 **코드 0줄 shim**.
;;
;; 존재 이유: endive 의 TableInstance.setRef(idx, funcId, instance) 는 (함수 인덱스, 소유 인스턴스)
;; 쌍을 요구하고, import 는 함수 인덱스 공간 0..N-1 을 선점한다. 즉 "import 만 선언한 모듈"을
;; 인스턴스화해 두면 그 인덱스를 sqlite 의 함수 포인터(테이블 슬롯)로 심을 수 있다.
;; helpers.c 의 `extern ... JVM_IMPORT(x)` + `void *xPtr(){return &x;}` 이 하던 일과 같고,
;; C 컴파일러도 wasm 재빌드도 필요 없다.
;;
;; ⚠️ import 선언 **순서 = 함수 인덱스 0..12** 이고, CallbackShim.kt 의 배열 순서와 반드시 일치해야
;;    한다. 순서를 바꾸면 슬롯이 엉뚱한 콜백을 가리킨다 (CallbackShim 이 이름으로 재검증한다).
;;
;; 시그니처 출처: helpers.c 의 extern 선언 (sqlite3.h 의 콜백 타입).
(module
  (import "cb" "xFunc"             (func (param i32 i32 i32)))              ;; 0  void(ctx,argc,argv)
  (import "cb" "xStep"             (func (param i32 i32 i32)))              ;; 1  void(ctx,argc,argv)
  (import "cb" "xFinal"            (func (param i32)))                      ;; 2  void(ctx)
  (import "cb" "xValue"            (func (param i32)))                      ;; 3  void(ctx)
  (import "cb" "xInverse"          (func (param i32 i32 i32)))              ;; 4  void(ctx,argc,argv)
  (import "cb" "xDestroy"          (func (param i32)))                      ;; 5  void(userData)
  (import "cb" "xCompare"          (func (param i32 i32 i32 i32 i32) (result i32)))
                                                                            ;; 6  int(ud,n1,s1,n2,s2)
  (import "cb" "xDestroyCollation" (func (param i32)))                      ;; 7  void(userData)
  (import "cb" "xBusy"             (func (param i32 i32) (result i32)))     ;; 8  int(ud,nPrev)
  (import "cb" "xProgress"         (func (param i32) (result i32)))         ;; 9  int(ud)
  (import "cb" "xCommit"           (func (param i32) (result i32)))         ;; 10 int(ud)
  (import "cb" "xRollback"         (func (param i32)))                      ;; 11 void(ud)
  (import "cb" "xUpdate"           (func (param i32 i32 i32 i32 i64)))      ;; 12 void(ud,op,db,tbl,rowid)
)

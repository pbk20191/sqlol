/*
** 정적 링크 확장 등록 (BUILD.md §29). Kotlin SqliteExtension 의 비트와 짝 — 순서를 바꾸지 말 것.
** 커넥션을 연 직후 Session 이 한 번 부른다. 각 확장의 init 은 SQLITE_CORE 방식(pApi 무시)으로 함수·모듈을 등록한다.
*/
#define JVM_EXT_REGEXP   0x001
#define JVM_EXT_DECIMAL  0x002
#define JVM_EXT_IEEE754  0x004
#define JVM_EXT_SHA3     0x008
#define JVM_EXT_SHA1     0x010
#define JVM_EXT_UINT     0x020
#define JVM_EXT_BASE64   0x040
#define JVM_EXT_BASE85   0x080
#define JVM_EXT_SERIES   0x100
#define JVM_EXT_UUID     0x200
#define JVM_EXT_CSV      0x400
#define JVM_EXT_VEC      0x800

/* sqlite-vec (ext/vec, 별도 번역 단위 — §47) */
int sqlite3_vec_init(sqlite3 *db, char **pzErrMsg, const sqlite3_api_routines *pApi);

int jvm_register_extensions(sqlite3 *db, int mask){
  int rc = SQLITE_OK;
#define JVM_EXT(bit, fn) if( rc==SQLITE_OK && (mask & (bit)) ) rc = fn(db, 0, 0)
  JVM_EXT(JVM_EXT_REGEXP,  sqlite3_regexp_init);
  JVM_EXT(JVM_EXT_DECIMAL, sqlite3_decimal_init);
  JVM_EXT(JVM_EXT_IEEE754, sqlite3_ieee_init);
  JVM_EXT(JVM_EXT_SHA3,    sqlite3_shathree_init);
  JVM_EXT(JVM_EXT_SHA1,    sqlite3_sha_init);
  JVM_EXT(JVM_EXT_UINT,    sqlite3_uint_init);
  JVM_EXT(JVM_EXT_BASE64,  sqlite3_base64_init);
  JVM_EXT(JVM_EXT_BASE85,  sqlite3_base85_init);
  JVM_EXT(JVM_EXT_SERIES,  sqlite3_series_init);
  JVM_EXT(JVM_EXT_UUID,    sqlite3_uuid_init);
  JVM_EXT(JVM_EXT_CSV,     sqlite3_csv_init);
  JVM_EXT(JVM_EXT_VEC,     sqlite3_vec_init);
#undef JVM_EXT
  return rc;
}

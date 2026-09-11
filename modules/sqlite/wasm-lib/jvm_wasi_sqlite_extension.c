/* jvm_wasi_sqlite_extension — JVM 보조 커스텀 VFS 를 **표준 sqlite 확장 형태**로 제공한다.
 *
 * 하는 일: 기본(WASI) VFS 를 복사해 파일 I/O 는 그대로 위임하고, 락(xLock/xUnlock/
 * xCheckReservedLock)과 공유메모리(xShmMap/xShmLock/xShmBarrier/xShmUnmap)만 JVM import 로
 * 빼낸다 → 다중 커넥션 WAL 을 JVM 인메모리 락 + 공유 linear memory 의 wal-index 로 구현.
 *
 * ── 왜 "확장" 형태인가 ──────────────────────────────────────────────────────
 * VFS 를 제공하는 확장의 정식 모양은 sqlite 본체의 ext/misc/memvfs.c·vfsstat.c 와 같다:
 * `int sqlite3_<name>_init(sqlite3*, char**, const sqlite3_api_routines*)` 진입점 하나.
 * 그 규약을 따르면 이 파일은 우리 빌드 밖에서도 읽는 사람이 아는 모양이 된다.
 *
 * ── 이 빌드에서 반드시 지켜야 하는 두 가지 (sqlite3.c 실측) ──────────────────
 * 1. **진입점은 SQLITE_OK(0) 를 반환해야 한다.** `sqlite3AutoLoadExtensions` 가
 *      `if( xInit && (rc = xInit(db, &zErrmsg, pThunk))!=0 ){ ... 오류 ... }`
 *    로 검사하므로, memvfs 관례인 `SQLITE_OK_LOAD_PERMANENTLY`(256)를 돌려주면
 *    **모든 커넥션 열기가 실패한다.** 그 상수는 sqlite3_load_extension 전용이다.
 * 2. **SQLITE_OMIT_LOAD_EXTENSION 에서는 pThunk 가 0 이다**(같은 함수에서 확인).
 *    따라서 sqlite3_api 간접층을 쓰면 안 된다 — `-DSQLITE_CORE` 로 컴파일해
 *    SQLITE_EXTENSION_INIT* 를 no-op 으로 만들고 sqlite3 API 를 직접 부른다.
 *    (`OMIT_LOAD_EXTENSION` 은 우리가 켠 게 아니다 — sqlite3.c 가 `__wasi__` 에서
 *     `#ifndef` 가드와 함께 강제 정의한다. 그래서 `.so` 로딩은 애초에 닫혀 있고,
 *     열린 문이 `sqlite3_auto_extension` 이다 — 그 절은 해당 `#endif` 바깥에 있다.)
 *
 * ── 식별자 2개 ──────────────────────────────────────────────────────────────
 *   conn = 커넥션(파일 핸들) 식별자 — 파일 핸들 포인터를 그대로 쓴다(고유).
 *   fid  = 파일 식별자 — 같은 파일을 묶는 키. **xOpen 에서 파일명으로 한 번만** 발급받고
 *          (jvm_open) 이후 모든 호출은 이 i32 만 넘긴다. 종전에는 호출마다 파일명을
 *          넘겨 JVM 이 매번 UTF-8 디코드 + 해시 조회를 했다(xShmLock 은 WAL 트랜잭션마다
 *          도는 경로다). fid 면 JVM 쪽이 배열 인덱싱이고 JvmFile 에서 zName[1024] 도 사라진다.
 */
#include <string.h>
#include <stdint.h>
#include "sqlite3ext.h"
SQLITE_EXTENSION_INIT1

#define VFSIMPORT(n) __attribute__((import_module("vfs"), import_name(n)))
VFSIMPORT("open")           extern int  jvm_open(const char *z);
VFSIMPORT("lock")           extern int  jvm_lock(int conn, int fid, int level);
VFSIMPORT("unlock")         extern int  jvm_unlock(int conn, int fid, int level);
VFSIMPORT("check_reserved") extern int  jvm_check_reserved(int conn, int fid);
VFSIMPORT("shm_map")        extern int  jvm_shm_map(int fid, int iRegion, int szRegion, int bExtend);
VFSIMPORT("shm_lock")       extern int  jvm_shm_lock(int conn, int fid, int offset, int n, int flags);
VFSIMPORT("shm_unmap")      extern int  jvm_shm_unmap(int conn, int fid, int deleteFlag);

static sqlite3_vfs *gOrig;          /* 위임 대상(기본 WASI VFS) */
static sqlite3_vfs  gJvmVfs;
static int          gRegistered;    /* auto_extension 은 커넥션마다 돈다 — 등록은 1회 */

typedef struct JvmFile {
    sqlite3_file base;              /* 우리 io_methods */
    sqlite3_file *real;             /* 위임 대상 파일 핸들 */
    int fid;                        /* 락/shm 키 — xOpen 에서 jvm_open 으로 받는다 */
} JvmFile;

#define REAL(f) (((JvmFile *)(f))->real)
#define FID(f)  (((JvmFile *)(f))->fid)
#define CONN(f) ((int)(intptr_t)(f))     /* 커넥션 식별자 = 파일 핸들 포인터 */

static int    jClose(sqlite3_file *f){ int rc=REAL(f)->pMethods->xClose(REAL(f)); sqlite3_free(REAL(f)); return rc; }
static int    jRead(sqlite3_file *f,void *b,int n,sqlite3_int64 o){ return REAL(f)->pMethods->xRead(REAL(f),b,n,o); }
static int    jWrite(sqlite3_file *f,const void *b,int n,sqlite3_int64 o){ return REAL(f)->pMethods->xWrite(REAL(f),b,n,o); }
static int    jTruncate(sqlite3_file *f,sqlite3_int64 sz){ return REAL(f)->pMethods->xTruncate(REAL(f),sz); }
static int    jSync(sqlite3_file *f,int flags){ return REAL(f)->pMethods->xSync(REAL(f),flags); }
static int    jFileSize(sqlite3_file *f,sqlite3_int64 *p){ return REAL(f)->pMethods->xFileSize(REAL(f),p); }
static int    jFileControl(sqlite3_file *f,int op,void *a){ sqlite3_io_methods const*m=REAL(f)->pMethods; return m->xFileControl? m->xFileControl(REAL(f),op,a):SQLITE_NOTFOUND; }
static int    jSectorSize(sqlite3_file *f){ sqlite3_io_methods const*m=REAL(f)->pMethods; return m->xSectorSize? m->xSectorSize(REAL(f)):4096; }
static int    jDeviceChar(sqlite3_file *f){ sqlite3_io_methods const*m=REAL(f)->pMethods; return m->xDeviceCharacteristics? m->xDeviceCharacteristics(REAL(f)):0; }

/* --- 락: JVM 인메모리 --- */
static int    jLock(sqlite3_file *f,int level){ return jvm_lock(CONN(f),FID(f),level); }
static int    jUnlock(sqlite3_file *f,int level){ return jvm_unlock(CONN(f),FID(f),level); }
static int    jCheckReserved(sqlite3_file *f,int *pOut){ *pOut=jvm_check_reserved(CONN(f),FID(f)); return SQLITE_OK; }

/* --- shm: 바이트는 공유 linear memory, 조율은 JVM --- */
static int    jShmMap(sqlite3_file *f,int iRegion,int szRegion,int bExtend,void volatile **pp){
    int ptr=jvm_shm_map(FID(f),iRegion,szRegion,bExtend);
    *pp=(void *)ptr;
    return ptr ? SQLITE_OK : (bExtend ? SQLITE_IOERR_SHMMAP : SQLITE_OK);
}
static int    jShmLock(sqlite3_file *f,int offset,int n,int flags){ return jvm_shm_lock(CONN(f),FID(f),offset,n,flags); }
static void   jShmBarrier(sqlite3_file *f){ (void)f; __atomic_thread_fence(__ATOMIC_SEQ_CST); }
static int    jShmUnmap(sqlite3_file *f,int deleteFlag){ return jvm_shm_unmap(CONN(f),FID(f),deleteFlag); }

static const sqlite3_io_methods JVM_IO = {
    2,                                   /* iVersion (2 = shm 지원) */
    jClose, jRead, jWrite, jTruncate, jSync, jFileSize,
    jLock, jUnlock, jCheckReserved, jFileControl, jSectorSize, jDeviceChar,
    jShmMap, jShmLock, jShmBarrier, jShmUnmap
};

static int jOpen(sqlite3_vfs *v,const char *zName,sqlite3_file *pFile,int flags,int *pOut){
    JvmFile *p=(JvmFile *)pFile;
    (void)v;
    memset(p,0,sizeof(JvmFile));
    p->real=(sqlite3_file *)sqlite3_malloc(gOrig->szOsFile);
    if(!p->real) return SQLITE_NOMEM;
    int rc=gOrig->xOpen(gOrig,zName,p->real,flags,pOut);
    if(rc!=SQLITE_OK){ sqlite3_free(p->real); return rc; }
    /* 파일명 → fid 발급은 여기서 딱 한 번. NULL(임시 파일)은 "" 로 묶는다. */
    p->fid=jvm_open(zName ? zName : "");
    p->base.pMethods=&JVM_IO;
    return SQLITE_OK;
}

/*
** 표준 확장 진입점. `sqlite3_auto_extension` 에 걸면 **커넥션마다** 불리므로
** VFS 등록은 gRegistered 로 1회만 한다.
**
** 반환값은 반드시 SQLITE_OK 다 — 위 주석 1번 참조 (SQLITE_OK_LOAD_PERMANENTLY 금지).
*/
#ifdef _WIN32
__declspec(dllexport)
#endif
int sqlite3_jvmwasi_init(sqlite3 *db, char **pzErrMsg, const sqlite3_api_routines *pApi){
    (void)db;
    SQLITE_EXTENSION_INIT2(pApi);
    if(gRegistered) return SQLITE_OK;
    gOrig=sqlite3_vfs_find(0);
    if(!gOrig){
        if(pzErrMsg) *pzErrMsg=sqlite3_mprintf("jvmwasi: 기본 VFS 를 찾을 수 없다");
        return SQLITE_ERROR;
    }
    gJvmVfs=*gOrig;                       /* 나머지 vfs 메서드(delete/access/randomness/time…)는 그대로 위임 */
    gJvmVfs.zName="jvmvfs";
    gJvmVfs.szOsFile=sizeof(JvmFile);
    gJvmVfs.pNext=0;
    gJvmVfs.xOpen=jOpen;
    int rc=sqlite3_vfs_register(&gJvmVfs, 1 /*makeDefault*/);
    if(rc!=SQLITE_OK){
        if(pzErrMsg) *pzErrMsg=sqlite3_mprintf("jvmwasi: vfs_register 실패 rc=%d", rc);
        return rc;
    }
    gRegistered=1;
    return SQLITE_OK;
}

/*
** 임베더(JVM)가 부팅 때 1회 호출한다.
**
** ① auto_extension 에 등록해 이후 열리는 모든 커넥션이 표준 경로를 타게 하고,
** ② VFS 자체는 **첫 커넥션 이전에** 기본 VFS 여야 하므로 지금 바로 한 번 돌린다.
** (①만 하면 첫 sqlite3_open 이 아직 기본 VFS 인 WASI 로 열린다.)
*/
__attribute__((export_name("jvm_wasi_extension_install")))
int jvm_wasi_extension_install(void){
    int rc=sqlite3_auto_extension((void(*)(void))sqlite3_jvmwasi_init);
    if(rc!=SQLITE_OK) return rc;
    return sqlite3_jvmwasi_init(0, 0, 0);
}

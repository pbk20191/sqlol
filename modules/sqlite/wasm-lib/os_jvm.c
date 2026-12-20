/* JVM 보조 커스텀 VFS.
 * 기본(WASI) VFS 를 복사해 파일 I/O 는 그대로 위임하고, 락(xLock/xUnlock/xCheckReservedLock)과
 * 공유메모리(xShmMap/xShmLock/xShmBarrier/xShmUnmap)만 JVM import 로 빼낸다.
 * → 다중 커넥션 WAL 을 JVM 인메모리 락 + 공유 linear memory 의 wal-index 로 구현.
 *
 * import (module "vfs"): 파일 식별은 파일명. 메인 DB/WAL 은 열 때 JVM 이 한 번 intern 한 정수 id 를 받아 두고
 * (name_id), 락/shm 호출은 그 id 로 한다 — 호출마다 C 문자열을 JVM String 으로 바꾸지 않는다 (§18).
 * id 0 = intern 안 함(임시 파일 등) → JVM 이 z 문자열을 직접 읽는다 (이전과 같은 키).
 */
#include <string.h>
#include <stdint.h>
#include "sqlite3.h"

/* conn = 커넥션(파일 핸들) 식별자(고유), id/z = 파일명 (id>0 이면 JVM 이 id 로 찾고 z 는 안 읽는다). */
#define VFSIMPORT(n) __attribute__((import_module("vfs"), import_name(n)))
VFSIMPORT("name_id")        extern int  jvm_name_id(const char *z);
VFSIMPORT("lock")           extern int  jvm_lock(int conn, int id, const char *z, int level);
VFSIMPORT("unlock")         extern int  jvm_unlock(int conn, int id, const char *z, int level);
VFSIMPORT("check_reserved") extern int  jvm_check_reserved(int conn, int id, const char *z);
/* shm_map -> 포인터(>0) | 0(없음/확장 안 함) | -rc (§32: DMS BUSY 등) */
VFSIMPORT("shm_map")        extern int  jvm_shm_map(int conn, int id, const char *z, int iRegion, int szRegion, int bExtend);
VFSIMPORT("shm_lock")       extern int  jvm_shm_lock(int conn, int id, const char *z, int offset, int n, int flags);
VFSIMPORT("shm_unmap")      extern int  jvm_shm_unmap(int conn, int id, const char *z, int deleteFlag);
/* 커넥션별 메모리 모드(BUILD.md §21) 전용: wal-index 사본을 JVM 원본과 맞춘다. 공유 메모리 기본 모드에선 안 불린다. */
VFSIMPORT("shm_barrier")    extern void jvm_shm_barrier(int conn, int id, const char *z);
/* 메인 DB 파일(자기 것이든 ATTACH 든) 소유권 (BUILD.md §24): JVM 안에서 한 파일은 런타임 하나만 연다.
 * open_main 0 = 허락, 아니면 SQLite rc (다른 런타임/프로세스가 소유 → SQLITE_CANTOPEN). 허락받은 핸들은 close 때 close_main. */
VFSIMPORT("open_main")      extern int  jvm_open_main(const char *z);
VFSIMPORT("close_main")     extern void jvm_close_main(const char *z);

/* --- JVM 힙 페이지 캐시 (§16) ---------------------------------------------------------------
 * 메인 DB / WAL 파일의 읽기를 JVM 힙(런타임 공유, SoftReference)에 write-through 로 미러링한다.
 * SQLite 자체 페이지 캐시(pcache, 선형 메모리)는 cache_size 로 작게 두고, 미스는 파일 대신 이 캐시에서
 * memcpy 로 채운다 → 선형 메모리 사용량은 작게 고정, 캐시 본체는 JVM GC 관리, 커넥션 간 공유.
 * 일관성: 모든 쓰기/절단/삭제가 이 VFS 를 거치므로(단독 소유 락) 쓰기 후 무효화 + 세대 검사로 충분.
 *   pc_open(z, kind)          -> id (0 = 캐시 안 함)
 *   pc_read(id, buf, n, off)  -> -1 = 적중(buf 채움), >=0 = 미스 세대 토큰
 *   pc_fill(id, buf, n, off, token)  실제 읽기 성공 후 (토큰 세대가 그대로일 때만 저장)
 *   pc_write(id, off, n)      실제 쓰기 후 겹치는 구간 무효화 + 세대 증가
 *   pc_truncate(id, size)     size 이후 무효화
 *   pc_drop(z)                파일 삭제 시 전부 폐기 */
VFSIMPORT("pc_open")        extern int       jvm_pc_open(const char *z, int kind);
VFSIMPORT("pc_read")        extern long long jvm_pc_read(int id, void *buf, int n, long long off);
VFSIMPORT("pc_fill")        extern void      jvm_pc_fill(int id, const void *buf, int n, long long off, long long token);
VFSIMPORT("pc_write")       extern void      jvm_pc_write(int id, long long off, int n);
VFSIMPORT("pc_truncate")    extern void      jvm_pc_truncate(int id, long long size);
VFSIMPORT("pc_drop")        extern void      jvm_pc_drop(const char *z);

/* --- §32 네이티브 호환 락 (opt-in): 메인 DB / WAL 을 JVM 프로세스 전역 FileChannel(HostFiles)로 ------------------
 * 락을 그 채널의 fcntl 바이트 락으로 잡으려면 I/O 도 같은 채널이어야 한다 (POSIX: 같은 파일의 다른 fd 를 닫으면 락이 풀림).
 *   f_open(z, flags)     -> 핸들(>0) | -rc        f_read/f_write(h, buf, n, off) -> rc (짧은 읽기 = 0 채움 + SHORT_READ)
 *   f_sync(h, flags) / f_truncate(h, size) -> rc  f_size(h) -> 크기 | -rc     f_close(h) */
VFSIMPORT("f_open")         extern int       jvm_f_open(const char *z, int flags);
VFSIMPORT("f_read")         extern int       jvm_f_read(int h, void *buf, int n, long long off);
VFSIMPORT("f_write")        extern int       jvm_f_write(int h, const void *buf, int n, long long off);
VFSIMPORT("f_sync")         extern int       jvm_f_sync(int h, int flags);
VFSIMPORT("f_size")         extern long long jvm_f_size(int h);
VFSIMPORT("f_truncate")     extern int       jvm_f_truncate(int h, long long size);
VFSIMPORT("f_close")        extern void      jvm_f_close(int h);
static int gNative = 0;
__attribute__((export_name("jvm_set_native_locking")))
void jvm_set_native_locking(int on){ gNative=on; }

static sqlite3_vfs *gOrig;          /* 위임 대상(기본 WASI VFS) */
static sqlite3_vfs  gJvmVfs;

typedef struct JvmFile {
    sqlite3_file base;              /* 우리 io_methods */
    sqlite3_file *real;             /* 위임 대상 파일 핸들 (hf 파일이면 NULL) */
    int hf;                         /* §32 JVM 호스트 파일 핸들 (0 = WASI 위임) */
    int pcId;                       /* JVM 페이지 캐시 id (0 = 캐시 안 함) */
    int nameId;                     /* JVM intern 파일명 id (0 = 안 함 → zName 으로) */
    int ownsMain;                   /* open_main 이 허락한 메인 DB 핸들 → close 때 close_main */
    char zName[1024];               /* 락/shm 키 */
} JvmFile;

#define REAL(f) (((JvmFile *)(f))->real)
#define NAME(f) (((JvmFile *)(f))->zName)
#define NID(f)  (((JvmFile *)(f))->nameId)
#define CONN(f) ((int)(intptr_t)(f))     /* 커넥션 식별자 = 파일 핸들 포인터 */
#define HF(f)   (((JvmFile *)(f))->hf)

static int    jClose(sqlite3_file *f){
    int rc=SQLITE_OK;
    if(HF(f)) jvm_f_close(HF(f));
    else { rc=REAL(f)->pMethods->xClose(REAL(f)); sqlite3_free(REAL(f)); }
    if(((JvmFile *)f)->ownsMain) jvm_close_main(((JvmFile *)f)->zName);
    return rc;
}
#define PCID(f) (((JvmFile *)(f))->pcId)
static int    jRead(sqlite3_file *f,void *b,int n,sqlite3_int64 o){
    if(HF(f)) return jvm_f_read(HF(f),b,n,o);
    int id=PCID(f);
    if(!id) return REAL(f)->pMethods->xRead(REAL(f),b,n,o);
    long long tok=jvm_pc_read(id,b,n,o);
    if(tok<0) return SQLITE_OK;                       /* JVM 힙 캐시 적중 */
    int rc=REAL(f)->pMethods->xRead(REAL(f),b,n,o);
    if(rc==SQLITE_OK) jvm_pc_fill(id,b,n,o,tok);      /* SHORT_READ(0 채움)는 캐시하지 않음 */
    return rc;
}
static int    jWrite(sqlite3_file *f,const void *b,int n,sqlite3_int64 o){
    if(HF(f)) return jvm_f_write(HF(f),b,n,o);
    int rc=REAL(f)->pMethods->xWrite(REAL(f),b,n,o);
    if(PCID(f)) jvm_pc_write(PCID(f),o,n);            /* 실패해도 무효화 (부분 쓰기 가능성) */
    return rc;
}
static int    jTruncate(sqlite3_file *f,sqlite3_int64 sz){
    if(HF(f)) return jvm_f_truncate(HF(f),sz);
    int rc=REAL(f)->pMethods->xTruncate(REAL(f),sz);
    if(PCID(f)) jvm_pc_truncate(PCID(f),sz);
    return rc;
}
static int    jSync(sqlite3_file *f,int flags){ return HF(f)? jvm_f_sync(HF(f),flags) : REAL(f)->pMethods->xSync(REAL(f),flags); }
static int    jFileSize(sqlite3_file *f,sqlite3_int64 *p){
    if(HF(f)){ long long sz=jvm_f_size(HF(f)); if(sz<0) return (int)-sz; *p=sz; return SQLITE_OK; }
    return REAL(f)->pMethods->xFileSize(REAL(f),p);
}
static int    jFileControl(sqlite3_file *f,int op,void *a){ if(HF(f)) return SQLITE_NOTFOUND; sqlite3_io_methods const*m=REAL(f)->pMethods; return m->xFileControl? m->xFileControl(REAL(f),op,a):SQLITE_NOTFOUND; }
static int    jSectorSize(sqlite3_file *f){ if(HF(f)) return 4096; sqlite3_io_methods const*m=REAL(f)->pMethods; return m->xSectorSize? m->xSectorSize(REAL(f)):4096; }
static int    jDeviceChar(sqlite3_file *f){ if(HF(f)) return SQLITE_IOCAP_POWERSAFE_OVERWRITE; sqlite3_io_methods const*m=REAL(f)->pMethods; return m->xDeviceCharacteristics? m->xDeviceCharacteristics(REAL(f)):0; }

/* --- 락: JVM 인메모리 --- */
static int    jLock(sqlite3_file *f,int level){ return jvm_lock(CONN(f),NID(f),NAME(f),level); }
static int    jUnlock(sqlite3_file *f,int level){ return jvm_unlock(CONN(f),NID(f),NAME(f),level); }
static int    jCheckReserved(sqlite3_file *f,int *pOut){ *pOut=jvm_check_reserved(CONN(f),NID(f),NAME(f)); return SQLITE_OK; }

/* --- shm: 바이트는 공유 linear memory, 조율은 JVM --- */
static int    jShmMap(sqlite3_file *f,int iRegion,int szRegion,int bExtend,void volatile **pp){
    int ptr=jvm_shm_map(CONN(f),NID(f),NAME(f),iRegion,szRegion,bExtend);
    if(ptr<0){ *pp=0; return -ptr; }
    *pp=(void *)ptr;
    return ptr ? SQLITE_OK : (bExtend ? SQLITE_IOERR_SHMMAP : SQLITE_OK);
}
static int    jShmLock(sqlite3_file *f,int offset,int n,int flags){ return jvm_shm_lock(CONN(f),NID(f),NAME(f),offset,n,flags); }
static int    gShmSync = 0;            /* 1 = 커넥션별 메모리 모드: barrier 마다 JVM 이 wal-index 사본을 동기화 */
static void   jShmBarrier(sqlite3_file *f){
    __atomic_thread_fence(__ATOMIC_SEQ_CST);
    if(gShmSync) jvm_shm_barrier(CONN(f),NID(f),NAME(f));
}

/* install_jvm_vfs 전에 JVM 이 1회 호출 (커넥션별 메모리 모드에서만). */
__attribute__((export_name("jvm_set_shm_sync")))
void jvm_set_shm_sync(int on){ gShmSync=on; }
static int    jShmUnmap(sqlite3_file *f,int deleteFlag){ return jvm_shm_unmap(CONN(f),NID(f),NAME(f),deleteFlag); }

static const sqlite3_io_methods JVM_IO = {
    2,                                   /* iVersion (2 = shm 지원) */
    jClose, jRead, jWrite, jTruncate, jSync, jFileSize,
    jLock, jUnlock, jCheckReserved, jFileControl, jSectorSize, jDeviceChar,
    jShmMap, jShmLock, jShmBarrier, jShmUnmap
};

static int jOpen(sqlite3_vfs *v,const char *zName,sqlite3_file *pFile,int flags,int *pOut){
    JvmFile *p=(JvmFile *)pFile;
    memset(p,0,sizeof(JvmFile));
    int isMain = zName && (flags & SQLITE_OPEN_MAIN_DB) && !(flags & SQLITE_OPEN_DELETEONCLOSE);
    if(isMain){
        int orc=jvm_open_main(zName);
        if(orc!=SQLITE_OK) return orc;
    }
    int isHost = gNative && zName && (flags & (SQLITE_OPEN_MAIN_DB|SQLITE_OPEN_WAL)) && !(flags & SQLITE_OPEN_DELETEONCLOSE);
    if(isHost){
        int h=jvm_f_open(zName,flags);
        if(h<=0){ if(isMain) jvm_close_main(zName); return h<0 ? -h : SQLITE_CANTOPEN; }
        p->hf=h;
        if(pOut) *pOut=flags;
        strncpy(p->zName,zName,sizeof(p->zName)-1);
        p->ownsMain=isMain;
        p->nameId=jvm_name_id(p->zName);   /* 페이지 캐시는 안 씀 (다른 프로세스가 쓰므로) */
        p->base.pMethods=&JVM_IO;
        return SQLITE_OK;
    }
    p->real=(sqlite3_file *)sqlite3_malloc(gOrig->szOsFile);
    if(!p->real){ if(isMain) jvm_close_main(zName); return SQLITE_NOMEM; }
    int rc=gOrig->xOpen(gOrig,zName,p->real,flags,pOut);
    if(rc!=SQLITE_OK){ sqlite3_free(p->real); if(isMain) jvm_close_main(zName); return rc; }
    if(zName) strncpy(p->zName,zName,sizeof(p->zName)-1);
    p->ownsMain=isMain;
    if(zName && (flags & (SQLITE_OPEN_MAIN_DB|SQLITE_OPEN_WAL)) && !(flags & SQLITE_OPEN_DELETEONCLOSE)){
        p->pcId=jvm_pc_open(p->zName,(flags & SQLITE_OPEN_WAL)?2:1);
        p->nameId=jvm_name_id(p->zName);   /* 이름 수가 유한한 파일만 intern (임시 파일 이름은 매번 새로움) */
    }
    p->base.pMethods=&JVM_IO;
    return SQLITE_OK;
}

static int jDelete(sqlite3_vfs *v,const char *zName,int syncDir){
    int rc=gOrig->xDelete(gOrig,zName,syncDir);
    if(zName) jvm_pc_drop(zName);
    return rc;
}

/* JVM 이 _initialize 후 1회 호출: jvmvfs 를 기본 VFS 로 등록 */
__attribute__((export_name("install_jvm_vfs")))
int install_jvm_vfs(void){
    gOrig=sqlite3_vfs_find(0);
    if(!gOrig) return 1;
    gJvmVfs=*gOrig;                       /* 나머지 vfs 메서드(delete/access/randomness/time…)는 그대로 위임 */
    gJvmVfs.zName="jvmvfs";
    gJvmVfs.szOsFile=sizeof(JvmFile);
    gJvmVfs.pNext=0;
    gJvmVfs.xOpen=jOpen;
    gJvmVfs.xDelete=jDelete;
    return sqlite3_vfs_register(&gJvmVfs, 1 /*makeDefault*/);
}

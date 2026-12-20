/*
 * jvm_pcache.c — 커넥션(캐시)마다 따로 잠그는 페이지 캐시 + 고정 힙 압박 시 다른 캐시 페이지를 tryLock 으로 회수
 * (BUILD.md §54, 실험 브랜치 duet/pcache2-exp). sqlite3_unit.c 가 아말감 뒤에 #include 한다 — mem0,
 * sqlite3HeapNearlyFull, sqlite3BeginBenignMalloc 같은 아말감 내부 심볼을 쓰기 때문.
 *
 * 왜: §52 에서 ENABLE_MEMORY_MANAGEMENT 를 빼자 SHARED 1w+8r 쓰기 굶음은 풀렸지만, pcache1 의 커넥션별 캐시는
 * soft limit 에서 "자기" LRU 만 재활용하므로 고정 힙(§17) 24커넥션 8MiB 에서 놀고 있는 캐시들이 풀을 쥐고 놓지 않아
 * 정렬이 NOMEM. MM 을 되살리면 sqlite3_release_memory 가 다른 커넥션 페이지를 풀어 주지만 그 대가가 통합 캐시
 * (LRU 뮤텍스 하나). 여기서는 둘을 떼어낸다:
 *   - 캐시는 커넥션(pager)마다 하나, 자기 해시 + LRU. 고정 힙 모드에서만 캐시마다 FAST 뮤텍스를 둔다
 *     (평소에는 pcache1 의 분리 캐시처럼 뮤텍스 없음 — 캐시는 그 커넥션의 db 뮤텍스 아래에서만 불린다).
 *   - 고정 힙 모드에서 할당기를 감싸, soft limit 근처(mem0.nearlyFull)이거나 memsys5 가 NULL 을 줄 때
 *     mem0 뮤텍스를 놓고(sqlite3MallocAlarm 과 같은 방식) 등록된 다른 캐시들의 고정 해제(unpinned) 페이지를
 *     tryLock 으로만 잡아 푼 뒤 다시 할당한다. 막힌 캐시는 건너뛴다 → 누구도 남의 캐시를 기다리지 않는다.
 *
 * 주소 불변식(§16): 페이지 버퍼는 선형 메모리(sqlite3_malloc)에 있고 캐시에 있는 동안 움직이지 않는다.
 * 회수는 pcache.c 가 xUnpin 으로 넘긴(= nRef 0, clean) 페이지만 한다 — pcache.c 는 그 페이지를 더 기억하지 않고
 * 다음에 xFetch 로 다시 묻는다. pcache1 의 통합 캐시가 다른 커넥션 페이지를 재활용하던 것과 같은 계약.
 *
 * 잠금 순서: 캐시 뮤텍스 → mem0 (페이지 할당). 반대 방향(할당 중 회수)은 mem0 를 놓은 뒤 등록부·캐시를
 * 전부 tryLock 으로만 잡는다. 등록부를 막고 잡는 건 xCreate/xDestroy 뿐이고 그때 다른 것을 쥐고 있지 않다.
 */

typedef struct JPage JPage;
typedef struct JCache JCache;

struct JPage {
  sqlite3_pcache_page page;   /* pBuf = 할당 시작, pExtra = pBuf + szPage */
  unsigned iKey;
  int isPinned;
  JPage *pNext;               /* 해시 체인 */
  JPage *pLruNext, *pLruPrev; /* 고정 해제 상태일 때만 LRU 에 */
};
/* 빈 버퍼 목록: 버린 페이지(잘라내기·discard)의 버퍼를 바로 free 하지 않고 다음 xFetch 에 다시 쓴다.
 * pcache1 의 묶음 할당(SQLITE_DEFAULT_PCACHE_INITSZ)과 같은 목적 — 다른 커넥션의 쓰기 뒤 pager_reset →
 * xTruncate(0) → 다시 읽기마다 malloc/free 가 dlmalloc 전역 락을 오가지 않게. */
#define J_FREE_CAP_NORMAL 64
#define J_FREE_CAP_CROSS  16

struct JCache {
  int szPage, szExtra, szAlloc, bPurgeable;
  unsigned nMax, n90pct;      /* cache_size (페이지) */
  unsigned nPage;             /* 해시에 있는 페이지 수 */
  unsigned nLru;              /* 그중 고정 해제 (재활용 가능) */
  unsigned nHash, iMaxKey;
  JPage **apHash;
  JPage *pFree;               /* 빈 버퍼 목록 (pNext 로 연결) */
  unsigned nFree, nFreeCap;
  JPage lru;                  /* 앵커: lru.pLruNext = 가장 최근, lru.pLruPrev = 가장 오래된 */
  sqlite3_mutex *mutex;       /* 고정 힙 모드에서만 (회수 스레드와 공유) */
  JCache *pRegNext, *pRegPrev;
  int bRegistered;
};

static struct {
  int bCross;                 /* 고정 힙 모드: 캐시 간 회수 켜짐 */
  sqlite3_mutex *mutex;       /* 등록부 */
  JCache reg;                 /* 등록부 원형 리스트 앵커 */
  JCache *pRotor;             /* 다음 회수를 시작할 캐시 (돌아가며) */
  sqlite3_mem_methods orig;   /* 감싼 memsys5 */
  volatile unsigned nReleasedPages, nReleaseCalls, nRetrySuccess;
} gJ;

#define JROUND8(x) (((x)+7)&~7)

static JPage *jPageOf(sqlite3_pcache_page *pp){ return (JPage*)pp; }

/* ── LRU / 해시 (캐시 뮤텍스 아래) ─────────────────────────────────────── */
static void jLruRemove(JCache *c, JPage *p){
  p->pLruPrev->pLruNext = p->pLruNext;
  p->pLruNext->pLruPrev = p->pLruPrev;
  p->pLruNext = p->pLruPrev = 0;
  c->nLru--;
}
static void jLruPushHead(JCache *c, JPage *p){
  p->pLruNext = c->lru.pLruNext;
  p->pLruPrev = &c->lru;
  c->lru.pLruNext->pLruPrev = p;
  c->lru.pLruNext = p;
  c->nLru++;
}
static void jHashRemove(JCache *c, JPage *p){
  JPage **pp = &c->apHash[p->iKey & (c->nHash-1)];
  while( *pp!=p ) pp = &(*pp)->pNext;
  *pp = p->pNext;
}
static void jHashInsert(JCache *c, JPage *p){
  unsigned h = p->iKey & (c->nHash-1);
  p->pNext = c->apHash[h];
  c->apHash[h] = p;
}
/* 해시에서 빼고 버퍼 해제. LRU 에 있으면 먼저 뺀다. keep 이면 빈 버퍼 목록에 (자리가 있을 때). */
static void jDropPage(JCache *c, JPage *p, int keep){
  if( !p->isPinned ) jLruRemove(c, p);
  jHashRemove(c, p);
  c->nPage--;
  if( keep && c->nFree<c->nFreeCap ){
    p->pNext = c->pFree; c->pFree = p; c->nFree++;
  }else{
    sqlite3_free(p->page.pBuf);
  }
}
static void jFreePage(JCache *c, JPage *p){ jDropPage(c, p, 0); }
static void jDrainFree(JCache *c){
  while( c->pFree ){ JPage *p = c->pFree; c->pFree = p->pNext; sqlite3_free(p->page.pBuf); }
  c->nFree = 0;
}
static void jEnforceMax(JCache *c, unsigned nMax){
  while( c->nPage>nMax && c->nLru>0 ){
    jFreePage(c, c->lru.pLruPrev);
  }
}
static void jResizeHash(JCache *c){
  unsigned nNew = c->nHash ? c->nHash*2 : 256;
  JPage **a;
  if( c->nHash ) sqlite3BeginBenignMalloc();
  a = (JPage**)sqlite3MallocZero(sizeof(JPage*)*(u64)nNew);
  if( c->nHash ) sqlite3EndBenignMalloc();
  if( a ){
    unsigned i;
    for(i=0; i<c->nHash; i++){
      JPage *p = c->apHash[i], *pNext;
      for(; p; p=pNext){ pNext = p->pNext; p->pNext = a[p->iKey & (nNew-1)]; a[p->iKey & (nNew-1)] = p; }
    }
    sqlite3_free(c->apHash);
    c->apHash = a;
    c->nHash = nNew;
  }
}

/* ── 다른 캐시에서 회수 (mem0 를 쥐지 않은 상태로 호출) ─────────────────── */
static sqlite3_int64 jReleaseOthers(sqlite3_int64 nReq){
  sqlite3_int64 nFree = 0;
  JCache *start, *c;
  if( !gJ.bCross || !gJ.mutex ) return 0;
  if( sqlite3_mutex_try(gJ.mutex)!=SQLITE_OK ) return 0;  /* 다른 스레드가 이미 회수 중 */
  gJ.nReleaseCalls++;
  start = gJ.pRotor ? gJ.pRotor : gJ.reg.pRegNext;
  c = start;
  if( c!=&gJ.reg ) do{
    if( c!=&gJ.reg && c->bPurgeable && (c->nLru>0 || c->nFree>0) && sqlite3_mutex_try(c->mutex)==SQLITE_OK ){
      /* 한 캐시에서 너무 많이 빼지 않도록 한 번에 최대 절반 (최소 1). 돌아가며 나눠 뺀다. */
      unsigned nTake = c->nLru/2 + 1;
      while( c->pFree && nFree<nReq ){
        JPage *q = c->pFree; c->pFree = q->pNext; c->nFree--;
        nFree += c->szAlloc;
        sqlite3_free(q->page.pBuf);
        gJ.nReleasedPages++;
      }
      while( nTake-- > 0 && c->nLru>0 && nFree<nReq ){
        nFree += c->szAlloc;
        jFreePage(c, c->lru.pLruPrev);
        gJ.nReleasedPages++;
      }
      sqlite3_mutex_leave(c->mutex);
    }
    c = c->pRegNext;
  }while( c!=start && nFree<nReq );
  gJ.pRotor = (c==&gJ.reg) ? gJ.reg.pRegNext : c;
  sqlite3_mutex_leave(gJ.mutex);
  return nFree;
}

/* ── 할당기 래퍼 (고정 힙 모드 = bMemstat, 항상 mem0.mutex 아래에서 불린다) ── */
static void *jMemMalloc(int n){
  void *p;
  int i;
  if( AtomicLoad(&mem0.nearlyFull) ){
    sqlite3_mutex_leave(mem0.mutex);
    jReleaseOthers(n);
    sqlite3_mutex_enter(mem0.mutex);
  }
  p = gJ.orig.xMalloc(n);
  for(i=0; p==0 && i<4; i++){
    sqlite3_int64 got;
    sqlite3_mutex_leave(mem0.mutex);
    got = jReleaseOthers((sqlite3_int64)n << (i+1));  /* 버디 단편화: 요청보다 넉넉히 */
    sqlite3_mutex_enter(mem0.mutex);
    p = gJ.orig.xMalloc(n);
    if( p ) gJ.nRetrySuccess++;
    if( got==0 ) break;
  }
  return p;
}
static void *jMemRealloc(void *pOld, int n){
  void *p = gJ.orig.xRealloc(pOld, n);
  int i;
  for(i=0; p==0 && i<4; i++){
    sqlite3_int64 got;
    sqlite3_mutex_leave(mem0.mutex);
    got = jReleaseOthers((sqlite3_int64)n << (i+1));
    sqlite3_mutex_enter(mem0.mutex);
    p = gJ.orig.xRealloc(pOld, n);
    if( p ) gJ.nRetrySuccess++;
    if( got==0 ) break;
  }
  return p;
}
static void jMemFree(void *p){ gJ.orig.xFree(p); }
static int jMemSize(void *p){ return gJ.orig.xSize(p); }
static int jMemRoundup(int n){ return gJ.orig.xRoundup(n); }
static int jMemInit(void *a){ return gJ.orig.xInit(gJ.orig.pAppData); }
static void jMemShutdown(void *a){ gJ.orig.xShutdown(gJ.orig.pAppData); }

/* ── sqlite3_pcache_methods2 ─────────────────────────────────────────── */
static int jInit(void *pArg){
  (void)pArg;
  gJ.reg.pRegNext = gJ.reg.pRegPrev = &gJ.reg;
  gJ.pRotor = 0;
  if( gJ.bCross && sqlite3GlobalConfig.bCoreMutex ){
    gJ.mutex = sqlite3MutexAlloc(SQLITE_MUTEX_FAST);
    if( !gJ.mutex ) return SQLITE_NOMEM;
  }
  return SQLITE_OK;
}
static void jShutdown(void *pArg){
  (void)pArg;
  sqlite3_mutex_free(gJ.mutex);
  gJ.mutex = 0;
}

static sqlite3_pcache *jCreate(int szPage, int szExtra, int bPurgeable){
  JCache *c = (JCache*)sqlite3MallocZero(sizeof(JCache));
  if( !c ) return 0;
  c->szPage = szPage;
  c->szExtra = szExtra;
  c->szAlloc = JROUND8(szPage) + JROUND8(szExtra) + JROUND8((int)sizeof(JPage));
  c->bPurgeable = bPurgeable ? 1 : 0;
  c->nMax = bPurgeable ? 10 : 0xffffffff;  /* pcache.c 가 곧 xCachesize 를 부른다 */
  c->n90pct = c->nMax*9/10;
  c->lru.pLruNext = c->lru.pLruPrev = &c->lru;
  c->nFreeCap = gJ.bCross ? J_FREE_CAP_CROSS : J_FREE_CAP_NORMAL;
  jResizeHash(c);
  if( !c->apHash ){ sqlite3_free(c); return 0; }
  if( gJ.bCross && gJ.mutex ){
    c->mutex = sqlite3MutexAlloc(SQLITE_MUTEX_FAST);
    if( !c->mutex ){ sqlite3_free(c->apHash); sqlite3_free(c); return 0; }
    if( c->bPurgeable ){
      sqlite3_mutex_enter(gJ.mutex);
      c->pRegNext = gJ.reg.pRegNext; c->pRegPrev = &gJ.reg;
      gJ.reg.pRegNext->pRegPrev = c; gJ.reg.pRegNext = c;
      c->bRegistered = 1;
      sqlite3_mutex_leave(gJ.mutex);
    }
  }
  return (sqlite3_pcache*)c;
}

static void jCachesize(sqlite3_pcache *p, int nMax){
  JCache *c = (JCache*)p;
  if( !c->bPurgeable ) return;
  sqlite3_mutex_enter(c->mutex);
  c->nMax = (unsigned)(nMax>0 ? nMax : 1);
  c->n90pct = c->nMax*9/10;
  jEnforceMax(c, c->nMax);
  sqlite3_mutex_leave(c->mutex);
}

static int jPagecount(sqlite3_pcache *p){
  JCache *c = (JCache*)p;
  int n;
  sqlite3_mutex_enter(c->mutex);
  n = (int)c->nPage;
  sqlite3_mutex_leave(c->mutex);
  return n;
}

static sqlite3_pcache_page *jFetch(sqlite3_pcache *pc, unsigned iKey, int createFlag){
  JCache *c = (JCache*)pc;
  JPage *p;
  int pressure;
  unsigned nPinned;
  sqlite3_mutex_enter(c->mutex);
  p = c->apHash[iKey & (c->nHash-1)];
  while( p && p->iKey!=iKey ) p = p->pNext;
  if( p ){
    if( !p->isPinned ){ jLruRemove(c, p); p->isPinned = 1; }
    sqlite3_mutex_leave(c->mutex);
    return &p->page;
  }
  if( createFlag==0 ){ sqlite3_mutex_leave(c->mutex); return 0; }

  pressure = c->mutex!=0 && sqlite3HeapNearlyFull();
  nPinned = c->nPage - c->nLru;
  if( createFlag==1 && ( nPinned>=c->n90pct || (pressure && c->nLru<nPinned) ) ){
    sqlite3_mutex_leave(c->mutex);
    return 0;   /* pcache.c 가 dirty 페이지를 spill 하고 createFlag=2 로 다시 묻는다 */
  }
  if( c->nPage>=c->nHash ) jResizeHash(c);

  if( c->bPurgeable && c->nLru>0 && (c->nPage+1>=c->nMax || pressure) ){
    /* 자기 LRU 에서 재활용 — 같은 캐시라 크기가 같다. 버퍼 주소는 이제 새 키의 것. */
    p = c->lru.pLruPrev;
    jLruRemove(c, p);
    jHashRemove(c, p);
    c->nPage--;
  }else if( c->pFree ){
    p = c->pFree; c->pFree = p->pNext; c->nFree--;
  }else{
    void *buf;
    if( createFlag==1 ) sqlite3BeginBenignMalloc();
    buf = sqlite3Malloc((u64)c->szAlloc);
    if( createFlag==1 ) sqlite3EndBenignMalloc();
    if( !buf ){ sqlite3_mutex_leave(c->mutex); return 0; }
    p = (JPage*)((char*)buf + JROUND8(c->szPage) + JROUND8(c->szExtra));
    p->page.pBuf = buf;
    p->page.pExtra = (char*)buf + JROUND8(c->szPage);
  }
  p->iKey = iKey;
  p->isPinned = 1;
  p->pLruNext = p->pLruPrev = 0;
  *(void**)p->page.pExtra = 0;
  jHashInsert(c, p);
  c->nPage++;
  if( iKey>c->iMaxKey ) c->iMaxKey = iKey;
  sqlite3_mutex_leave(c->mutex);
  return &p->page;
}

static void jUnpin(sqlite3_pcache *pc, sqlite3_pcache_page *pp, int discard){
  JCache *c = (JCache*)pc;
  JPage *p = jPageOf(pp);
  sqlite3_mutex_enter(c->mutex);
  if( discard || !c->bPurgeable ){
    p->isPinned = 1;   /* jDropPage 가 LRU 에서 빼지 않도록 */
    jDropPage(c, p, 1);
  }else{
    p->isPinned = 0;
    jLruPushHead(c, p);
    if( c->nPage>c->nMax ) jEnforceMax(c, c->nMax);
  }
  sqlite3_mutex_leave(c->mutex);
}

static void jRekey(sqlite3_pcache *pc, sqlite3_pcache_page *pp, unsigned oldKey, unsigned newKey){
  JCache *c = (JCache*)pc;
  JPage *p = jPageOf(pp);
  (void)oldKey;
  sqlite3_mutex_enter(c->mutex);
  jHashRemove(c, p);
  p->iKey = newKey;
  jHashInsert(c, p);
  if( newKey>c->iMaxKey ) c->iMaxKey = newKey;
  sqlite3_mutex_leave(c->mutex);
}

static void jTruncate(sqlite3_pcache *pc, unsigned iLimit){
  JCache *c = (JCache*)pc;
  sqlite3_mutex_enter(c->mutex);
  if( iLimit<=c->iMaxKey ){
    unsigned i;
    for(i=0; i<c->nHash; i++){
      JPage *p = c->apHash[i], *pNext;
      for(; p; p=pNext){
        pNext = p->pNext;
        if( p->iKey>=iLimit ) jDropPage(c, p, 1);
      }
    }
    c->iMaxKey = iLimit ? iLimit-1 : 0;
  }
  sqlite3_mutex_leave(c->mutex);
}

static void jShrink(sqlite3_pcache *pc){
  JCache *c = (JCache*)pc;
  sqlite3_mutex_enter(c->mutex);
  jEnforceMax(c, 0);
  jDrainFree(c);
  sqlite3_mutex_leave(c->mutex);
}

static void jDestroy(sqlite3_pcache *pc){
  JCache *c = (JCache*)pc;
  unsigned i;
  if( c->bRegistered ){
    sqlite3_mutex_enter(gJ.mutex);   /* 회수 중인 스레드가 이 캐시를 쥐고 있으면 끝날 때까지 기다린다 */
    if( gJ.pRotor==c ) gJ.pRotor = 0;
    c->pRegPrev->pRegNext = c->pRegNext;
    c->pRegNext->pRegPrev = c->pRegPrev;
    sqlite3_mutex_leave(gJ.mutex);
  }
  for(i=0; i<c->nHash; i++){
    JPage *p = c->apHash[i], *pNext;
    for(; p; p=pNext){ pNext = p->pNext; sqlite3_free(p->page.pBuf); }
  }
  jDrainFree(c);
  sqlite3_free(c->apHash);
  sqlite3_mutex_free(c->mutex);
  sqlite3_free(c);
}

static const sqlite3_pcache_methods2 J_PCACHE = {
  1, 0, jInit, jShutdown, jCreate, jCachesize, jPagecount, jFetch, jUnpin, jRekey, jTruncate, jDestroy, jShrink
};

/* sqlite3_initialize 전에 (jvm_config_fixed_heap 뒤, install_jvm_vfs 전) 1회.
 * mode 0 = SQLite 기본 pcache1, 1 = 이 캐시. 고정 힙(SQLITE_CONFIG_HEAP)이 이미 설정돼 있으면 캐시 간 회수와
 * 할당기 래퍼도 켠다. */
__attribute__((export_name("jvm_config_pcache")))
int jvm_config_pcache(int mode){
  int rc;
  if( mode==0 ) return SQLITE_OK;
  gJ.bCross = sqlite3GlobalConfig.pHeap!=0 && sqlite3GlobalConfig.bMemstat;
  if( gJ.bCross ){
    sqlite3_mem_methods w;
    rc = sqlite3_config(SQLITE_CONFIG_GETMALLOC, &gJ.orig);
    if( rc ) return rc;
    w = gJ.orig;
    w.xMalloc = jMemMalloc; w.xFree = jMemFree; w.xRealloc = jMemRealloc;
    w.xSize = jMemSize; w.xRoundup = jMemRoundup; w.xInit = jMemInit; w.xShutdown = jMemShutdown;
    w.pAppData = 0;
    rc = sqlite3_config(SQLITE_CONFIG_MALLOC, &w);
    if( rc ) return rc;
  }
  return sqlite3_config(SQLITE_CONFIG_PCACHE2, &J_PCACHE);
}

/* 진단: 회수한 페이지 수 / 회수 호출 수 / 회수 뒤 재할당 성공 수 */
__attribute__((export_name("jvm_pcache_stat")))
int jvm_pcache_stat(int which){
  switch( which ){
    case 0: return (int)gJ.nReleasedPages;
    case 1: return (int)gJ.nReleaseCalls;
    case 2: return (int)gJ.nRetrySuccess;
    case 3: return gJ.bCross;
  }
  return -1;
}

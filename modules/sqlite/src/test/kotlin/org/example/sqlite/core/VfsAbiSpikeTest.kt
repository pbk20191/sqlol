package org.example.sqlite.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 스파이크 1/2 — `os_jvm.c` 를 Kotlin 으로 대체하려면 먼저 **구조체 ABI 를 정확히 읽을 수 있어야** 한다.
 *
 * `sqlite3_vfs`/`sqlite3_io_methods` 는 sqlite3.h 의 **공개 ABI** 다. Kotlin 이 이걸 조립하려면
 * 필드 오프셋을 손으로 맞춰야 하는데, 틀리면 컴파일 오류도 링크 오류도 없이 **조용히 이상하게 돈다** —
 * 이 트랙에서 가장 위험한 지점이다. 그래서 쓰기 전에 **읽기로 먼저 검증**한다:
 * 이미 등록돼 있는 `jvmvfs`(= `os_jvm.c` 가 만든 것)를 되읽어 **아는 값과 대조**한다.
 *
 * 예측 레이아웃 (wasm32 — 포인터·int 전부 4바이트):
 * ```
 * sqlite3_vfs         0 iVersion  4 szOsFile  8 mxPathname  12 pNext  16 zName  20 pAppData
 *                    24 xOpen    28 xDelete  32 xAccess    36 xFullPathname ...
 * sqlite3_io_methods  0 iVersion  4 xClose    8 xRead       12 xWrite  16 xTruncate  20 xSync
 *                    24 xFileSize 28 xLock   32 xUnlock    36 xCheckReservedLock  40 xFileControl
 *                    44 xSectorSize  48 xDeviceCharacteristics  52 xShmMap  56 xShmLock
 *                    60 xShmBarrier  64 xShmUnmap
 * ```
 * 대조에 쓰는 **독립적으로 아는 값**:
 *  - `zName` 이 가리키는 문자열 = `"jvmvfs"`  ← 오프셋 16 이 맞다는 강한 증거
 *  - `szOsFile` = `sizeof(JvmFile)` = `pMethods(4) + real(4) + fid(4)` = **12**
 *  - `iVersion` ≥ 1, `mxPathname` > 0
 *  - `io_methods.iVersion` = **2** (`os_jvm.c` 의 `JVM_IO` 첫 필드 — shm 지원)
 */
class VfsAbiSpikeTest {

    private object Vfs {
        const val I_VERSION = 0
        const val SZ_OS_FILE = 4
        const val MX_PATHNAME = 8
        const val P_NEXT = 12
        const val Z_NAME = 16
        const val X_OPEN = 24
    }

    private object Io {
        const val I_VERSION = 0
        const val X_CLOSE = 4
        const val X_READ = 8
        const val X_SHM_BARRIER = 60
        const val X_SHM_UNMAP = 64
    }

    /**
     * **확장 진입점 규약** — `sqlite3_jvmwasi_init` 은 `SQLITE_OK`(0)를 돌려줘야 한다.
     *
     * `jvm_wasi_extension_install` 이 그 함수를 `sqlite3_auto_extension` 에 걸므로 **커넥션마다**
     * 불린다. `sqlite3AutoLoadExtensions` 는
     * `if( xInit && (rc = xInit(db, &zErrmsg, pThunk))!=0 ){ ... 오류 ... }`
     * 로 검사한다(sqlite3.c 실측). 따라서 VFS 확장의 흔한 관례인
     * `SQLITE_OK_LOAD_PERMANENTLY`(256, ext/misc/memvfs.c) 를 돌려주면 **모든 커넥션 열기가
     * 실패한다** — 그 상수는 `sqlite3_load_extension` 전용이다.
     *
     * 커넥션을 두 번 여는 것으로 충분히 검사된다: 등록이 idempotent 여야 하고(`gRegistered`),
     * 매번의 auto-extension 호출이 0 을 내야 열린다.
     */
    @Test
    fun `auto_extension 진입점이 커넥션마다 OK 를 낸다`() {
        JvmVfsRuntime().use { rt ->
            repeat(2) { n ->
                val pp = rt.malloc(4)
                val rc = rt.exports.sqlite3Open(rt.cString(":memory:"), pp)
                assertEquals(
                    0, rc,
                    "커넥션 ${n + 1} 열기 실패 rc=$rc — 진입점이 0 이 아닌 값을 냈을 가능성 " +
                        "(SQLITE_OK_LOAD_PERMANENTLY 금지)",
                )
                val db = rt.mem.readInt(pp)
                // 여전히 우리 VFS 가 기본이어야 한다 (등록이 뒤집히지 않았는가)
                assertEquals("jvmvfs", rt.mem.readCString(rt.mem.readInt(rt.exports.sqlite3VfsFind(0) + 16)))
                rt.exports.sqlite3CloseV2(db)
            }
        }
    }

    @Test
    fun `등록된 jvmvfs 구조체를 Kotlin 이 정확히 읽는다`() {
        JvmVfsRuntime().use { rt ->
            val vfs = rt.exports.sqlite3VfsFind(0)
            assertTrue(vfs != 0, "기본 VFS 를 못 찾았다")

            val zName = rt.mem.readInt(vfs + Vfs.Z_NAME)
            val name = rt.mem.readCString(zName)
            val szOsFile = rt.mem.readInt(vfs + Vfs.SZ_OS_FILE)
            val iVersion = rt.mem.readInt(vfs + Vfs.I_VERSION)
            val mxPathname = rt.mem.readInt(vfs + Vfs.MX_PATHNAME)
            val xOpen = rt.mem.readInt(vfs + Vfs.X_OPEN)
            println(
                "[vfs-abi] vfs@$vfs zName='$name' szOsFile=$szOsFile " +
                    "iVersion=$iVersion mxPathname=$mxPathname xOpen(slot)=$xOpen",
            )

            // 이 셋이 동시에 맞으면 오프셋 0/4/8/16 이 맞다고 봐도 된다
            assertEquals("jvmvfs", name, "zName 오프셋(16)이 틀렸다 — 레이아웃 가정 재검토")
            assertEquals(12, szOsFile, "szOsFile = sizeof(JvmFile) = pMethods+real+fid = 12 이어야 한다")
            assertTrue(iVersion in 1..3, "iVersion 이 범위 밖: $iVersion")
            assertTrue(mxPathname > 0, "mxPathname 이 0 이하: $mxPathname")
            assertTrue(xOpen > 0, "xOpen 이 비었다 — 함수 포인터는 테이블 인덱스라 0 이 아니어야 한다")

            // 파일을 하나 열어 io_methods 도 같은 방식으로 검증한다
            val db = rt.openDb(":memory:")
            rt.exports.sqlite3CloseV2(db)
        }
    }

    @Test
    fun `열린 파일의 io_methods vtable 을 읽는다`() {
        val dir = java.nio.file.Files.createTempDirectory("abi")
        JvmVfsRuntime(mapOf("/db" to dir)).use { rt ->
            try {
                val db = rt.openDb("/db/abi.db")
                // sqlite3_file* 를 얻는다 — file_control(SQLITE_FCNTL_FILE_POINTER=7)
                val pp = rt.malloc(4)
                val rc = rt.exports.sqlite3FileControl(db, rt.cString("main"), 7, pp)
                assertEquals(0, rc, "file_control(FILE_POINTER) 실패")
                val file = rt.mem.readInt(pp)
                assertTrue(file != 0, "sqlite3_file* 이 0")

                // sqlite3_file 의 첫 필드가 pMethods
                val methods = rt.mem.readInt(file)
                val ioVersion = rt.mem.readInt(methods + Io.I_VERSION)
                val xClose = rt.mem.readInt(methods + Io.X_CLOSE)
                val xRead = rt.mem.readInt(methods + Io.X_READ)
                val xBarrier = rt.mem.readInt(methods + Io.X_SHM_BARRIER)
                val xShmUnmap = rt.mem.readInt(methods + Io.X_SHM_UNMAP)
                println(
                    "[vfs-abi] file@$file methods@$methods iVersion=$ioVersion " +
                        "xClose=$xClose xRead=$xRead xShmBarrier=$xBarrier xShmUnmap=$xShmUnmap",
                )

                assertEquals(2, ioVersion, "JVM_IO 의 iVersion 은 2 (shm 지원) — 오프셋 0 확인")
                for ((n, v) in listOf("xClose" to xClose, "xRead" to xRead,
                        "xShmBarrier" to xBarrier, "xShmUnmap" to xShmUnmap)) {
                    assertTrue(v > 0, "$n 이 0 — 오프셋이 구조체 밖이거나 레이아웃이 다르다")
                }
                // 마지막 필드(64) 다음이 v2 의 끝. 그 너머는 다른 데이터라 값이 달라야 정상이다.
                assertTrue(
                    listOf(xClose, xRead, xBarrier, xShmUnmap).distinct().size == 4,
                    "vtable 항목이 겹친다 — 오프셋이 틀렸을 가능성",
                )
                // JvmFile = { pMethods, real, fid } — real 의 vtable 이 **위임 대상**(WASI 원본)이다.
                // 파일 종류(main/journal/wal)마다 원본 vtable 이 다른지가 설계를 가른다.
                fun realMethodsOf(fp: Int): Int = rt.mem.readInt(rt.mem.readInt(fp + 4))
                rt.exec(db, "PRAGMA journal_mode=WAL")
                rt.exec(db, "CREATE TABLE t(x)")
                rt.exec(db, "INSERT INTO t VALUES(1)")

                val mainReal = realMethodsOf(file)
                val ppJ = rt.malloc(4)
                // SQLITE_FCNTL_JOURNAL_POINTER = 28
                val rcJ = rt.exports.sqlite3FileControl(db, rt.cString("main"), 28, ppJ)
                val journal = if (rcJ == 0) rt.mem.readInt(ppJ) else 0
                val journalReal = if (journal != 0) realMethodsOf(journal) else 0
                println(
                    "[vfs-abi] 원본(WASI) vtable — main=$mainReal journal/wal=$journalReal " +
                        "(rc=$rcJ) 같은가=${mainReal == journalReal}",
                )
                assertTrue(mainReal > 0, "main 의 원본 vtable 을 못 읽었다")

                // **위임 실증** — 호스트가 vtable 의 함수 포인터로 wasm 을 되부를 수 있는가.
                // os_jvm.c 의 9개 위임 메서드(jRead/jWrite/...)를 Kotlin 으로 옮기려면 이게 돼야 한다.
                // 여기서는 원본 xFileSize(오프셋 24)를 골랐다 — 부작용이 없고 결과를 검증할 수 있다.
                val realFile = rt.mem.readInt(file + 4)
                val xFileSizeSlot = rt.mem.readInt(mainReal + 24)
                val table = rt.main.table(0)
                val out = rt.malloc(8)
                val results = table.instance(xFileSizeSlot)!!.getMachine().call(
                    table.ref(xFileSizeSlot),
                    longArrayOf(realFile.toLong(), out.toLong()),
                )
                val sizeViaVtable = rt.mem.readLong(out)
                val sizeOnDisk = java.nio.file.Files.size(dir.resolve("abi.db"))
                println(
                    "[vfs-abi] 위임 호출: slot=$xFileSizeSlot rc=${results[0]} " +
                        "size(vtable)=$sizeViaVtable size(디스크)=$sizeOnDisk",
                )
                assertEquals(0L, results[0], "원본 xFileSize 가 실패했다")
                assertEquals(sizeOnDisk, sizeViaVtable, "vtable 경유로 읽은 크기가 디스크와 다르다")

                rt.exports.sqlite3CloseV2(db)
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    }
}

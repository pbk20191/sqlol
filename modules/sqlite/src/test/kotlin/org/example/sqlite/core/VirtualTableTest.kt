package org.example.sqlite.core

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** BUILD.md §30 — Java/Kotlin 가상 테이블 (저수준 API). */
class VirtualTableTest {

    @Test
    fun `C 모듈 구조체가 export 된다`() {
        SqliteDataSource(Files.createTempDirectory("vt1"), "v.db").use { ds ->
            ds.getConnection().use { con ->
                val (normal, eponymousOnly) = con.submitTask { it.x.jvmVtModule(0) to it.x.jvmVtModule(1) }
                assertTrue(normal != 0 && eponymousOnly != 0)
                assertNotEquals(normal, eponymousOnly)
            }
        }
    }
}

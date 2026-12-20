package org.example.sqlite.jdbc

import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `jdbc:sqlite:file:...` URI (리뷰 2026-12-19, archive/wasmgc-bridge 6a201bc 에서 이식 §48) — 전엔 `./file:/...` 상대 경로 파일을 만들었다. */
class FileUriTest {
    @Test
    fun `file 절대 경로와 file 세 슬래시 URI`() {
        val dir = Files.createTempDirectory("furi")
        val a = dir.resolve("a b.db")
        DriverManager.getConnection("jdbc:sqlite:file:" + a.toString().replace(" ", "%20")).use { c ->
            c.createStatement().use { it.executeUpdate("CREATE TABLE t(x)"); it.executeUpdate("INSERT INTO t VALUES(1)") }
        }
        assertTrue(Files.exists(a), "퍼센트 디코딩한 경로에 만든다")
        assertFalse(java.io.File("file:").exists(), "작업 디렉터리에 file: 디렉터리를 만들지 않는다")
        // file:///… (Path.toUri — Windows 는 file:///C:/…)
        DriverManager.getConnection("jdbc:sqlite:" + a.toUri()).use { c ->
            assertEquals(1, c.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM t").let { it.next(); it.getInt(1) } })
        }
    }

    @Test
    fun `mode=ro 와 메모리`() {
        val a = Files.createTempDirectory("furi2").resolve("r.db")
        DriverManager.getConnection("jdbc:sqlite:$a").use { c -> c.createStatement().use { it.execute("CREATE TABLE t(x)") } }
        DriverManager.getConnection("jdbc:sqlite:${a.toUri()}?mode=ro").use { c ->
            assertFailsWith<SQLException> { c.createStatement().use { it.execute("INSERT INTO t VALUES(1)") } }
        }
        DriverManager.getConnection("jdbc:sqlite:file::memory:?cache=shared").use { c ->
            c.createStatement().use { it.executeUpdate("CREATE TABLE m(x)"); it.executeUpdate("INSERT INTO m VALUES(1)") }
            assertFalse(java.io.File(":memory:").exists())
        }
    }
}

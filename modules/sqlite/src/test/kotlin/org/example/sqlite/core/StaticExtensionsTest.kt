package org.example.sqlite.core

import java.math.BigInteger
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** §47 정적 링크 확장 (archive/wasmgc-bridge §29 이식) — 확장마다 한 가지 이상 실제 값으로 확인, 옵션으로 켜고 끄기. */
class StaticExtensionsTest {
    private fun withConn(ext: Set<SqliteExtension> = SqliteExtension.DEFAULT, fn: (SqliteConnection, java.nio.file.Path) -> Unit) {
        val dir = Files.createTempDirectory("sext")
        SqliteDataSource(dir, "x.db", SqliteOptions(extensions = ext)).use { ds -> ds.getConnection().use { fn(it, dir) } }
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test
    fun `기본 확장 전부 동작`(): Unit = withConn { c, _ ->
        // REGEXP
        assertEquals(1L, c.queryLong("SELECT 'abc123' REGEXP '[0-9]+$'"))
        assertEquals(0L, c.queryLong("SELECT 'ABC' REGEXP '^abc$'"))
        assertEquals(1L, c.queryLong("SELECT regexpi('^abc$', 'ABC')"))
        // DECIMAL — 임의 정밀도
        assertEquals("0.3", c.queryText("SELECT decimal_add('0.1','0.2')"))
        val a = "12345678901234567890"; val b = "98765432109876543210"
        assertEquals(BigInteger(a).multiply(BigInteger(b)).toString(), c.queryText("SELECT decimal_mul(?, ?)", a, b))
        assertEquals("1.000000000000000000001", c.queryText("SELECT decimal_sum(x) FROM (SELECT '1' AS x UNION ALL SELECT '0.000000000000000000001')"))
        // IEEE754
        assertEquals(1L, c.queryLong("SELECT ieee754(ieee754_mantissa(3.25), ieee754_exponent(3.25)) = 3.25"))
        // SHA3 / SHA1 — JDK 구현과 비교
        assertEquals(hex(MessageDigest.getInstance("SHA3-256").digest("abc".toByteArray())), c.queryText("SELECT lower(hex(sha3('abc', 256)))"))
        assertEquals(hex(MessageDigest.getInstance("SHA-1").digest("abc".toByteArray())), c.queryText("SELECT lower(sha1('abc'))"))
        // UINT 콜레이션
        assertEquals("a1,a2,a10", c.queryText("SELECT group_concat(x, ',') FROM (SELECT column1 AS x FROM (VALUES('a10'),('a2'),('a1')) ORDER BY x COLLATE uint)"))
        // BASE64 / BASE85
        assertEquals("SGVsbG8=", c.queryText("SELECT trim(base64(x'48656c6c6f'), char(10,13))"))
        assertEquals(1L, c.queryLong("SELECT base64(base64(x'00ff10203040')) = x'00ff10203040'"))
        assertEquals(1L, c.queryLong("WITH r(b) AS (SELECT randomblob(77)) SELECT base85(base85(b)) = b FROM r"))
        // generate_series
        assertEquals(5050L, c.queryLong("SELECT sum(value) FROM generate_series(1, 100)"))
        assertEquals(4L, c.queryLong("SELECT count(*) FROM generate_series(0, 30, 10)"))
        // UUID
        assertEquals(36L, c.queryLong("SELECT length(uuid())"))
        assertEquals(16L, c.queryLong("SELECT length(uuid_blob(uuid()))"))
        assertTrue(c.queryText("SELECT uuid()").matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")))
        // CSV 는 기본에서 빠진다 (파일을 여는 확장)
        assertFailsWith<IllegalStateException> { c.execute("CREATE VIRTUAL TABLE temp.t USING csv(data='a,b')") }
    }

    @Test
    fun `CSV 는 켰을 때만 — data 와 DB 디렉터리 안 파일`(): Unit = withConn(SqliteExtension.DEFAULT + SqliteExtension.CSV) { c, dir ->
        c.execute("CREATE VIRTUAL TABLE temp.t USING csv(data='x,y\n1,2\n3,4', header=1)")
        assertEquals(10L, c.queryLong("SELECT sum(x) + sum(y) FROM temp.t"))
        Files.writeString(dir.resolve("in.csv"), "n\n5\n6\n7\n")
        c.execute("CREATE VIRTUAL TABLE temp.f USING csv(filename='/db/in.csv', header=1)")
        assertEquals(18L, c.queryLong("SELECT sum(n) FROM temp.f"))
    }

    @Test
    fun `VEC 는 켰을 때만 - vec0 KNN 과 거리 함수`() {
        withConn { c, _ -> assertFailsWith<IllegalStateException> { c.queryText("SELECT vec_version()") } }
        withConn(SqliteExtension.DEFAULT + SqliteExtension.VEC) { c, _ ->
            assertTrue(c.queryText("SELECT vec_version()").startsWith("v0."))
            assertEquals(5.0, c.queryText("SELECT vec_distance_l2('[0,0]', '[3,4]')").toDouble(), 1e-6)
            c.execute("CREATE VIRTUAL TABLE v USING vec0(emb float[4])")
            for (i in 1..100) c.execute("INSERT INTO v(rowid, emb) VALUES (?, ?)", i.toLong(), "[$i, ${i * 2}, 0, 1]")
            // [10,20,0,1] 에 가장 가까운 3개 = 10, 9|11
            val near = c.queryText("SELECT group_concat(rowid) FROM (SELECT rowid FROM v WHERE emb MATCH '[10,20,0,1]' AND k = 3 ORDER BY distance)")
            assertEquals(10L, near.split(",").first().toLong())
            assertEquals(setOf(9L, 10L, 11L), near.split(",").map { it.toLong() }.toSet())
        }
    }

    @Test
    fun `NONE 이면 순정 SQLite 와 같다`(): Unit = withConn(SqliteExtension.NONE) { c, _ ->
        assertFailsWith<IllegalStateException> { c.queryLong("SELECT 'a' REGEXP 'a'") }
        assertFailsWith<IllegalStateException> { c.queryLong("SELECT count(*) FROM generate_series(1, 3)") }
        assertFailsWith<IllegalStateException> { c.queryText("SELECT uuid()") }
    }

    @Test
    fun `일부만 켜기`(): Unit = withConn(setOf(SqliteExtension.REGEXP)) { c, _ ->
        assertEquals(1L, c.queryLong("SELECT 'a' REGEXP 'a'"))
        assertFailsWith<IllegalStateException> { c.queryText("SELECT decimal_add('1','2')") }
    }
}

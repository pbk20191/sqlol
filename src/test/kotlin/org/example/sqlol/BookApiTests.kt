package org.example.sqlol

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.test.web.reactive.server.expectBody
import kotlin.test.assertEquals

/** HTTP → WebFlux → JPA(Hibernate SQLiteDialect) → Hikari → sqlol JDBC → wasm SQLite 끝까지. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class BookApiTests {

    @LocalServerPort var port: Int = 0
    @Autowired lateinit var jdbcTemplate: JdbcTemplate
    private val client by lazy { WebTestClient.bindToServer().baseUrl("http://localhost:$port").build() }
    private val jdbc get() = jdbcTemplate

    @Test
    fun `CRUD 가 sqlol 파일 DB 에 저장된다`() {
        val created = client.post().uri("/books").bodyValue(BookRequest("SQLite on the JVM"))
            .exchange().expectStatus().isCreated
            .expectBody<BookDto>().returnResult().responseBody!!
        val id = created.id!!

        client.put().uri("/books/$id").bodyValue(BookRequest("sqlol"))
            .exchange().expectStatus().isOk
        client.get().uri("/books/$id").exchange().expectStatus().isOk
            .expectBody<BookDto>().isEqualTo(BookDto(id, "sqlol"))

        assertEquals("wal", jdbc.queryForObject("PRAGMA journal_mode", String::class.java))
        assertEquals("sqlol", jdbc.queryForObject("SELECT title FROM book WHERE id = ?", String::class.java, id))

        client.delete().uri("/books/$id").exchange().expectStatus().isNoContent
        client.get().uri("/books/$id").exchange().expectStatus().isNotFound
    }

    @Test
    fun `동시 요청 - 풀의 여러 커넥션이 같은 WAL DB 에 쓴다`() {
        val n = 64
        (1..n).map { i ->
            Thread.ofVirtual().start {
                client.post().uri("/books").bodyValue(BookRequest("b$i")).exchange().expectStatus().isCreated
            }
        }.forEach { it.join() }
        assertEquals(n, jdbc.queryForObject("SELECT count(*) FROM book WHERE title LIKE 'b%'", Int::class.java))
    }

    companion object {
        @DynamicPropertySource @JvmStatic
        fun db(r: DynamicPropertyRegistry) = TestDb.register(r)
    }
}

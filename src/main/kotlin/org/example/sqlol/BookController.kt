package org.example.sqlol

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.example.sqlol.models.Book
import org.example.sqlol.service.BookService
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.concurrent.Executors

data class BookDto(val id: Long?, val title: String)
data class BookRequest(val title: String)

private fun Book.dto() = BookDto(id, title)

/**
 * sqlol JDBC + JPA 위의 CRUD. WebFlux 이벤트 루프를 막지 않도록 JPA(블로킹) 호출은 가상 스레드에서 한다
 * — sqlol 의 guest 실행도 가상 스레드에서 park 될 수 있다.
 */
@RestController
@RequestMapping("/books")
class BookController(private val books: BookService) {

    private suspend fun <T> blocking(f: () -> T): T = withContext(VT) { f() }

    @GetMapping
    suspend fun list(): List<BookDto> = blocking { books.findAll().map { it.dto() } }

    @GetMapping("/{id}")
    suspend fun get(@PathVariable id: Long): ResponseEntity<BookDto> =
        blocking { books.find(id)?.dto() }?.let { ResponseEntity.ok(it) } ?: ResponseEntity.notFound().build()

    @PostMapping
    suspend fun create(@RequestBody req: BookRequest): ResponseEntity<BookDto> =
        ResponseEntity.status(HttpStatus.CREATED).body(blocking { books.create(req.title).dto() })

    @PutMapping("/{id}")
    suspend fun rename(@PathVariable id: Long, @RequestBody req: BookRequest): ResponseEntity<BookDto> =
        blocking { books.rename(id, req.title)?.dto() }?.let { ResponseEntity.ok(it) } ?: ResponseEntity.notFound().build()

    @DeleteMapping("/{id}")
    suspend fun delete(@PathVariable id: Long): ResponseEntity<Unit> =
        if (blocking { books.delete(id) }) ResponseEntity.noContent().build() else ResponseEntity.notFound().build()

    private companion object {
        val VT: CoroutineDispatcher = Executors.newVirtualThreadPerTaskExecutor().asCoroutineDispatcher()
    }
}

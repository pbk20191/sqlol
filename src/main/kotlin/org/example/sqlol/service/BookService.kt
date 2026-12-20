package org.example.sqlol.service

import org.example.sqlol.models.Book
import org.example.sqlol.repository.BookJpaRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
class BookService(private val repository: BookJpaRepository) {

    @Transactional(readOnly = true)
    fun findAll(): List<Book> = repository.findAll()

    @Transactional(readOnly = true)
    fun find(id: Long): Book? = repository.findById(id).orElse(null)

    @Transactional
    fun create(title: String): Book = repository.save(Book(title = title))

    @Transactional
    fun rename(id: Long, title: String): Book? = repository.findById(id).orElse(null)?.also { it.title = title }

    @Transactional
    fun delete(id: Long): Boolean = repository.existsById(id).also { if (it) repository.deleteById(id) }
}

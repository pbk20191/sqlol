package org.example.sqlol

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import java.nio.file.Files
import java.nio.file.Path

/** sqlol 예제 앱 — WebFlux + JPA(Hibernate SQLiteDialect) 가 sqlol JDBC(`jdbc:sqlite:`) 위에서 돈다. */
@SpringBootApplication
class SqlolApplication

fun main(args: Array<String>) {
    Files.createDirectories(Path.of("data"))   // jdbc:sqlite:./data/sqlol.db
    runApplication<SqlolApplication>(*args)
}

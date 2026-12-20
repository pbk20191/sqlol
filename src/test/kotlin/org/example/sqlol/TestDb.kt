package org.example.sqlol

import org.springframework.test.context.DynamicPropertyRegistry
import java.nio.file.Files

/** 테스트마다 임시 디렉터리의 sqlol 파일 DB (기본 ./data/sqlol.db 를 건드리지 않는다). */
object TestDb {
    fun register(r: DynamicPropertyRegistry) {
        val db = Files.createTempDirectory("sqlol-boot").resolve("test.db").toAbsolutePath().toString().replace('\\', '/')
        r.add("spring.datasource.url") { "jdbc:sqlite:$db?journal_mode=WAL&busy_timeout=5000" }
    }
}

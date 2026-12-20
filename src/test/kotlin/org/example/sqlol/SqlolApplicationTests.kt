package org.example.sqlol

import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

@SpringBootTest
class SqlolApplicationTests {

    @Test
    fun contextLoads() {
        LoomSupport.isSupported
    }

    companion object {
        @DynamicPropertySource @JvmStatic
        fun db(r: DynamicPropertyRegistry) = TestDb.register(r)
    }
}

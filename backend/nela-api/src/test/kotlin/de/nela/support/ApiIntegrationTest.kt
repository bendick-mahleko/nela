package de.nela.support

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate

/** Base for integration tests that need the `api` role (migrations applied) against the shared containers. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["management.server.port=0"],
)
@ActiveProfiles("api", "test")
abstract class ApiIntegrationTest {
    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var tx: TransactionTemplate

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun containers(registry: DynamicPropertyRegistry) = TestInfrastructure.register(registry)
    }
}

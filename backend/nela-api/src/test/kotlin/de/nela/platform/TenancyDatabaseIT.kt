package de.nela.platform

import de.nela.platform.tenancy.TenantContext
import de.nela.support.ApiIntegrationTest
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Row-level security per landlord account (Software Design §5, NF-05 tenant isolation):
 * one account can't see or change another's rows, and every table a migration creates is
 * either account-scoped or a listed system table.
 */
class TenancyDatabaseIT : ApiIntegrationTest() {
    @Autowired
    lateinit var tenant: TenantContext

    @Test
    fun `an account sees only its own rows`() {
        val a = createAccount("Vermieterin A")
        val b = createAccount("Vermieter B")

        val seenByA = inAccount(a) { jdbc.sql("SELECT id FROM account").query(UUID::class.java).list() }
        val seenByB = inAccount(b) { jdbc.sql("SELECT id FROM account").query(UUID::class.java).list() }

        assertEquals(listOf(a), seenByA)
        assertEquals(listOf(b), seenByB)
    }

    @Test
    fun `without an account scope no rows are visible`() {
        createAccount("Vermieterin C")

        val count = tx.execute { jdbc.sql("SELECT count(*) FROM account").query(Long::class.java).single() }

        assertEquals(0L, count)
    }

    @Test
    fun `an account cannot create or change another account's rows`() {
        val a = createAccount("Vermieterin D")
        val b = createAccount("Vermieter E")

        assertFailsWith<DataAccessException> {
            inAccount(a) { jdbc.sql("INSERT INTO account (id, name) VALUES (:id, 'fremd')").param("id", UUID.randomUUID()).update() }
        }
        val updated = inAccount(a) { jdbc.sql("UPDATE account SET name = 'übernommen' WHERE id = :id").param("id", b).update() }
        val deleted = inAccount(a) { jdbc.sql("DELETE FROM account WHERE id = :id").param("id", b).update() }

        assertEquals(0, updated)
        assertEquals(0, deleted)
        assertEquals("Vermieter E", inAccount(b) { jdbc.sql("SELECT name FROM account").query(String::class.java).single() })
    }

    @Test
    fun `every table is account-scoped or a listed system table`() {
        val tables =
            jdbc
                .sql(
                    """
                    SELECT c.relname, c.relrowsecurity, c.relforcerowsecurity,
                           EXISTS (SELECT 1 FROM pg_policies p WHERE p.schemaname = n.nspname AND p.tablename = c.relname
                                   AND p.qual LIKE '%current_account_id()%') AS has_policy
                      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                     WHERE n.nspname = 'nela' AND c.relkind IN ('r', 'p')
                    """.trimIndent(),
                ).query { rs, _ -> TableSecurity(rs.getString(1), rs.getBoolean(2), rs.getBoolean(3), rs.getBoolean(4)) }
                .list()

        assertTrue(tables.any { it.name == "account" }, "migrations ran")
        val unprotected =
            tables.filter { it.name !in SYSTEM_TABLES && !(it.rowSecurity && (it.forced || it.name in NOT_FORCED) && it.accountPolicy) }
        assertEquals(emptyList(), unprotected.map { it.name }, "tables without RLS on current_account_id()")
    }

    private fun createAccount(name: String): UUID {
        val id = UUID.randomUUID()
        inAccount(id) {
            jdbc
                .sql("INSERT INTO account (id, name) VALUES (:id, :name)")
                .param("id", id)
                .param("name", name)
                .update()
        }
        return id
    }

    private fun <T> inAccount(
        accountId: UUID,
        block: () -> T,
    ): T =
        tx.execute {
            tenant.enterAccount(accountId)
            block()
        }!!

    private data class TableSecurity(
        val name: String,
        val rowSecurity: Boolean,
        val forced: Boolean,
        val accountPolicy: Boolean,
    )

    companion object {
        /** Tables that are deliberately not account-scoped, with the reason. */
        private val SYSTEM_TABLES =
            mapOf(
                "flyway_schema_history" to "Flyway bookkeeping; the app role only reads it",
                "job" to "the worker serves all accounts; jobs carry account_id and the worker scopes each run",
                "system_heartbeat" to "liveness of background components, no account data",
                "app_user" to "users are global (a helper may belong to several accounts); only the identity module reads them",
                "user_token" to "email tokens of a user, found by token hash; identity module only",
                "recovery_code" to "2FA recovery codes of a user; identity module only",
                "spring_session" to "server-side sessions, keyed by session id; Spring Session only",
                "spring_session_attributes" to "attributes of the sessions above",
                "beta_code" to "beta licence codes (hashes), not account data; read only through beta_code_redeem",
                "reproducibility_run" to "counts and version ids of the nightly reproducibility check, no account data",
                "stripe_event" to "Stripe events by event id; the worker finds the account through the customer when applying one",
            ).keys

        /**
         * RLS applies to the app role but not to the owner: read by a SECURITY DEFINER lookup across
         * accounts (the invitation preview; the mail webhook's message id in delivery_event; the Stripe
         * customer in billing_account; the daily deadline scan in deadline and deadline_reminder; ERIKA's
         * token and authorisation code in erika_link and erika_link_code; the open-comparison count of
         * ops_metrics() in beta_comparison; the season counts in statement_objection and support_request).
         */
        private val NOT_FORCED =
            setOf(
                "account",
                "invitation",
                "delivery_event",
                "billing_account",
                "deadline",
                "deadline_reminder",
                "erika_link",
                "erika_link_code",
                "beta_comparison",
                "statement_objection",
                "support_request",
            )
    }
}

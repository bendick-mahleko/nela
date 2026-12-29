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
    fun `a row can't point to another account's parent`() {
        val a = createAccount("Vermieterin F")
        val b = createAccount("Vermieter G")
        val property = UUID.randomUUID()
        inAccount(a) {
            jdbc
                .sql(
                    "INSERT INTO property (id, account_id, street, postal_code, city, total_living_area) " +
                        "VALUES (:id, :acc, 'Lindenstraße 5', '04109', 'Leipzig', 100)",
                ).param("id", property)
                .param("acc", a)
                .update()
        }
        // Foreign-key checks ignore RLS; the composite keys (account_id, parent) catch a service that forgot its lookup.
        assertFailsWith<DataAccessException> {
            inAccount(b) {
                jdbc
                    .sql(
                        "INSERT INTO unit (id, account_id, property_id, position, name, living_area, occupants) " +
                            "VALUES (:id, :acc, :property, 1, 'EG', 50, 1)",
                    ).param("id", UUID.randomUUID())
                    .param("acc", b)
                    .param("property", property)
                    .update()
            }
        }
    }

    @Test
    fun `every account policy covers reading and writing with exactly the account check`() {
        val policies =
            jdbc
                .sql(
                    "SELECT tablename, policyname, permissive, cmd, roles::text, qual, with_check FROM pg_policies WHERE schemaname = 'nela'",
                ).query { rs, _ ->
                    Policy(
                        rs.getString(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getString(5),
                        rs.getString(6),
                        rs.getString(7),
                    )
                }.list()
        assertTrue(policies.size > 20, "migrations ran")
        val wrong =
            policies.filter {
                val (qual, check) = SPECIAL_POLICIES[it.table] ?: (ACCOUNT_CHECK to ACCOUNT_CHECK)
                it.name != "account_isolation" || it.permissive != "PERMISSIVE" || it.command != "ALL" || it.roles != "{public}" ||
                    it.qual != qual || it.withCheck != check
            }
        assertEquals(emptyList(), wrong, "a policy that isn't exactly the account check (an OR, a missing WITH CHECK, ...)")
        assertEquals(policies.size, policies.map { it.table }.toSet().size, "one policy per table: further ones would widen access")
    }

    @Test
    fun `the SECURITY DEFINER functions are exactly the reviewed ones, and there are no views`() {
        val definers =
            jdbc
                .sql(
                    "SELECT p.proname FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace " +
                        "WHERE n.nspname = 'nela' AND p.prosecdef ORDER BY 1",
                ).query(String::class.java)
                .list()
        assertEquals(SECURITY_DEFINERS.sorted(), definers, "a new SECURITY DEFINER function bypasses forced RLS: review it and list it")
        val views =
            jdbc
                .sql(
                    "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'nela' AND c.relkind IN ('v', 'm')",
                ).query(Int::class.java)
                .single()
        assertEquals(0, views, "views run with their owner's rights")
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

    private data class Policy(
        val table: String,
        val name: String,
        val permissive: String,
        val command: String,
        val roles: String,
        val qual: String?,
        val withCheck: String?,
    )

    private data class TableSecurity(
        val name: String,
        val rowSecurity: Boolean,
        val forced: Boolean,
        val accountPolicy: Boolean,
    )

    companion object {
        private const val ACCOUNT_CHECK = "(account_id = current_account_id())"

        /** Policies that read more than their own account, with the reason (reviewed Dec 2026). */
        private val SPECIAL_POLICIES =
            mapOf(
                // A user sees the accounts they belong to (sign-in, account choice); writes only in the own account.
                "account" to
                    (
                        "((id = current_account_id()) OR (id IN ( SELECT au.account_id\n   FROM account_user au\n  " +
                            "WHERE (au.user_id = current_app_user_id()))))" to "(id = current_account_id())"
                    ),
                // A user sees their own memberships in every account; writes only in the own account.
                "account_user" to
                    ("((account_id = current_account_id()) OR (user_id = current_app_user_id()))" to ACCOUNT_CHECK),
            )

        /** Each reads across accounts on purpose and returns only what its caller may see (reviewed Dec 2026). */
        private val SECURITY_DEFINERS =
            listOf(
                "accounts_due_for_deletion",
                "all_account_ids",
                "beta_code_redeem",
                "billing_account_by_customer",
                "deadline_reminders_due",
                "delete_account",
                "delivery_account_by_message",
                "erika_link_by_token",
                "erika_link_code_by_hash",
                "invitation_by_token",
                "ops_metrics",
            )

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

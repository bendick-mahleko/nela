package de.nela.platform

import de.nela.support.TestInfrastructure
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Migrations on a database that already has data. The other tests migrate an empty schema, where a new foreign
 * key has nothing to check; V14 failed on the first real data because FORCE ROW LEVEL SECURITY hid the parent
 * rows from the owner during the foreign-key check (delivery_event -> tenant_statement).
 */
class MigrationWithDataIT {
    @Test
    fun `V14 adds the same-account keys over existing statements and keeps RLS forced`() {
        val url = TestInfrastructure.freshDatabase("migration_v14_" + System.nanoTime())
        migrate(url, "13")
        val forcedBefore = forcedTables(url)
        TestInfrastructure.superuser(url.substringAfterLast('/').substringBefore('?')).use { db ->
            db.createStatement().execute(statementWithDelivery())
        }

        migrate(url, "latest")

        assertEquals(forcedBefore, forcedTables(url))
        assertTrue("delivery_event" !in forcedBefore, "delivery_event is the unforced child this case needs")
        val keys =
            query(url, "SELECT conname FROM pg_constraint WHERE conname = 'delivery_event_tenant_statement_id_same_account'")
        assertEquals(listOf("delivery_event_tenant_statement_id_same_account"), keys)
    }

    private fun migrate(
        url: String,
        target: String,
    ) {
        Flyway
            .configure()
            .dataSource(url, "nela_owner", "nela_owner_dev")
            .schemas("nela")
            .defaultSchema("nela")
            .createSchemas(false)
            .target(target)
            .load()
            .migrate()
    }

    private fun forcedTables(url: String): List<String> =
        query(
            url,
            "SELECT relname FROM pg_class WHERE relnamespace = 'nela'::regnamespace AND relkind = 'r' " +
                "AND relforcerowsecurity ORDER BY relname",
        )

    private fun query(
        url: String,
        sql: String,
    ): List<String> =
        TestInfrastructure.superuser(url.substringAfterLast('/').substringBefore('?')).use { db ->
            db.createStatement().executeQuery(sql).use { rows ->
                buildList { while (rows.next()) add(rows.getString(1)) }
            }
        }

    /** One account with a finalised statement and its delivery event, inserted as superuser (no RLS). */
    private fun statementWithDelivery(): String {
        val account = UUID.randomUUID()
        val user = UUID.randomUUID()
        val property = UUID.randomUUID()
        val unit = UUID.randomUUID()
        val tenancy = UUID.randomUUID()
        val period = UUID.randomUUID()
        val version = UUID.randomUUID()
        val statement = UUID.randomUUID()
        return """
            SET search_path = nela;
            INSERT INTO account (id, name) VALUES ('$account', 'Haus Test');
            INSERT INTO app_user (id, email, display_name, password_hash)
                VALUES ('$user', 'test@example.org', 'Test', 'x');
            INSERT INTO property (id, account_id, street, postal_code, city, total_living_area)
                VALUES ('$property', '$account', 'Teststraße 1', '04103', 'Leipzig', 100);
            INSERT INTO unit (id, account_id, property_id, position, name, living_area, occupants)
                VALUES ('$unit', '$account', '$property', 1, 'EG', 100, 1);
            INSERT INTO tenancy (id, account_id, unit_id, tenant_names, start_date)
                VALUES ('$tenancy', '$account', '$unit', ARRAY['Test'], DATE '2026-01-01');
            INSERT INTO period (id, account_id, property_id, date_from, date_to, rule_set_version)
                VALUES ('$period', '$account', '$property', DATE '2026-01-01', DATE '2026-12-31', '2026');
            INSERT INTO statement_version (id, account_id, period_id, number, input_snapshot, input_hash, result_view,
                    result_hash, content_hash, engine_version, rule_set_version, template_version, sender,
                    property_address, trace_appendix, finalised_by, finalised_at)
                VALUES ('$version', '$account', '$period', 1, '{}', 'h', '{}', 'h', 'h', '1', '2026', '1', '{}',
                    '{}', false, '$user', now());
            INSERT INTO tenant_statement (id, account_id, version_id, tenancy_id, position, unit_name, tenant_names,
                    balance)
                VALUES ('$statement', '$account', '$version', '$tenancy', 1, 'EG', ARRAY['Test'], 0);
            INSERT INTO delivery_event (id, account_id, tenant_statement_id, channel, status, occurred_on)
                VALUES ('${UUID.randomUUID()}', '$account', '$statement', 'POST', 'SENT', DATE '2027-01-10');
            """.trimIndent()
    }
}

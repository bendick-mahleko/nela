package de.nela.statements

import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Etags
import de.nela.platform.web.NelaException
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import java.math.BigInteger

/** Sender, bank details and options for the letters; frozen into each statement version. */
data class Sender(
    val name: String,
    val street: String,
    val postalCode: String,
    val city: String,
    val email: String? = null,
    val phone: String? = null,
    val iban: String? = null,
    val accountHolder: String? = null,
    val bankName: String? = null,
) {
    val complete: Boolean get() = listOf(name, street, postalCode, city).all { it.isNotBlank() }

    val addressLine: String get() = "$name · $street · $postalCode $city"
}

data class StatementSettings(
    val sender: Sender,
    val traceAppendix: Boolean,
    val version: Int,
)

@Service
@Profile(RuntimeInstance.PROFILE_API)
class StatementSettingsService(
    private val repository: StatementSettingsRepository,
) {
    /** The settings, or empty ones with version 0 before the first save. */
    fun get(): StatementSettings = repository.find() ?: StatementSettings(Sender("", "", "", ""), traceAppendix = false, version = 0)

    fun save(
        version: Int,
        sender: Sender,
        traceAppendix: Boolean,
    ): StatementSettings {
        val iban =
            sender.iban
                ?.replace(" ", "")
                ?.uppercase()
                ?.takeIf { it.isNotEmpty() }
        if (iban != null && !Iban.valid(iban)) {
            throw NelaException("IBAN_INVALID", HttpStatus.BAD_REQUEST, "The IBAN is not valid; please check it.")
        }
        val cleaned =
            sender.copy(
                name = sender.name.trim(),
                street = sender.street.trim(),
                postalCode = sender.postalCode.trim(),
                city = sender.city.trim(),
                email = sender.email?.trim()?.takeIf { it.isNotEmpty() },
                phone = sender.phone?.trim()?.takeIf { it.isNotEmpty() },
                iban = iban,
                accountHolder = sender.accountHolder?.trim()?.takeIf { it.isNotEmpty() },
                bankName = sender.bankName?.trim()?.takeIf { it.isNotEmpty() },
            )
        val saved =
            if (version == 0) {
                repository.insert(NelaPrincipal.current().accountId, cleaned, traceAppendix)
            } else {
                repository.update(version, cleaned, traceAppendix)
            }
        if (!saved) throw Etags.conflict()
        return get()
    }
}

/** IBAN checksum (ISO 13616, mod 97). */
object Iban {
    private val FORMAT = Regex("^[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}$")

    fun valid(iban: String): Boolean {
        if (!FORMAT.matches(iban)) return false
        if (iban.startsWith("DE") && iban.length != 22) return false
        val rearranged = iban.drop(4) + iban.take(4)
        val digits = rearranged.map { if (it.isLetter()) (it - 'A' + 10).toString() else it.toString() }.joinToString("")
        return BigInteger(digits).mod(BigInteger.valueOf(97)) == BigInteger.ONE
    }

    /** "DE89370400440532013000" → "DE89 3704 0044 0532 0130 00". */
    fun grouped(iban: String): String = iban.chunked(4).joinToString(" ")
}

@Repository
class StatementSettingsRepository(
    private val jdbc: JdbcClient,
) {
    fun find(): StatementSettings? =
        jdbc
            .sql("SELECT * FROM statement_settings")
            .query { rs, _ ->
                StatementSettings(
                    Sender(
                        rs.getString("sender_name"),
                        rs.getString("street"),
                        rs.getString("postal_code"),
                        rs.getString("city"),
                        rs.getString("email"),
                        rs.getString("phone"),
                        rs.getString("iban"),
                        rs.getString("account_holder"),
                        rs.getString("bank_name"),
                    ),
                    rs.getBoolean("trace_appendix"),
                    rs.getInt("version"),
                )
            }.optional()
            .orElse(null)

    fun insert(
        accountId: java.util.UUID,
        s: Sender,
        traceAppendix: Boolean,
    ): Boolean =
        jdbc
            .sql(
                """
                INSERT INTO statement_settings (account_id, sender_name, street, postal_code, city, email, phone, iban,
                                                account_holder, bank_name, trace_appendix)
                VALUES (:account, :name, :street, :postal, :city, :email, :phone, :iban, :holder, :bank, :trace)
                ON CONFLICT (account_id) DO NOTHING
                """.trimIndent(),
            ).param("account", accountId)
            .params(params(s, traceAppendix))
            .update() == 1

    fun update(
        version: Int,
        s: Sender,
        traceAppendix: Boolean,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE statement_settings SET sender_name = :name, street = :street, postal_code = :postal, city = :city,
                       email = :email, phone = :phone, iban = :iban, account_holder = :holder, bank_name = :bank,
                       trace_appendix = :trace, version = version + 1, updated_at = now()
                 WHERE version = :version
                """.trimIndent(),
            ).param("version", version)
            .params(params(s, traceAppendix))
            .update() == 1

    private fun params(
        s: Sender,
        traceAppendix: Boolean,
    ) = mapOf(
        "name" to s.name,
        "street" to s.street,
        "postal" to s.postalCode,
        "city" to s.city,
        "email" to s.email,
        "phone" to s.phone,
        "iban" to s.iban,
        "holder" to s.accountHolder,
        "bank" to s.bankName,
        "trace" to traceAppendix,
    )
}

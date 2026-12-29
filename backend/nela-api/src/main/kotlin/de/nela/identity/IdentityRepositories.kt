package de.nela.identity

// Adapted from ERIKA de/erika/identity/IdentityRepositories.kt (ADR 0002): keep behaviour in step when either side changes.

import de.nela.platform.security.AccountRole
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

internal data class UserRow(
    val id: UUID,
    val email: String,
    val displayName: String,
    val passwordHash: String,
    val emailVerifiedAt: Instant?,
    val totpSecret: String?,
    val totpEnabled: Boolean,
    val totpLastStep: Long?,
    val lockedUntil: Instant?,
) {
    fun isLocked(now: Instant): Boolean = lockedUntil?.isAfter(now) == true
}

/** Users are global (not account-scoped); only this module reads them. */
@Repository
internal class UserRepository(
    private val jdbc: JdbcClient,
) {
    fun insert(
        id: UUID,
        email: String,
        displayName: String,
        passwordHash: String,
    ) {
        jdbc
            .sql("INSERT INTO app_user (id, email, display_name, password_hash) VALUES (:id, :email, :name, :hash)")
            .param("id", id)
            .param("email", email.trim())
            .param("name", displayName.trim())
            .param("hash", passwordHash)
            .update()
    }

    fun findByEmail(email: String): UserRow? = one("lower(email) = lower(:v)", email.trim())

    fun findById(id: UUID): UserRow? = one("id = :v", id)

    private fun one(
        where: String,
        value: Any,
    ): UserRow? =
        jdbc
            .sql("SELECT * FROM app_user WHERE $where")
            .param("v", value)
            .query { rs, _ -> row(rs) }
            .optional()
            .orElse(null)

    fun insertToken(
        hash: ByteArray,
        userId: UUID,
        purpose: String,
        validity: Duration,
    ) {
        jdbc
            .sql(
                "INSERT INTO user_token (token_hash, user_id, purpose, expires_at) " +
                    "VALUES (:hash, :user, :purpose, now() + make_interval(secs => :secs))",
            ).param("hash", hash)
            .param("user", userId)
            .param("purpose", purpose)
            .param("secs", validity.toSeconds())
            .update()
    }

    /** Marks every open token of [purpose] for the user used (a successful reset ends the other reset links). */
    fun useOpenTokens(
        userId: UUID,
        purpose: String,
    ) {
        jdbc
            .sql("UPDATE user_token SET used_at = now() WHERE user_id = :user AND purpose = :purpose AND used_at IS NULL")
            .param("user", userId)
            .param("purpose", purpose)
            .update()
    }

    /** Marks a valid, unused token as used and returns its user; null if invalid, expired or used. */
    fun consumeToken(
        hash: ByteArray,
        purpose: String,
    ): UUID? =
        jdbc
            .sql(
                "UPDATE user_token SET used_at = now() WHERE token_hash = :hash AND purpose = :purpose " +
                    "AND used_at IS NULL AND expires_at > now() RETURNING user_id",
            ).param("hash", hash)
            .param("purpose", purpose)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    fun markEmailVerified(id: UUID) = update("email_verified_at = COALESCE(email_verified_at, now())", id)

    fun resetFailures(id: UUID) = update("failed_logins = 0, locked_until = NULL", id)

    fun updatePassword(
        id: UUID,
        hash: String,
    ) {
        jdbc
            .sql("UPDATE app_user SET password_hash = :hash WHERE id = :id")
            .param("hash", hash)
            .param("id", id)
            .update()
    }

    /** Counts a failed attempt; locks the account when [max] is reached. Returns true if it locked now. */
    fun recordFailure(
        id: UUID,
        max: Int,
        lock: Duration,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE app_user SET failed_logins = failed_logins + 1,
                       locked_until = CASE WHEN failed_logins + 1 >= :max THEN now() + make_interval(secs => :secs) ELSE locked_until END
                 WHERE id = :id RETURNING failed_logins >= :max
                """.trimIndent(),
            ).param("max", max)
            .param("secs", lock.toSeconds())
            .param("id", id)
            .query(Boolean::class.java)
            .single()
            .also { locked -> if (locked) update("failed_logins = 0", id) }

    /** Stores a new, not yet confirmed TOTP secret; only while 2FA is off. */
    fun setPendingTotpSecret(
        id: UUID,
        encrypted: String,
    ): Boolean =
        jdbc
            .sql("UPDATE app_user SET totp_secret = :s WHERE id = :id AND totp_enabled_at IS NULL")
            .param("s", encrypted)
            .param("id", id)
            .update() == 1

    fun enableTotp(
        id: UUID,
        step: Long,
    ): Boolean =
        jdbc
            .sql(
                "UPDATE app_user SET totp_enabled_at = now(), totp_last_step = :step WHERE id = :id AND totp_enabled_at IS NULL AND totp_secret IS NOT NULL",
            ).param("step", step)
            .param("id", id)
            .update() == 1

    fun disableTotp(id: UUID) {
        update("totp_enabled_at = NULL, totp_secret = NULL, totp_last_step = NULL", id)
        jdbc.sql("DELETE FROM recovery_code WHERE user_id = :id").param("id", id).update()
    }

    /** Records a used TOTP step; false if a newer or the same step was already used (replay). */
    fun advanceTotpStep(
        id: UUID,
        step: Long,
    ): Boolean =
        jdbc
            .sql("UPDATE app_user SET totp_last_step = :step WHERE id = :id AND (totp_last_step IS NULL OR totp_last_step < :step)")
            .param("step", step)
            .param("id", id)
            .update() == 1

    fun replaceRecoveryCodes(
        id: UUID,
        hashes: List<ByteArray>,
    ) {
        jdbc.sql("DELETE FROM recovery_code WHERE user_id = :id").param("id", id).update()
        hashes.forEach {
            jdbc
                .sql("INSERT INTO recovery_code (id, user_id, code_hash) VALUES (:rid, :id, :hash)")
                .param("rid", UUID.randomUUID())
                .param("id", id)
                .param("hash", it)
                .update()
        }
    }

    fun useRecoveryCode(
        id: UUID,
        hash: ByteArray,
    ): Boolean =
        jdbc
            .sql("UPDATE recovery_code SET used_at = now() WHERE user_id = :id AND code_hash = :hash AND used_at IS NULL")
            .param("id", id)
            .param("hash", hash)
            .update() == 1

    private fun update(
        set: String,
        id: UUID,
    ) {
        jdbc.sql("UPDATE app_user SET $set WHERE id = :id").param("id", id).update()
    }

    private fun row(rs: ResultSet) =
        UserRow(
            id = rs.getObject("id", UUID::class.java),
            email = rs.getString("email"),
            displayName = rs.getString("display_name"),
            passwordHash = rs.getString("password_hash"),
            emailVerifiedAt = rs.getObject("email_verified_at", OffsetDateTime::class.java)?.toInstant(),
            totpSecret = rs.getString("totp_secret"),
            totpEnabled = rs.getObject("totp_enabled_at") != null,
            totpLastStep = rs.getObject("totp_last_step") as Long?,
            lockedUntil = rs.getObject("locked_until", OffsetDateTime::class.java)?.toInstant(),
        )
}

internal data class AccountRow(
    val id: UUID,
    val name: String,
    val version: Int,
    /** Set while a closure is pending (AC-03). */
    val deletionDueAt: Instant? = null,
)

internal data class UserAccount(
    val id: UUID,
    val name: String,
    val role: AccountRole,
)

internal data class MembershipRow(
    val accountId: UUID,
    val userId: UUID,
    val role: AccountRole,
    val displayName: String,
    val email: String,
)

/** Accounts, memberships and accepted terms; RLS-scoped (the caller enters the account or the user). */
@Repository
internal class AccountRepository(
    private val jdbc: JdbcClient,
) {
    fun insert(
        id: UUID,
        name: String,
    ) {
        jdbc
            .sql("INSERT INTO account (id, name) VALUES (:id, :name)")
            .param("id", id)
            .param("name", name.trim())
            .update()
    }

    fun find(id: UUID): AccountRow? =
        jdbc
            .sql("SELECT id, name, version, deletion_due_at FROM account WHERE id = :id")
            .param("id", id)
            .query { rs, _ ->
                AccountRow(
                    rs.getObject("id", UUID::class.java),
                    rs.getString("name"),
                    rs.getInt("version"),
                    rs.getObject("deletion_due_at", OffsetDateTime::class.java)?.toInstant(),
                )
            }.optional()
            .orElse(null)

    /** Renames when [version] is current; returns the new version or null on a conflict. */
    fun rename(
        id: UUID,
        name: String,
        version: Int,
    ): Int? =
        jdbc
            .sql(
                "UPDATE account SET name = :name, version = version + 1, updated_at = now() WHERE id = :id AND version = :v RETURNING version",
            ).param("name", name.trim())
            .param("id", id)
            .param("v", version)
            .query(Int::class.java)
            .optional()
            .orElse(null)

    /** Schedules (or with null withdraws) the deletion of the account. */
    fun setDeletionDue(
        id: UUID,
        due: Instant?,
    ) {
        jdbc
            .sql("UPDATE account SET deletion_due_at = :due, version = version + 1, updated_at = now() WHERE id = :id")
            .param("id", id)
            .param("due", due?.atOffset(java.time.ZoneOffset.UTC))
            .update()
    }

    fun addMember(
        accountId: UUID,
        userId: UUID,
        role: AccountRole,
    ) {
        jdbc
            .sql("INSERT INTO account_user (account_id, user_id, role) VALUES (:a, :u, :r)")
            .param("a", accountId)
            .param("u", userId)
            .param("r", role.name)
            .update()
    }

    fun removeMember(
        accountId: UUID,
        userId: UUID,
    ): Int =
        jdbc
            .sql("DELETE FROM account_user WHERE account_id = :a AND user_id = :u")
            .param("a", accountId)
            .param("u", userId)
            .update()

    /** Memberships of a user, oldest first (needs `app.user_id`). */
    fun membershipsOf(userId: UUID): List<MembershipRow> = members("au.user_id = :v", userId)

    /** Members of an account, oldest first (needs `app.account_id`). */
    fun membersOf(accountId: UUID): List<MembershipRow> = members("au.account_id = :v", accountId)

    /** The accounts a user belongs to, with name and role, sorted by name (needs the user scope). */
    fun accountsOf(userId: UUID): List<UserAccount> =
        jdbc
            .sql(
                "SELECT a.id, a.name, au.role FROM account_user au JOIN account a ON a.id = au.account_id " +
                    "WHERE au.user_id = :u ORDER BY lower(a.name), a.id",
            ).param("u", userId)
            .query { rs, _ ->
                UserAccount(rs.getObject("id", UUID::class.java), rs.getString("name"), AccountRole.valueOf(rs.getString("role")))
            }.list()

    private fun members(
        where: String,
        value: UUID,
    ): List<MembershipRow> =
        jdbc
            .sql(
                "SELECT au.account_id, au.user_id, au.role, u.display_name, u.email FROM account_user au " +
                    "JOIN app_user u ON u.id = au.user_id WHERE $where ORDER BY au.created_at, au.user_id",
            ).param("v", value)
            .query { rs, _ ->
                MembershipRow(
                    rs.getObject("account_id", UUID::class.java),
                    rs.getObject("user_id", UUID::class.java),
                    AccountRole.valueOf(rs.getString("role")),
                    rs.getString("display_name"),
                    rs.getString("email"),
                )
            }.list()

    fun recordTerms(
        accountId: UUID,
        userId: UUID,
        version: String,
    ) {
        jdbc
            .sql("INSERT INTO terms_acceptance (account_id, user_id, terms_version) VALUES (:a, :u, :v) ON CONFLICT DO NOTHING")
            .param("a", accountId)
            .param("u", userId)
            .param("v", version)
            .update()
    }
}

internal data class InvitationRow(
    val id: UUID,
    val accountId: UUID,
    val accountName: String,
    val email: String,
    val role: AccountRole,
    val expiresAt: Instant,
    val acceptedAt: Instant?,
) {
    fun usable(now: Instant) = acceptedAt == null && expiresAt.isAfter(now)
}

@Repository
internal class InvitationRepository(
    private val jdbc: JdbcClient,
) {
    fun insert(
        id: UUID,
        accountId: UUID,
        email: String,
        tokenHash: ByteArray,
        invitedBy: UUID,
        validity: Duration,
        role: AccountRole = AccountRole.HELPER,
    ) {
        jdbc
            .sql(
                "INSERT INTO invitation (id, account_id, email, role, token_hash, invited_by, expires_at) " +
                    "VALUES (:id, :a, :email, :role, :hash, :by, now() + make_interval(secs => :secs))",
            ).param("id", id)
            .param("role", role.name)
            .param("a", accountId)
            .param("email", email.trim())
            .param("hash", tokenHash)
            .param("by", invitedBy)
            .param("secs", validity.toSeconds())
            .update()
    }

    /** Across accounts, through the SECURITY DEFINER function (token links arrive without a session). */
    fun byToken(hash: ByteArray): InvitationRow? =
        jdbc
            .sql("SELECT * FROM invitation_by_token(:hash)")
            .param("hash", hash)
            .query { rs, _ ->
                InvitationRow(
                    rs.getObject("id", UUID::class.java),
                    rs.getObject("account_id", UUID::class.java),
                    rs.getString("account_name"),
                    rs.getString("email"),
                    AccountRole.valueOf(rs.getString("role")),
                    rs.getObject("expires_at", OffsetDateTime::class.java).toInstant(),
                    rs.getObject("accepted_at", OffsetDateTime::class.java)?.toInstant(),
                )
            }.optional()
            .orElse(null)

    /** Marks an invitation accepted (needs `app.account_id` of its account); false if already used. */
    fun accept(id: UUID): Boolean =
        jdbc
            .sql(
                "UPDATE invitation SET accepted_at = now() WHERE id = :id AND accepted_at IS NULL AND expires_at > now()",
            ).param("id", id)
            .update() ==
            1

    /** Withdraws an open invitation of [accountId]; false if there is none. */
    fun withdraw(
        accountId: UUID,
        id: UUID,
    ): Boolean =
        jdbc
            .sql("DELETE FROM invitation WHERE id = :id AND account_id = :a AND accepted_at IS NULL")
            .param("id", id)
            .param("a", accountId)
            .update() == 1

    /** Withdraws every open invitation of [accountId] to [email], so no older link still works. */
    fun withdrawOpenTo(
        accountId: UUID,
        email: String,
    ): Int =
        jdbc
            .sql("DELETE FROM invitation WHERE account_id = :a AND lower(trim(email)) = lower(trim(:e)) AND accepted_at IS NULL")
            .param("a", accountId)
            .param("e", email)
            .update()

    fun open(accountId: UUID): List<InvitationRow> =
        jdbc
            .sql(
                "SELECT i.*, a.name AS account_name FROM invitation i JOIN account a ON a.id = i.account_id " +
                    "WHERE i.account_id = :a AND i.accepted_at IS NULL AND i.expires_at > now() ORDER BY i.created_at",
            ).param("a", accountId)
            .query { rs, _ ->
                InvitationRow(
                    rs.getObject("id", UUID::class.java),
                    rs.getObject("account_id", UUID::class.java),
                    rs.getString("account_name"),
                    rs.getString("email"),
                    AccountRole.valueOf(rs.getString("role")),
                    rs.getObject("expires_at", OffsetDateTime::class.java).toInstant(),
                    null,
                )
            }.list()
}

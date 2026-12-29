package de.nela.identity

// Adapted from ERIKA de/erika/identity/AuthService.kt, Passwords.kt, Invitations.kt and IdentityEvents.kt (ADR 0002):
// keep behaviour in step when either side changes. Differences: accounts instead of workspaces, 2FA optional.

import de.nela.platform.audit.AuditableEvent
import de.nela.platform.mail.Outbox
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.AccountRole
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.security.RateLimiter
import de.nela.platform.tenancy.TenantContext
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

// --- Auditable events (Software Design §8) ---------------------------------------------------------

data class AccountCreated(
    override val accountId: UUID,
    override val actorId: UUID,
) : AuditableEvent {
    override val action = "identity.account.created"
}

data class TermsAccepted(
    override val accountId: UUID,
    override val actorId: UUID,
    val version: String,
) : AuditableEvent {
    override val action = "identity.terms.accepted"
    override val details get() = mapOf("version" to version)
}

data class EmailVerified(
    override val accountId: UUID,
    override val actorId: UUID,
) : AuditableEvent {
    override val action = "identity.email.verified"
}

data class LoginSucceeded(
    override val accountId: UUID,
    override val actorId: UUID,
    val method: String,
) : AuditableEvent {
    override val action = "identity.login.succeeded"
    override val details get() = mapOf("method" to method)
}

/** A signed-in user continued in another of their accounts (audited in the account they entered). */
data class AccountEntered(
    override val accountId: UUID,
    override val actorId: UUID,
) : AuditableEvent {
    override val action = "identity.account.entered"
}

data class LoginFailed(
    override val accountId: UUID,
    override val actorId: UUID,
    val step: String,
) : AuditableEvent {
    override val action = "identity.login.failed"
    override val details get() = mapOf("step" to step)
}

data class AccountLocked(
    override val accountId: UUID,
    override val actorId: UUID,
    val minutes: Long,
) : AuditableEvent {
    override val action = "identity.account.locked"
    override val details get() = mapOf("minutes" to minutes.toString())
}

data class LoggedOut(
    override val accountId: UUID,
    override val actorId: UUID,
) : AuditableEvent {
    override val action = "identity.logout"
}

data class TotpEnabled(
    override val accountId: UUID,
    override val actorId: UUID,
) : AuditableEvent {
    override val action = "identity.totp.enabled"
}

data class TotpDisabled(
    override val accountId: UUID,
    override val actorId: UUID,
) : AuditableEvent {
    override val action = "identity.totp.disabled"
}

data class PasswordChanged(
    override val accountId: UUID,
    override val actorId: UUID,
    val method: String,
) : AuditableEvent {
    override val action = "identity.password.changed"
    override val details get() = mapOf("method" to method)
}

data class HelperInvited(
    override val accountId: UUID,
    override val actorId: UUID,
    val invitationId: UUID,
) : AuditableEvent {
    override val action = "identity.helper.invited"
    override val details get() = mapOf("invitation" to invitationId.toString())
}

data class InvitationAccepted(
    override val accountId: UUID,
    override val actorId: UUID,
    val invitationId: UUID,
) : AuditableEvent {
    override val action = "identity.invitation.accepted"
    override val details get() = mapOf("invitation" to invitationId.toString())
}

data class InvitationWithdrawn(
    override val accountId: UUID,
    override val actorId: UUID,
    val invitationId: UUID,
) : AuditableEvent {
    override val action = "identity.invitation.withdrawn"
    override val details get() = mapOf("invitation" to invitationId.toString())
}

data class MemberRemoved(
    override val accountId: UUID,
    override val actorId: UUID,
    val userId: UUID,
) : AuditableEvent {
    override val action = "identity.member.removed"
    override val details get() = mapOf("user" to userId.toString())
}

/** AC-03: the owner closed the account; all data is deleted at [deletionDueAt] unless withdrawn. */
data class AccountClosureRequested(
    override val accountId: UUID,
    override val actorId: UUID,
    val deletionDueAt: Instant,
) : AuditableEvent {
    override val action = "identity.account.closure-requested"
    override val details get() = mapOf("deletionDueAt" to deletionDueAt.toString())
}

data class AccountClosureWithdrawn(
    override val accountId: UUID,
    override val actorId: UUID,
) : AuditableEvent {
    override val action = "identity.account.closure-withdrawn"
}

data class AccountRenamed(
    override val accountId: UUID,
    override val actorId: UUID,
) : AuditableEvent {
    override val action = "identity.account.renamed"
}

// --- Sign-up and sign-in ------------------------------------------------------------------------------

internal data class SignUp(
    val email: String,
    val password: String,
    val displayName: String,
    val accountName: String?,
    val termsAccepted: Boolean,
    val termsVersion: String,
    val invitationToken: String?,
)

/** Password accepted: who signs in, into which account, and whether a second factor follows. */
internal data class PasswordAccepted(
    val userId: UUID,
    val accountId: UUID,
    val role: AccountRole,
    val totpEnabled: Boolean,
)

/**
 * Password accepted, second factor outstanding. Lives in the server-side session only; it grants
 * nothing except the second-factor endpoint.
 */
data class PendingLogin(
    val userId: UUID,
    val accountId: UUID,
    val role: AccountRole,
    val startedAt: Instant,
) : java.io.Serializable {
    private companion object {
        private const val serialVersionUID = 1L
    }
}

/**
 * Sign-up (with the accepted terms and AVV, NF-04), email verification and sign-in: password, then a
 * TOTP or recovery code if the user turned 2FA on. Failed attempts count towards the lockout and are
 * committed in their own transaction, so they stick although the request fails.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
internal class AuthService(
    private val users: UserRepository,
    private val accounts: AccountRepository,
    private val invitations: InvitationRepository,
    private val tenant: TenantContext,
    private val hasher: PasswordHasher,
    private val policy: PasswordPolicy,
    private val totp: Totp,
    private val cipher: TotpSecretCipher,
    private val mails: IdentityMails,
    private val outbox: Outbox,
    private val events: ApplicationEventPublisher,
    private val props: IdentityProperties,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val tx = TransactionTemplate(transactionManager)
    private val newTx =
        TransactionTemplate(
            transactionManager,
        ).apply { propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW }

    /**
     * Creates user, account and OWNER membership, records the terms and sends the verification email.
     * With an invitation the user joins that account as HELPER; the invitation link proved the address.
     * An address that is already registered gets a notice instead (no account enumeration).
     */
    fun signUp(cmd: SignUp) {
        if (!cmd.termsAccepted) throw IdentityErrors.termsRequired()
        if (cmd.termsVersion != props.termsVersion) throw IdentityErrors.termsOutdated()
        val invitation =
            cmd.invitationToken?.let { token ->
                invitations.byToken(Tokens.sha256(token))?.takeIf { it.usable(Instant.now()) } ?: throw IdentityErrors.invitationInvalid()
            }
        if (invitation != null &&
            !invitation.email.equals(cmd.email.trim(), ignoreCase = true)
        ) {
            throw IdentityErrors.invitationForOtherAddress()
        }
        val accountName =
            invitation?.accountName ?: cmd.accountName?.trim()?.takeIf { it.isNotEmpty() } ?: throw IdentityErrors.accountNameRequired()
        policy.check(cmd.password, cmd.email, accountName)
        val hash = hasher.hash(cmd.password)
        tx.executeWithoutResult {
            val existing = users.findByEmail(cmd.email)
            if (existing != null) {
                // A sign-up nobody confirmed (perhaps someone else's, to block the address) points to the
                // password reset, which proves the address and replaces that password (security review, Dec 2026).
                outbox.send(
                    if (existing.emailVerifiedAt ==
                        null
                    ) {
                        mails.pendingRegistration(existing)
                    } else {
                        mails.alreadyRegistered(existing)
                    },
                )
                return@executeWithoutResult
            }
            val userId = UUID.randomUUID()
            users.insert(userId, cmd.email, cmd.displayName, hash)
            if (invitation != null) {
                tenant.enterAccount(invitation.accountId)
                if (!invitations.accept(invitation.id)) throw IdentityErrors.invitationInvalid()
                accounts.addMember(invitation.accountId, userId, invitation.role)
                accounts.recordTerms(invitation.accountId, userId, props.termsVersion)
                users.markEmailVerified(userId)
                events.publishEvent(InvitationAccepted(invitation.accountId, userId, invitation.id))
                events.publishEvent(TermsAccepted(invitation.accountId, userId, props.termsVersion))
                return@executeWithoutResult
            }
            val accountId = UUID.randomUUID()
            tenant.enterAccount(accountId)
            accounts.insert(accountId, accountName)
            accounts.addMember(accountId, userId, AccountRole.OWNER)
            accounts.recordTerms(accountId, userId, props.termsVersion)
            events.publishEvent(AccountCreated(accountId, userId))
            events.publishEvent(TermsAccepted(accountId, userId, props.termsVersion))
            val token = Tokens.newToken()
            users.insertToken(Tokens.sha256(token), userId, VERIFY_EMAIL, props.verificationTokenValidity)
            outbox.send(mails.verifyEmail(checkNotNull(users.findById(userId)), token))
        }
    }

    fun verifyEmail(token: String) {
        tx.executeWithoutResult {
            val userId = users.consumeToken(Tokens.sha256(token.trim()), VERIFY_EMAIL) ?: throw IdentityErrors.invalidToken()
            users.markEmailVerified(userId)
            tenant.enterUser(userId)
            accounts.membershipsOf(userId).forEach { events.publishEvent(EmailVerified(it.accountId, userId)) }
        }
    }

    /** Password step. Unknown user, wrong password and locked account look the same to the caller. */
    fun checkPassword(
        email: String,
        password: String,
    ): PasswordAccepted {
        val user = users.findByEmail(email)
        if (user == null || user.isLocked(Instant.now())) {
            hasher.matches(password, null) // same work as a real check
            throw IdentityErrors.invalidCredentials()
        }
        if (!hasher.matches(password, user.passwordHash)) {
            recordFailure(user, "password")
            throw IdentityErrors.invalidCredentials()
        }
        if (user.emailVerifiedAt == null) throw IdentityErrors.emailNotVerified()
        // The OWNER account first; a removed helper without any account can't sign in.
        val membership = membershipsOf(user.id).sortedBy { it.role.ordinal }.firstOrNull() ?: throw IdentityErrors.invalidCredentials()
        return PasswordAccepted(user.id, membership.accountId, membership.role, user.totpEnabled)
    }

    fun membershipsOf(userId: UUID): List<MembershipRow> =
        tx
            .execute {
                tenant.enterUser(userId)
                accounts.membershipsOf(userId)
            }.orEmpty()

    /** Second step with a code from the authenticator app or a recovery code. */
    fun verifySecondFactor(
        pending: PendingLogin,
        code: String?,
        recoveryCode: String?,
    ) {
        val user = users.findById(pending.userId) ?: throw IdentityErrors.loginRequired()
        val secret = user.totpSecret
        if (!user.totpEnabled || secret == null) throw IdentityErrors.wrongStep()
        if (user.isLocked(Instant.now())) throw IdentityErrors.invalidCode()
        val method =
            when {
                code != null && recoveryCode == null -> {
                    val step = totp.verify(cipher.decrypt(secret), code, user.totpLastStep)
                    if (step != null && users.advanceTotpStep(user.id, step)) "totp" else null
                }

                recoveryCode != null && code == null -> {
                    if (users.useRecoveryCode(user.id, Tokens.sha256(Tokens.normaliseRecoveryCode(recoveryCode)))) "recovery_code" else null
                }

                else -> {
                    throw IdentityErrors.invalidCode()
                }
            }
        if (method == null) {
            recordFailure(user, "second_factor")
            throw IdentityErrors.invalidCode()
        }
        completeLogin(pending.userId, pending.accountId, method)
    }

    fun completeLogin(
        userId: UUID,
        accountId: UUID,
        method: String,
    ) {
        tx.executeWithoutResult {
            users.resetFailures(userId)
            tenant.enterAccount(accountId)
            events.publishEvent(LoginSucceeded(accountId, userId, method))
        }
    }

    /**
     * The signed-in user continues in another account they belong to (a tax advisor for several landlords).
     * Not a member: NOT_FOUND, as for any account id that isn't the caller's.
     */
    fun switchAccount(
        principal: NelaPrincipal,
        accountId: UUID,
    ): NelaPrincipal {
        val membership = membershipsOf(principal.userId).firstOrNull { it.accountId == accountId } ?: throw notFound("ACCOUNT")
        tx.executeWithoutResult {
            tenant.enterAccount(accountId)
            events.publishEvent(AccountEntered(accountId, principal.userId))
        }
        return NelaPrincipal(principal.userId, accountId, membership.role)
    }

    fun logout(principal: NelaPrincipal) {
        tx.executeWithoutResult {
            tenant.enterAccount(principal.accountId)
            events.publishEvent(LoggedOut(principal.accountId, principal.userId))
        }
    }

    /** Counts the failure and records it in every account of the user, in its own transaction. */
    private fun recordFailure(
        user: UserRow,
        step: String,
    ) {
        newTx.executeWithoutResult {
            val locked = users.recordFailure(user.id, props.maxFailedLogins, props.lockDuration)
            tenant.enterUser(user.id)
            val accountIds = accounts.membershipsOf(user.id).map { it.accountId }
            accountIds.forEach { events.publishEvent(LoginFailed(it, user.id, step)) }
            if (locked) {
                val minutes = props.lockDuration.toMinutes()
                accountIds.forEach { events.publishEvent(AccountLocked(it, user.id, minutes)) }
                outbox.send(mails.accountLocked(user, minutes))
                log.warn("Account of user {} locked for {} minutes after repeated failed sign-ins", user.id, minutes)
            }
        }
    }

    private companion object {
        const val VERIFY_EMAIL = "VERIFY_EMAIL"
    }
}

// --- 2FA for the signed-in user, password reset ---------------------------------------------------------

/** Optional TOTP (NF-05: "2FA available"). Runs in the request's tenant transaction. */
@Service
@Profile(RuntimeInstance.PROFILE_API)
internal class SecondFactorService(
    private val users: UserRepository,
    private val hasher: PasswordHasher,
    private val totp: Totp,
    private val cipher: TotpSecretCipher,
    private val events: ApplicationEventPublisher,
    private val props: IdentityProperties,
    private val outbox: Outbox,
    private val mails: IdentityMails,
) {
    /**
     * Wrong passwords on these pages, per user: after [PASSWORD_CHECKS] within [PASSWORD_WINDOW] even the right
     * one waits, so a stolen session can't be used to guess the password (security review, Dec 2026).
     */
    private val passwordFailures = RateLimiter(PASSWORD_CHECKS, PASSWORD_WINDOW)

    private fun checkPassword(
        user: UserRow,
        password: String,
    ) {
        val key = user.id.toString()
        if (passwordFailures.isLimited(key)) throw IdentityErrors.rateLimited()
        if (hasher.matches(password, user.passwordHash)) return
        passwordFailures.tryAcquire(key)
        throw IdentityErrors.currentPasswordWrong()
    }

    /**
     * Creates (or replaces) the not yet confirmed secret; returns Base32 secret and otpauth URI. Needs the
     * current password, so whoever holds a session can't lock the real user out with their own authenticator
     * (security review, Dec 2026).
     */
    fun start(
        principal: NelaPrincipal,
        password: String,
    ): Pair<String, String> {
        val user = users.findById(principal.userId) ?: throw IdentityErrors.loginRequired()
        checkPassword(user, password)
        val secret = Totp.newSecret()
        if (!users.setPendingTotpSecret(user.id, cipher.encrypt(secret))) throw IdentityErrors.wrongStep()
        return Base32.encode(secret) to Totp.otpauthUri(secret, user.email)
    }

    /** Confirms the first code, turns 2FA on and returns fresh recovery codes (shown once). */
    fun confirm(
        principal: NelaPrincipal,
        code: String,
    ): List<String> {
        val user = users.findById(principal.userId) ?: throw IdentityErrors.loginRequired()
        if (user.totpEnabled) throw IdentityErrors.wrongStep()
        val secret = user.totpSecret?.let(cipher::decrypt) ?: throw IdentityErrors.wrongStep()
        val step = totp.verify(secret, code, null) ?: throw IdentityErrors.invalidCode()
        if (!users.enableTotp(user.id, step)) throw IdentityErrors.wrongStep()
        val codes = List(props.recoveryCodeCount) { Tokens.newRecoveryCode() }
        users.replaceRecoveryCodes(user.id, codes.map { Tokens.sha256(Tokens.normaliseRecoveryCode(it)) })
        events.publishEvent(TotpEnabled(principal.accountId, user.id))
        outbox.send(mails.totpEnabled(user))
        return codes
    }

    fun disable(
        principal: NelaPrincipal,
        password: String,
    ) {
        val user = users.findById(principal.userId) ?: throw IdentityErrors.loginRequired()
        checkPassword(user, password)
        if (!user.totpEnabled) throw IdentityErrors.wrongStep()
        users.disableTotp(user.id)
        events.publishEvent(TotpDisabled(principal.accountId, user.id))
        outbox.send(mails.totpDisabled(user))
    }

    private companion object {
        const val PASSWORD_CHECKS = 5
        val PASSWORD_WINDOW: java.time.Duration = java.time.Duration.ofMinutes(15)
    }
}

/**
 * Password reset by email. A link is single use, valid for an hour, and only its SHA-256 is stored;
 * asking for it answers the same whether or not the address exists. A reset doesn't touch 2FA, and
 * ends every session of the user.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
internal class PasswordService(
    private val users: UserRepository,
    private val accounts: AccountRepository,
    private val tenant: TenantContext,
    private val hasher: PasswordHasher,
    private val policy: PasswordPolicy,
    private val mails: IdentityMails,
    private val outbox: Outbox,
    private val events: ApplicationEventPublisher,
    private val sessions: SessionStore,
    private val props: IdentityProperties,
    transactionManager: PlatformTransactionManager,
) {
    private val tx = TransactionTemplate(transactionManager)

    fun requestReset(email: String) {
        tx.executeWithoutResult {
            // Unconfirmed users too: the link in the mail proves the address (see confirmReset).
            val user = users.findByEmail(email) ?: return@executeWithoutResult
            val token = Tokens.newToken()
            users.insertToken(Tokens.sha256(token), user.id, PASSWORD_RESET, props.resetTokenValidity)
            outbox.send(mails.passwordReset(user, token))
        }
    }

    fun confirmReset(
        token: String,
        newPassword: String,
    ) {
        tx.executeWithoutResult {
            val userId = users.consumeToken(Tokens.sha256(token.trim()), PASSWORD_RESET) ?: throw IdentityErrors.invalidToken()
            val user = checkNotNull(users.findById(userId))
            policy.check(newPassword, user.email)
            users.updatePassword(user.id, hasher.hash(newPassword))
            // Older reset links (an earlier request, or one seen in a log) stop working.
            users.useOpenTokens(user.id, PASSWORD_RESET)
            users.resetFailures(user.id)
            sessions.endAll(user.id)
            outbox.send(mails.passwordChanged(user))
            tenant.enterUser(user.id)
            val memberships = accounts.membershipsOf(user.id)
            memberships.forEach { events.publishEvent(PasswordChanged(it.accountId, user.id, "reset")) }
            if (user.emailVerifiedAt == null) {
                // The reset link reached the mailbox, so the address is confirmed; whoever signed up with it
                // before no longer knows the password.
                users.markEmailVerified(user.id)
                memberships.forEach { events.publishEvent(EmailVerified(it.accountId, user.id)) }
            }
        }
    }

    private companion object {
        const val PASSWORD_RESET = "PASSWORD_RESET"
    }
}

/** Ends sessions directly in the Spring Session tables (password reset, removed helper). */
@org.springframework.stereotype.Component
internal class SessionStore(
    private val jdbc: JdbcClient,
    private val repository: org.springframework.beans.factory.ObjectProvider<
        org.springframework.session.FindByIndexNameSessionRepository<*>,
    >,
) {
    fun endAll(userId: UUID) {
        jdbc.sql("DELETE FROM spring_session WHERE principal_name = :user").param("user", userId.toString()).update()
    }

    /**
     * Ends the user's sessions in [accountId] only. A helper removed from one account stays signed in to
     * the accounts they own or help in elsewhere.
     */
    fun endIn(
        userId: UUID,
        accountId: UUID,
    ) {
        val sessions = repository.getIfAvailable() ?: return endAll(userId)
        sessions.findByPrincipalName(userId.toString()).forEach { (id, session) ->
            val context =
                session.getAttribute<org.springframework.security.core.context.SecurityContext>(
                    org.springframework.security.web.context.HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                )
            val principal = context?.authentication?.principal as? NelaPrincipal
            if (principal == null || principal.accountId == accountId) sessions.deleteById(id)
        }
    }
}

// --- Account, members, invitations (AC-03) ----------------------------------------------------------------

/** Runs in the request's tenant transaction (scoped to the principal's account). */
@Service
@Profile(RuntimeInstance.PROFILE_API)
internal class AccountService(
    private val users: UserRepository,
    private val accounts: AccountRepository,
    private val invitations: InvitationRepository,
    private val tenant: TenantContext,
    private val mails: IdentityMails,
    private val outbox: Outbox,
    private val events: ApplicationEventPublisher,
    private val sessions: SessionStore,
    private val props: IdentityProperties,
    private val clock: java.time.Clock,
) {
    companion object {
        const val CLOSURE_GRACE_DAYS = 30L
    }

    fun account(principal: NelaPrincipal): AccountRow =
        accounts.find(principal.accountId) ?: throw de.nela.platform.web
            .notFound("ACCOUNT")

    fun rename(
        principal: NelaPrincipal,
        name: String,
        version: Int,
    ): AccountRow {
        accounts.rename(principal.accountId, name, version) ?: throw de.nela.platform.web.Etags
            .conflict()
        events.publishEvent(AccountRenamed(principal.accountId, principal.userId))
        return account(principal)
    }

    fun members(principal: NelaPrincipal): List<MembershipRow> = accounts.membersOf(principal.accountId)

    /**
     * AC-03: the owner closes the account by typing its name again. Everything is deleted 30 days
     * later, so there is time for the export (and to change one's mind).
     */
    fun requestClosure(
        principal: NelaPrincipal,
        confirmation: String,
    ): AccountRow {
        val account = account(principal)
        if (!confirmation.trim().equals(account.name.trim(), ignoreCase = true)) {
            throw de.nela.platform.web.NelaException(
                "CLOSURE_CONFIRMATION_MISMATCH",
                org.springframework.http.HttpStatus.BAD_REQUEST,
                "Type the account name to confirm.",
            )
        }
        val due = clock.instant().plus(java.time.Duration.ofDays(CLOSURE_GRACE_DAYS))
        accounts.setDeletionDue(principal.accountId, due)
        val day =
            java.time.format.DateTimeFormatter
                .ofPattern("dd.MM.yyyy")
                .format(due.atZone(java.time.ZoneId.of("Europe/Berlin")))
        accounts.membersOf(principal.accountId).filter { it.role == AccountRole.OWNER }.forEach {
            outbox.send(mails.closure(it.email, it.displayName, account.name, day))
        }
        events.publishEvent(AccountClosureRequested(principal.accountId, principal.userId, due))
        return account(principal)
    }

    fun withdrawClosure(principal: NelaPrincipal): AccountRow {
        if (account(principal).deletionDueAt != null) {
            accounts.setDeletionDue(principal.accountId, null)
            events.publishEvent(AccountClosureWithdrawn(principal.accountId, principal.userId))
        }
        return account(principal)
    }

    fun invite(
        principal: NelaPrincipal,
        email: String,
        role: AccountRole = AccountRole.HELPER,
    ): UUID {
        if (role == AccountRole.OWNER) {
            throw NelaException("INVITATION_ROLE_INVALID", HttpStatus.BAD_REQUEST, "Only helpers and the tax advisor can be invited.")
        }
        if (accounts
                .membersOf(
                    principal.accountId,
                ).any { it.email.equals(email.trim(), ignoreCase = true) }
        ) {
            throw IdentityErrors.alreadyMember()
        }
        val inviter = checkNotNull(users.findById(principal.userId))
        val id = UUID.randomUUID()
        val token = Tokens.newToken()
        // Sending again replaces the older invitation: only the newest link works (security review, Dec 2026).
        invitations.withdrawOpenTo(principal.accountId, email)
        invitations.insert(id, principal.accountId, email, Tokens.sha256(token), principal.userId, props.invitationValidity, role)
        outbox.send(mails.invitation(email.trim(), inviter, account(principal).name, token, role))
        events.publishEvent(HelperInvited(principal.accountId, principal.userId, id))
        return id
    }

    fun openInvitations(principal: NelaPrincipal): List<InvitationRow> = invitations.open(principal.accountId)

    fun withdrawInvitation(
        principal: NelaPrincipal,
        id: UUID,
    ) {
        if (!invitations.withdraw(principal.accountId, id)) {
            throw de.nela.platform.web
                .notFound("INVITATION")
        }
        events.publishEvent(InvitationWithdrawn(principal.accountId, principal.userId, id))
    }

    fun preview(token: String): InvitationRow? = invitations.byToken(Tokens.sha256(token))

    /** The signed-in user (same email address) joins the inviting account; returns the new principal. */
    fun accept(
        principal: NelaPrincipal,
        token: String,
    ): NelaPrincipal {
        val invitation = preview(token)?.takeIf { it.usable(Instant.now()) } ?: throw IdentityErrors.invitationInvalid()
        val user = checkNotNull(users.findById(principal.userId))
        if (!invitation.email.equals(user.email, ignoreCase = true)) throw IdentityErrors.invitationForOtherAddress()
        tenant.enterAccount(invitation.accountId)
        if (accounts.membersOf(invitation.accountId).any { it.userId == user.id }) throw IdentityErrors.alreadyMember()
        if (!invitations.accept(invitation.id)) throw IdentityErrors.invitationInvalid()
        accounts.addMember(invitation.accountId, user.id, invitation.role)
        invitations.withdrawOpenTo(invitation.accountId, user.email)
        accounts.recordTerms(invitation.accountId, user.id, props.termsVersion)
        events.publishEvent(InvitationAccepted(invitation.accountId, user.id, invitation.id))
        return NelaPrincipal(user.id, invitation.accountId, invitation.role)
    }

    fun remove(
        principal: NelaPrincipal,
        userId: UUID,
    ) {
        val member =
            accounts.membersOf(principal.accountId).firstOrNull { it.userId == userId } ?: throw de.nela.platform.web
                .notFound("MEMBER")
        if (member.role == AccountRole.OWNER) throw IdentityErrors.cannotRemoveOwner()
        accounts.removeMember(principal.accountId, userId)
        // An older invitation to the same address must not let them back in.
        invitations.withdrawOpenTo(principal.accountId, member.email)
        sessions.endIn(userId, principal.accountId)
        events.publishEvent(MemberRemoved(principal.accountId, principal.userId, userId))
    }
}

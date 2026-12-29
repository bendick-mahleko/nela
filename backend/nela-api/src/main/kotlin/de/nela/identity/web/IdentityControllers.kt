package de.nela.identity.web

// Adapted from ERIKA de/erika/identity/web/AuthController.kt and SessionManager.kt (ADR 0002):
// keep behaviour in step when either side changes.

import de.nela.contract.api.AccountApi
import de.nela.contract.api.AuthApi
import de.nela.contract.api.MeApi
import de.nela.contract.model.Account
import de.nela.contract.model.AccountChoice
import de.nela.contract.model.AccountExport
import de.nela.contract.model.AccountUpdate
import de.nela.contract.model.ClosureRequest
import de.nela.contract.model.ExportState
import de.nela.contract.model.Invitation
import de.nela.contract.model.InvitationPreview
import de.nela.contract.model.InvitationRequest
import de.nela.contract.model.InvitationState
import de.nela.contract.model.LoginRequest
import de.nela.contract.model.Member
import de.nela.contract.model.PasswordConfirmation
import de.nela.contract.model.PasswordResetConfirm
import de.nela.contract.model.PasswordResetRequest
import de.nela.contract.model.Problem
import de.nela.contract.model.RecoveryCodes
import de.nela.contract.model.Role
import de.nela.contract.model.SecondFactorRequest
import de.nela.contract.model.Session
import de.nela.contract.model.SessionAccount
import de.nela.contract.model.SessionMembership
import de.nela.contract.model.SessionState
import de.nela.contract.model.SessionUser
import de.nela.contract.model.SignupPolicy
import de.nela.contract.model.SignupRequest
import de.nela.contract.model.TokenRequest
import de.nela.contract.model.TotpConfirmRequest
import de.nela.contract.model.TotpEnrolment
import de.nela.identity.AccountRepository
import de.nela.identity.AccountService
import de.nela.identity.AuthService
import de.nela.identity.IdentityErrors
import de.nela.identity.IdentityProperties
import de.nela.identity.PasswordService
import de.nela.identity.PendingLogin
import de.nela.identity.SecondFactorService
import de.nela.identity.SignUp
import de.nela.identity.UserRepository
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.security.RateLimiter
import de.nela.platform.tenancy.TenantContext
import de.nela.platform.web.Etags
import de.nela.platform.web.Idempotency
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Profile
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.context.SecurityContextRepository
import org.springframework.security.web.csrf.CsrfToken
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import de.nela.platform.security.AccountRole as DomainRole

/**
 * The HTTP side of signing in: the pending password step in the session, the Spring Security context
 * after sign-in, and session-ID rotation (no session fixation).
 */
@Component
@Profile(RuntimeInstance.PROFILE_API)
internal class SessionManager(
    private val request: HttpServletRequest,
    private val response: HttpServletResponse,
    private val contextRepository: SecurityContextRepository,
    private val props: IdentityProperties,
) {
    /** Starts a fresh session waiting for the second factor. Any previous sign-in ends. */
    fun beginPending(pending: PendingLogin) {
        request.getSession(false)?.invalidate()
        SecurityContextHolder.clearContext()
        request.getSession(true).setAttribute(PENDING, pending)
    }

    fun pending(): PendingLogin? {
        val pending = request.getSession(false)?.getAttribute(PENDING) as? PendingLogin ?: return null
        return pending.takeIf { it.startedAt.plus(props.pendingLoginTimeout).isAfter(Instant.now()) }
    }

    /** Signed in: the session now carries the principal, under a new session ID. */
    fun signIn(principal: NelaPrincipal) {
        val session = request.getSession(true)
        session.removeAttribute(PENDING)
        request.changeSessionId()
        val context = SecurityContextHolder.createEmptyContext().apply { authentication = principal.toAuthentication() }
        SecurityContextHolder.setContext(context)
        contextRepository.saveContext(context, request, response)
    }

    fun signOut() {
        request.getSession(false)?.invalidate()
        SecurityContextHolder.clearContext()
    }

    fun clientKey(): String = request.remoteAddr ?: "unknown"

    private companion object {
        const val PENDING = "nela.pendingLogin"
    }
}

@RestController
@Profile(RuntimeInstance.PROFILE_API)
internal class AuthController(
    private val auth: AuthService,
    private val passwords: PasswordService,
    private val sessions: SessionManager,
    private val sessionView: SessionView,
    private val request: HttpServletRequest,
    private val props: IdentityProperties,
) : AuthApi {
    private val attempts = RateLimiter(props.loginRateLimit, props.loginRateWindow)

    override fun getSession(): ResponseEntity<Session> {
        // Touch the deferred CSRF token so the XSRF-TOKEN cookie is written with this response.
        (request.getAttribute(CsrfToken::class.java.name) as? CsrfToken)?.token
        return ResponseEntity.ok(sessionView.current())
    }

    override fun getSignupPolicy(): ResponseEntity<SignupPolicy> = ResponseEntity.ok(SignupPolicy(termsVersion = props.termsVersion))

    override fun signUp(signupRequest: SignupRequest): ResponseEntity<Unit> {
        limit()
        try {
            auth.signUp(
                SignUp(
                    email = signupRequest.email,
                    password = signupRequest.password,
                    displayName = signupRequest.displayName,
                    accountName = signupRequest.accountName,
                    termsAccepted = signupRequest.termsAccepted,
                    termsVersion = signupRequest.termsVersion,
                    invitationToken = signupRequest.invitationToken,
                ),
            )
        } catch (e: DuplicateKeyException) {
            // Concurrent sign-up with the same address: the same answer as for an existing account.
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED).build()
    }

    override fun verifyEmail(tokenRequest: TokenRequest): ResponseEntity<Unit> {
        limit()
        auth.verifyEmail(tokenRequest.token)
        return ResponseEntity.noContent().build()
    }

    override fun logIn(loginRequest: LoginRequest): ResponseEntity<Session> {
        limit()
        val accepted = auth.checkPassword(loginRequest.email, loginRequest.password)
        if (accepted.totpEnabled) {
            sessions.beginPending(PendingLogin(accepted.userId, accepted.accountId, accepted.role, Instant.now()))
        } else {
            auth.completeLogin(accepted.userId, accepted.accountId, "password")
            sessions.signOut()
            sessions.signIn(NelaPrincipal(accepted.userId, accepted.accountId, accepted.role))
        }
        return ResponseEntity.ok(sessionView.current())
    }

    override fun logInSecondFactor(secondFactorRequest: SecondFactorRequest): ResponseEntity<Session> {
        limit()
        val pending = sessions.pending() ?: throw IdentityErrors.loginRequired()
        auth.verifySecondFactor(pending, secondFactorRequest.code, secondFactorRequest.recoveryCode)
        sessions.signIn(NelaPrincipal(pending.userId, pending.accountId, pending.role))
        return ResponseEntity.ok(sessionView.current())
    }

    override fun logOut(): ResponseEntity<Unit> {
        NelaPrincipal.currentOrNull()?.let(auth::logout)
        sessions.signOut()
        return ResponseEntity.noContent().build()
    }

    override fun requestPasswordReset(passwordResetRequest: PasswordResetRequest): ResponseEntity<Unit> {
        limit()
        passwords.requestReset(passwordResetRequest.email)
        return ResponseEntity.status(HttpStatus.ACCEPTED).build()
    }

    override fun confirmPasswordReset(passwordResetConfirm: PasswordResetConfirm): ResponseEntity<Unit> {
        limit()
        passwords.confirmReset(passwordResetConfirm.token, passwordResetConfirm.newPassword)
        return ResponseEntity.noContent().build()
    }

    private fun limit() {
        if (!attempts.tryAcquire(sessions.clientKey())) throw IdentityErrors.rateLimited()
    }
}

/** Builds the Session view of the current request (principal, or pending second factor). */
@Component
@Profile(RuntimeInstance.PROFILE_API)
internal class SessionView(
    private val sessions: SessionManager,
    private val users: UserRepository,
    private val accounts: AccountRepository,
    private val tenant: TenantContext,
    transactionManager: PlatformTransactionManager,
) {
    private val tx = TransactionTemplate(transactionManager)

    fun current(): Session {
        val principal = NelaPrincipal.currentOrNull()
        if (principal != null) {
            val user = users.findById(principal.userId) ?: return Session(state = SessionState.ANONYMOUS)
            val accountName =
                tx.execute {
                    tenant.enterAccount(principal.accountId)
                    accounts.find(principal.accountId)?.name
                } ?: return Session(state = SessionState.ANONYMOUS)
            // The request's own transaction, so a membership added in this request (accepting an invitation)
            // is listed; the user scope is ended again at once so it never widens later reads.
            val memberships =
                tx
                    .execute {
                        tenant.enterUser(principal.userId)
                        try {
                            accounts.accountsOf(principal.userId)
                        } finally {
                            tenant.leaveUser()
                        }
                    }.orEmpty()
            return Session(
                state = SessionState.AUTHENTICATED,
                user = SessionUser(user.id, user.email, user.displayName, user.totpEnabled),
                account = SessionAccount(principal.accountId, accountName),
                role = principal.role.api(),
                accounts = memberships.map { SessionMembership(it.id, it.name, it.role.api()) },
            )
        }
        return if (sessions.pending() !=
            null
        ) {
            Session(state = SessionState.SECOND_FACTOR_REQUIRED)
        } else {
            Session(state = SessionState.ANONYMOUS)
        }
    }
}

@RestController
@Profile(RuntimeInstance.PROFILE_API)
internal class MeController(
    private val secondFactor: SecondFactorService,
    private val auth: AuthService,
    private val sessions: SessionManager,
    private val sessionView: SessionView,
) : MeApi {
    override fun switchAccount(accountChoice: AccountChoice): ResponseEntity<Session> {
        val principal = auth.switchAccount(NelaPrincipal.current(), accountChoice.accountId)
        sessions.signIn(principal)
        return ResponseEntity.ok(sessionView.current())
    }

    override fun startTotpEnrolment(passwordConfirmation: PasswordConfirmation): ResponseEntity<TotpEnrolment> {
        val (secret, uri) = secondFactor.start(NelaPrincipal.current(), passwordConfirmation.password)
        return ResponseEntity.ok(TotpEnrolment(secret, uri))
    }

    override fun confirmTotpEnrolment(totpConfirmRequest: TotpConfirmRequest): ResponseEntity<RecoveryCodes> =
        ResponseEntity.ok(RecoveryCodes(secondFactor.confirm(NelaPrincipal.current(), totpConfirmRequest.code)))

    override fun disableTotp(passwordConfirmation: PasswordConfirmation): ResponseEntity<Unit> {
        secondFactor.disable(NelaPrincipal.current(), passwordConfirmation.password)
        return ResponseEntity.noContent().build()
    }
}

@RestController
@Profile(RuntimeInstance.PROFILE_API)
internal class AccountController(
    private val accounts: AccountService,
    private val idempotency: Idempotency,
    private val sessions: SessionManager,
    private val sessionView: SessionView,
    private val exports: de.nela.platform.export.ExportService,
    private val support: de.nela.identity.SupportService,
) : AccountApi {
    override fun requestSupport(
        idempotencyKey: String,
        supportRequest: de.nela.contract.model.SupportRequest,
    ): ResponseEntity<Unit> {
        idempotency.once(NelaPrincipal.current().accountId, idempotencyKey, "requestSupport") {
            support.request(supportRequest.topic.value, supportRequest.message, supportRequest.page)
        }
        return ResponseEntity.status(HttpStatus.CREATED).build()
    }

    override fun requestAccountClosure(closureRequest: ClosureRequest): ResponseEntity<Account> {
        val account = accounts.requestClosure(NelaPrincipal.current(), closureRequest.confirmation)
        return ResponseEntity.ok().eTag(Etags.of(account.version)).body(account.api())
    }

    override fun withdrawAccountClosure(): ResponseEntity<Account> {
        val account = accounts.withdrawClosure(NelaPrincipal.current())
        return ResponseEntity.ok().eTag(Etags.of(account.version)).body(account.api())
    }

    override fun listExports(): ResponseEntity<List<AccountExport>> = ResponseEntity.ok(exports.list().map { it.api() })

    override fun requestExport(idempotencyKey: String): ResponseEntity<AccountExport> {
        val id = idempotency.once(NelaPrincipal.current().accountId, idempotencyKey, "requestExport") { exports.request() }
        return ResponseEntity.status(HttpStatus.CREATED).body(exports.get(id.resourceId).api())
    }

    override fun downloadExport(exportId: UUID): ResponseEntity<Problem> =
        ResponseEntity.status(HttpStatus.SEE_OTHER).location(java.net.URI.create(exports.downloadUrl(exportId))).build()

    private fun de.nela.platform.export.ExportRow.api() =
        AccountExport(
            id = id,
            state = ExportState.forValue(state.name),
            requestedAt = requestedAt,
            readyAt = readyAt,
            expiresAt = expiresAt,
            propertySize = size,
        )

    private fun de.nela.identity.AccountRow.api() = Account(id, name, version, deletionDueAt?.atOffset(ZoneOffset.UTC))

    override fun getAccount(): ResponseEntity<Account> {
        val account = accounts.account(NelaPrincipal.current())
        return ResponseEntity.ok().eTag(Etags.of(account.version)).body(account.api())
    }

    override fun updateAccount(
        ifMatch: String,
        accountUpdate: AccountUpdate,
    ): ResponseEntity<Account> {
        val account = accounts.rename(NelaPrincipal.current(), accountUpdate.name, Etags.required(ifMatch))
        return ResponseEntity.ok().eTag(Etags.of(account.version)).body(account.api())
    }

    override fun listMembers(): ResponseEntity<List<Member>> =
        ResponseEntity.ok(accounts.members(NelaPrincipal.current()).map { Member(it.userId, it.displayName, it.email, it.role.api()) })

    override fun removeMember(userId: UUID): ResponseEntity<Unit> {
        accounts.remove(NelaPrincipal.current(), userId)
        return ResponseEntity.noContent().build()
    }

    override fun withdrawInvitation(invitationId: UUID): ResponseEntity<Unit> {
        accounts.withdrawInvitation(NelaPrincipal.current(), invitationId)
        return ResponseEntity.noContent().build()
    }

    override fun listInvitations(): ResponseEntity<List<Invitation>> =
        ResponseEntity.ok(
            accounts.openInvitations(NelaPrincipal.current()).map {
                Invitation(it.id, it.email, it.role.api(), it.expiresAt.atOffset(ZoneOffset.UTC))
            },
        )

    override fun inviteHelper(
        idempotencyKey: String,
        invitationRequest: InvitationRequest,
    ): ResponseEntity<Invitation> {
        val principal = NelaPrincipal.current()
        val result =
            idempotency.once(
                principal.accountId,
                idempotencyKey,
                "inviteHelper",
            ) {
                accounts.invite(
                    principal,
                    invitationRequest.email,
                    invitationRequest.role?.let { DomainRole.valueOf(it.value) } ?: DomainRole.HELPER,
                )
            }
        val invitation = accounts.openInvitations(principal).first { it.id == result.resourceId }
        return ResponseEntity
            .status(HttpStatus.CREATED)
            .body(Invitation(invitation.id, invitation.email, invitation.role.api(), invitation.expiresAt.atOffset(ZoneOffset.UTC)))
    }

    override fun previewInvitation(token: String): ResponseEntity<InvitationPreview> {
        val invitation = accounts.preview(token) ?: throw IdentityErrors.invitationInvalid()
        val state =
            when {
                invitation.acceptedAt != null -> InvitationState.USED
                !invitation.usable(Instant.now()) -> InvitationState.EXPIRED
                else -> InvitationState.VALID
            }
        return ResponseEntity.ok(
            InvitationPreview(
                accountName = invitation.accountName,
                email = invitation.email,
                role = invitation.role.api(),
                state = state,
            ),
        )
    }

    override fun acceptInvitation(token: String): ResponseEntity<Session> {
        val principal = accounts.accept(NelaPrincipal.current(), token)
        sessions.signIn(principal)
        return ResponseEntity.ok(sessionView.current())
    }
}

private fun DomainRole.api(): Role = Role.valueOf(name)

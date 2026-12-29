package de.nela.identity

// Adapted from ERIKA de/erika/identity/IdentitySupport.kt and Passwords.kt (ADR 0002): keep behaviour in step when either side changes.

import de.nela.platform.mail.Mail
import de.nela.platform.mail.MailProperties
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.AccountRole
import de.nela.platform.web.NelaException
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.MessageSource
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.HexFormat
import java.util.Locale

@ConfigurationProperties("nela.identity")
data class IdentityProperties(
    /** Base64 AES-256 key for TOTP secrets at rest. Required for the API role. */
    val totpEncryptionKey: String = "",
    val maxFailedLogins: Int = 5,
    val lockDuration: Duration = Duration.ofMinutes(15),
    /** Sign-in attempts (password or code) per client IP and window. */
    val loginRateLimit: Int = 20,
    val loginRateWindow: Duration = Duration.ofMinutes(5),
    val verificationTokenValidity: Duration = Duration.ofHours(48),
    val resetTokenValidity: Duration = Duration.ofHours(1),
    val invitationValidity: Duration = Duration.ofDays(14),
    /** How long the password step stays valid while waiting for the second factor. */
    val pendingLoginTimeout: Duration = Duration.ofMinutes(10),
    val recoveryCodeCount: Int = 10,
    /** Version of the terms of use and data-processing agreement (AVV) new accounts accept (NF-04). */
    val termsVersion: String = "2027-05",
    val secureCookies: Boolean = true,
)

@Configuration(proxyBeanMethods = false)
@Profile(RuntimeInstance.PROFILE_API)
class IdentityConfiguration {
    @Bean
    fun totpSecretCipher(props: IdentityProperties): TotpSecretCipher {
        check(props.totpEncryptionKey.isNotBlank()) { "Set nela.identity.totp-encryption-key (NELA_TOTP_ENCRYPTION_KEY)" }
        return TotpSecretCipher(props.totpEncryptionKey)
    }

    @Bean
    fun totp(): Totp = Totp(Clock.systemUTC())
}

/** ASVS 2.1.7: new passwords are checked against known breaches with the k-anonymity range API. */
@ConfigurationProperties("nela.passwords")
data class PasswordProperties(
    val breachCheck: Boolean = true,
    val breachApi: String = "https://api.pwnedpasswords.com",
)

/**
 * Rules for new passwords (sign-up, reset): at least 12 characters (also in the contract), not
 * containing the email address or account name, and not in a known breach.
 *
 * The breach check (as in ERIKA, Stage 10) sends only the first 5 hex characters of the password's
 * SHA-1 (k-anonymity) and asks for padded answers. If the service can't be reached, the password is
 * accepted (fail open): sign-up must stay available, and the other rules still apply.
 */
@Component
class PasswordPolicy(
    private val props: PasswordProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val http: RestClient =
        RestClient
            .builder()
            .baseUrl(props.breachApi)
            .requestFactory(
                SimpleClientHttpRequestFactory().apply {
                    setConnectTimeout(Duration.ofSeconds(2))
                    setReadTimeout(Duration.ofSeconds(3))
                },
            ).build()

    fun check(
        password: String,
        email: String,
        accountName: String? = null,
    ) {
        val lowered = password.lowercase()
        if (password.length < MIN_LENGTH ||
            lowered.contains(email.trim().lowercase()) ||
            accountName?.trim()?.takeIf { it.length >= 3 }?.let { lowered.contains(it.lowercase()) } == true
        ) {
            throw IdentityErrors.weakPassword()
        }
        if (props.breachCheck && breached(password)) {
            throw NelaException(
                "PASSWORD_BREACHED",
                HttpStatus.BAD_REQUEST,
                "This password appears in known data breaches. Please choose another one.",
            )
        }
    }

    /** True if the password appears in the breach corpus; false if not or if the service is unavailable. */
    fun breached(password: String): Boolean {
        val sha1 = HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance("SHA-1").digest(password.toByteArray()))
        val prefix = sha1.take(PREFIX)
        val suffix = sha1.drop(PREFIX)
        return try {
            val body =
                http
                    .get()
                    .uri("/range/{prefix}", prefix)
                    .header("Add-Padding", "true")
                    .retrieve()
                    .body(String::class.java)
                    .orEmpty()
            body.lineSequence().any { line ->
                val (hash, count) = line.trim().split(':').let { (it.getOrNull(0) ?: "") to (it.getOrNull(1)?.toIntOrNull() ?: 0) }
                hash.equals(suffix, ignoreCase = true) && count > 0
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") e: RuntimeException,
        ) {
            log.warn("Breached-password check unavailable ({}); password accepted", e.javaClass.simpleName)
            false
        }
    }

    private companion object {
        const val PREFIX = 5
        const val MIN_LENGTH = 12
    }
}

/** Stable error codes of the identity module (RFC 9457 `code`). */
internal object IdentityErrors {
    fun invalidCredentials() = NelaException("INVALID_CREDENTIALS", HttpStatus.UNAUTHORIZED, "Email address or password is wrong.")

    fun invalidCode() = NelaException("INVALID_CODE", HttpStatus.UNAUTHORIZED, "The code is wrong or has expired.")

    fun emailNotVerified() = NelaException("EMAIL_NOT_VERIFIED", HttpStatus.FORBIDDEN, "Please confirm your email address first.")

    fun loginRequired() = NelaException("LOGIN_REQUIRED", HttpStatus.UNAUTHORIZED, "Please sign in with your password first.")

    fun wrongStep() = NelaException("WRONG_LOGIN_STEP", HttpStatus.CONFLICT, "This step is not possible in the current state.")

    fun rateLimited() = NelaException("RATE_LIMITED", HttpStatus.TOO_MANY_REQUESTS, "Too many attempts. Please wait a few minutes.")

    fun invalidToken() = NelaException("INVALID_TOKEN", HttpStatus.BAD_REQUEST, "The link is invalid or has expired.")

    fun weakPassword() =
        NelaException(
            "WEAK_PASSWORD",
            HttpStatus.BAD_REQUEST,
            "The password needs at least 12 characters and must not contain your email address or account name.",
        )

    fun termsRequired() =
        NelaException("TERMS_REQUIRED", HttpStatus.BAD_REQUEST, "Please accept the terms and the data-processing agreement.")

    fun termsOutdated() =
        NelaException("TERMS_OUTDATED", HttpStatus.CONFLICT, "The terms have changed. Please reload and accept the current version.")

    fun accountNameRequired() = NelaException("ACCOUNT_NAME_REQUIRED", HttpStatus.BAD_REQUEST, "Please give your account a name.")

    fun invitationForOtherAddress() =
        NelaException("INVITATION_OTHER_ACCOUNT", HttpStatus.FORBIDDEN, "This invitation is for another email address.")

    fun invitationInvalid() = NelaException("INVITATION_INVALID", HttpStatus.GONE, "This invitation has expired or was already used.")

    fun alreadyMember() = NelaException("ALREADY_MEMBER", HttpStatus.CONFLICT, "This person already belongs to the account.")

    fun cannotRemoveOwner() = NelaException("OWNER_NOT_REMOVABLE", HttpStatus.CONFLICT, "The owner can't be removed.")

    fun currentPasswordWrong() = NelaException("CURRENT_PASSWORD_WRONG", HttpStatus.BAD_REQUEST, "The password is wrong.")
}

/** Account emails in German (NF-11); texts in `i18n/mail.properties`. */
@Component
internal class IdentityMails(
    private val messages: MessageSource,
    private val props: MailProperties,
) {
    fun verifyEmail(
        user: UserRow,
        token: String,
    ) = mail(user.email, "verify", user.displayName, "${props.webBaseUrl}/anmelden/bestaetigen?token=$token")

    fun alreadyRegistered(user: UserRow) = mail(user.email, "exists", user.displayName, "${props.webBaseUrl}/anmelden")

    fun pendingRegistration(user: UserRow) =
        mail(user.email, "pending", user.displayName, "${props.webBaseUrl}/anmelden/passwort-vergessen")

    fun passwordReset(
        user: UserRow,
        token: String,
    ) = mail(user.email, "reset", user.displayName, "${props.webBaseUrl}/anmelden/neues-passwort?token=$token")

    fun closure(
        to: String,
        name: String,
        accountName: String,
        deletionDate: String,
    ) = mail(to, "closure", name, accountName, deletionDate, "${props.webBaseUrl}/konto")

    fun totpEnabled(user: UserRow) = mail(user.email, "totpon", user.displayName, "${props.webBaseUrl}/anmelden/passwort-vergessen")

    fun totpDisabled(user: UserRow) = mail(user.email, "totpoff", user.displayName, "${props.webBaseUrl}/anmelden/passwort-vergessen")

    fun passwordChanged(user: UserRow) = mail(user.email, "pwchanged", user.displayName, "${props.webBaseUrl}/anmelden/passwort-vergessen")

    fun accountLocked(
        user: UserRow,
        minutes: Long,
    ) = mail(user.email, "locked", user.displayName, minutes)

    fun invitation(
        to: String,
        inviter: UserRow,
        accountName: String,
        token: String,
        role: AccountRole,
    ) = mail(
        to,
        if (role == AccountRole.TAX_ADVISOR) "invitationadvisor" else "invitation",
        inviter.displayName,
        accountName,
        "${props.webBaseUrl}/einladung?token=$token",
    )

    private fun mail(
        to: String,
        key: String,
        vararg args: Any,
    ): Mail =
        Mail(
            to = to,
            subject = messages.getMessage("mail.$key.subject", args, GERMAN),
            body = messages.getMessage("mail.$key.body", args, GERMAN),
        )

    private companion object {
        val GERMAN: Locale = Locale.GERMAN
    }
}

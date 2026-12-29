package de.nela.platform.web

import de.nela.platform.runtime.RuntimeInstance
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.apache.catalina.connector.Connector
import org.apache.tomcat.util.net.SSLHostConfig
import org.apache.tomcat.util.net.SSLHostConfigCertificate
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory
import org.springframework.boot.web.server.WebServerFactoryCustomizer
import org.springframework.context.annotation.Profile
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import java.security.KeyStore
import java.security.cert.CertificateFactory

/**
 * The internal port for server-to-server calls from ERIKA (Stage 9, ADR 0012): HTTPS with mutual TLS.
 * Tomcat accepts only clients whose certificate is signed by [clientCa] (ERIKA's certificate
 * authority); everyone else fails the TLS handshake. Reachable on the shared Docker network only; the
 * reverse proxy never routes it. Off when [port] is 0.
 */
@ConfigurationProperties("nela.internal")
data class InternalPortProperties(
    val port: Int = 0,
    /** NELA's server certificate and key for this port (PEM files). */
    val certificate: String = "",
    val privateKey: String = "",
    /** The CA that signs ERIKA's client certificate (PEM): a public certificate, no secret. */
    val clientCa: String = "",
    /**
     * The name ERIKA's client certificate must carry (DNS subject alternative name or common name), e.g.
     * `erika-api`. If the CA also signs ERIKA's other services, only this one may call NELA. Empty = any
     * certificate from [clientCa] (security review, Dec 2026).
     */
    val clientName: String = "",
)

@Component
@Profile(RuntimeInstance.PROFILE_API)
class InternalPortConnector(
    private val props: InternalPortProperties,
) : WebServerFactoryCustomizer<TomcatServletWebServerFactory> {
    override fun customize(factory: TomcatServletWebServerFactory) {
        if (props.port == 0) return
        require(props.certificate.isNotBlank() && props.privateKey.isNotBlank() && props.clientCa.isNotBlank()) {
            "nela.internal.port is set, but the certificate, key or client CA is missing"
        }
        val ssl =
            SSLHostConfig().apply {
                hostName = "_default_"
                setCertificateVerification("required")
                setTrustStore(loadTrustStore(props.clientCa))
                setProtocols("TLSv1.3,TLSv1.2")
                addCertificate(
                    SSLHostConfigCertificate(this, SSLHostConfigCertificate.Type.UNDEFINED).apply {
                        certificateFile = props.certificate
                        certificateKeyFile = props.privateKey
                    },
                )
            }
        val connector =
            Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL).apply {
                port = props.port
                scheme = "https"
                secure = true
                setProperty("SSLEnabled", "true")
                addSslHostConfig(ssl)
            }
        factory.addAdditionalConnectors(connector)
    }

    /** The CA certificate(s) in the PEM file as an in-memory trust store (JSSE ignores a PEM CA file). */
    private fun loadTrustStore(pemFile: String): KeyStore {
        val certificates =
            java.io
                .File(pemFile)
                .inputStream()
                .use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
        require(certificates.isNotEmpty()) { "No certificate in $pemFile" }
        return KeyStore.getInstance("PKCS12").apply {
            load(null)
            certificates.forEachIndexed { i, c -> setCertificateEntry("client-ca-$i", c) }
        }
    }
}

/**
 * Keeps the two ports apart: `/api/v1/internal/` answers only on the internal port, and the internal
 * port answers nothing else. Both cases look like an unknown address (404).
 */
@Component
@Profile(RuntimeInstance.PROFILE_API)
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
class InternalPortGuard(
    private val props: InternalPortProperties,
) : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val internalPath = routedPath(request).startsWith(INTERNAL_PREFIX)
        val internalPort = props.port != 0 && request.localPort == props.port
        if (internalPath != internalPort) {
            response.status = HttpServletResponse.SC_NOT_FOUND
            return
        }
        if (internalPort && props.clientName.isNotBlank() && props.clientName !in clientNames(request)) {
            response.status = HttpServletResponse.SC_FORBIDDEN
            return
        }
        filterChain.doFilter(request, response)
    }

    /** DNS subject alternative names and common name of the client certificate the TLS handshake verified. */
    private fun clientNames(request: HttpServletRequest): Set<String> {
        val chain = request.getAttribute("jakarta.servlet.request.X509Certificate") as? Array<*>
        val certificate = chain?.firstOrNull() as? java.security.cert.X509Certificate ?: return emptySet()
        val dns =
            certificate.subjectAlternativeNames
                .orEmpty()
                .filter { it[0] == DNS_NAME }
                .map { it[1].toString() }
        val cn =
            javax.naming.ldap
                .LdapName(certificate.subjectX500Principal.name)
                .rdns
                .filter { it.type.equals("CN", ignoreCase = true) }
                .map { it.value.toString() }
        return (dns + cn).toSet()
    }

    companion object {
        const val INTERNAL_PREFIX = "/api/v1/internal/"
        private const val DNS_NAME = 2

        /**
         * The path the request is routed by: decoded and normalised by Tomcat, without anything a proxy
         * header adds. The raw request URI is not enough: `/api/v1/%69nternal/...` reaches the internal
         * controllers too, and lower case covers any case-insensitive matching.
         */
        fun routedPath(request: HttpServletRequest): String = (request.servletPath + (request.pathInfo ?: "")).lowercase()
    }
}

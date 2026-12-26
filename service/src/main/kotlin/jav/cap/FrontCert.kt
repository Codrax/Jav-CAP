package jav.cap

import jav.link.TlsIdentity
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.cert.X509Certificate
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * The TLS front's certificate fetched from its address (owner: /etc/letsencrypt is root-only, "just give it its own
 * url"). `front_cert=https://javy.example.com` (or a bare host, or host:port): the proxy connects like a browser and
 * takes the certificate's fingerprint, but only if it's valid for that name and issued by a real authority — otherwise
 * someone in the middle of this fetch could hand over their own. If the name doesn't resolve here (no hairpin NAT),
 * nginx on 127.0.0.1 is asked with the same name and the same check. Cached 10 min (renewals), failures retried after 1.
 */
class FrontCert(private val log: (String) -> Unit) {
    private var cachedFor = ""
    private var fingerprint: String? = null
    private var until = 0L

    @Synchronized
    fun fingerprint(spec: String): String? {
        val now = System.currentTimeMillis()
        if (spec == cachedFor && now < until) return fingerprint
        val (host, port) = parse(spec)
        val fp = runCatching { fetch(host, port, host) }.recoverCatching { fetch("127.0.0.1", port, host) }
        fp.onFailure { log("front_cert $spec: can't get a valid certificate (${it.message})") }
        if (fp.isSuccess && fp.getOrNull() != fingerprint) log("front_cert $spec: ${fp.getOrNull()}")
        cachedFor = spec; fingerprint = fp.getOrNull()
        until = now + if (fp.isSuccess) 10 * 60_000 else 60_000
        return fingerprint
    }

    companion object {
        fun isAddress(spec: String) = spec.contains("://") || (!spec.startsWith("/") && !spec.startsWith(".") && !spec.endsWith(".pem") && !spec.endsWith(".crt"))

        fun parse(spec: String): Pair<String, Int> {
            val u = URI(if (spec.contains("://")) spec.trim() else "https://${spec.trim()}")
            val port = u.port.takeIf { it > 0 } ?: 443   // http:// written: TLS is still on 443
            return (u.host ?: error("no host in $spec")) to port
        }

        /** Connects to [address]:[port] asking for [name] (SNI); the chain must be valid for [name] (system CAs). */
        fun fetch(address: String, port: Int, name: String): String {
            Socket().use { raw ->
                raw.connect(InetSocketAddress(address, port), 5_000); raw.soTimeout = 5_000
                val s = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, name, port, true) as SSLSocket
                s.sslParameters = s.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }   // name check
                s.use {
                    it.startHandshake()   // throws unless the chain is trusted and valid for [name]
                    return TlsIdentity.fingerprint(it.session.peerCertificates[0] as X509Certificate)
                }
            }
        }
    }
}

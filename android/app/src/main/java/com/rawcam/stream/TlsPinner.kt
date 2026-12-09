package com.rawcam.stream

import android.content.Context
import android.util.Log
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Certificate pinning for the RawCam host.
 *
 * The PC uses a self-signed certificate, so there is no certificate authority to
 * lean on. Instead the phone pins the SHA-256 fingerprint of the certificate it
 * first saw for an address and refuses any other from then on — the same model
 * SSH host keys use. The first connection is therefore trust-on-first-use, which
 * protects every session after it and is why the fingerprint is surfaced in the
 * UI rather than hidden.
 */
class TlsPinner(private val context: Context) : X509TrustManager {

    /** Notified the first time an address is trusted, so the UI can show it. */
    var onFirstTrust: ((host: String, fingerprint: String) -> Unit)? = null

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        if (chain.isNullOrEmpty()) throw CertificateException("empty certificate chain")
        val fingerprint = sha256Hex(chain[0].encoded)
        val host = pendingHost ?: throw CertificateException("no host selected for pinning")

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString(keyFor(host), null)

        when {
            stored == null -> {
                prefs.edit().putString(keyFor(host), fingerprint).apply()
                Log.i(TAG, "pinned $host -> $fingerprint")
                onFirstTrust?.invoke(host, fingerprint)
            }

            !stored.equals(fingerprint, ignoreCase = true) -> {
                Log.e(TAG, "fingerprint mismatch for $host: expected $stored got $fingerprint")
                throw CertificateException(
                    "RawCam host at $host presented a different certificate than the one " +
                        "previously pinned. Refusing to stream.")
            }
        }
    }

    fun pinnedFingerprint(host: String): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(keyFor(host), null)

    fun forget(host: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(keyFor(host)).apply()
    }

    companion object {
        private const val TAG = "RawCam"
        private const val PREFS = "rawcam_tls"

        /** Set immediately before a handshake so the callback knows what to pin. */
        @Volatile
        private var pendingHost: String? = null

        fun selectHost(host: String) {
            pendingHost = host
        }

        fun keyFor(host: String) = "pin:$host"

        fun sha256Hex(data: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(data)
                .joinToString("") { "%02X".format(it) }

        /**
         * Builds a client context that pins rather than trusting the system CA store.
         */
        fun createClientContext(pinner: TlsPinner): SSLContext {
            val context = SSLContext.getInstance("TLS")
            context.init(null, arrayOf<TrustManager>(pinner), null)
            return context
        }

        /** Wraps an established TCP connection in TLS1.3 and completes the handshake. */
        fun wrap(socket: java.net.Socket, host: String, port: Int, pinner: TlsPinner): SSLSocket {
            selectHost(host)
            val ssl = createClientContext(pinner)
                .socketFactory
                .createSocket(socket, host, port, true) as SSLSocket
            ssl.useClientMode = true
            // Prefer1.3 and allow1.2 for hosts that have not enabled it yet.
            ssl.enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2")
            ssl.startHandshake()
            return ssl
        }
    }
}

package macdrop

import java.io.ByteArrayOutputStream
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** This device's self-signed certificate. AirDrop's "Everyone" mode accepts it. */
class Identity(val privateKey: ByteArray, val certificate: ByteArray) {
    val fingerprint: ByteArray get() = MessageDigest.getInstance("SHA-256").digest(certificate)

    val context: SSLContext by lazy {
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(certificate.inputStream())
        val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(privateKey))
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null); setKeyEntry("me", key, CharArray(0), arrayOf(cert))
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, CharArray(0)) }
        SSLContext.getInstance("TLS").apply { init(keys.keyManagers, arrayOf(AcceptAny), null) }
    }

    /** Starts TLS on top of an already open connection. */
    fun wrap(socket: Socket, client: Boolean): SSLSocket =
        (context.socketFactory.createSocket(socket, "airdrop", socket.port, true) as SSLSocket).apply {
            useClientMode = client
            startHandshake()
        }

    companion object {
        fun create(): Identity {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            return Identity(pair.private.encoded, selfSigned(pair.public.encoded, pair.private))
        }
    }
}

// AirDrop "Everyone" certificates are self-signed by design, so there is no authority to check against.
// Who may connect is decided by the pairing check in PhoneLink, which is bound to the phone's certificate.
private object AcceptAny : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

private fun selfSigned(publicKey: ByteArray, key: PrivateKey): ByteArray {
    fun der(tag: Int, vararg parts: ByteArray): ByteArray {
        val size = parts.sumOf { it.size }
        val out = ByteArrayOutputStream()
        out.write(tag)
        when {
            size < 0x80 -> out.write(size)
            size < 0x100 -> { out.write(0x81); out.write(size) }
            else -> { out.write(0x82); out.write(size ushr 8); out.write(size) }
        }
        parts.forEach(out::write)
        return out.toByteArray()
    }
    val sha256Rsa = der(0x30, der(0x06, byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 1, 1, 0x0b)), der(0x05))
    val name = der(0x30, der(0x31, der(0x30, der(0x06, byteArrayOf(0x55, 4, 3)), der(0x0c, "MacDrop".toByteArray()))))
    val serial = ByteArray(16).also { java.security.SecureRandom().nextBytes(it); it[0] = 1 }
    val validity = der(0x30, der(0x17, "250101000000Z".toByteArray()), der(0x17, "490101000000Z".toByteArray()))
    val body = der(0x30, der(0xa0, der(0x02, byteArrayOf(2))), der(0x02, serial), sha256Rsa, name, validity, name, publicKey)
    val signature = Signature.getInstance("SHA256withRSA").run { initSign(key); update(body); sign() }
    return der(0x30, body, sha256Rsa, der(0x03, byteArrayOf(0), signature))
}

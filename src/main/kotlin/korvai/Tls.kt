package korvai

import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.ExtendedSSLSession
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager

/**
 * Encrypted links between nodes that share a [secret].
 *
 * Certificates prove nothing here: each node makes one up when it starts and accepts any. What proves that the other
 * side belongs to the cluster is [proof], which needs the secret and holds for one TLS session only. Somebody in the
 * middle would have a different session with each side, so passing on the proof of one does not convince the other.
 */
class Tls(private val secret: ByteArray) {
    private val context = SSLContext.getInstance("TLSv1.3")

    init {
        val password = CharArray(0)
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null, password)
            setKeyEntry("node", keys.private, password, arrayOf(selfSigned(keys)))
        }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
        context.init(managers.keyManagers, arrayOf(AcceptAny), null)
    }

    /** Sets up TLS on [plain] and shakes hands. */
    fun wrap(plain: Socket, client: Boolean): SSLSocket {
        val s = context.socketFactory.createSocket(plain, "node", plain.port, true) as SSLSocket
        s.useClientMode = client
        s.enabledProtocols = arrayOf("TLSv1.3")
        s.startHandshake()
        return s
    }

    /** One end of a connection, for whoever reads and writes the socket itself. */
    fun engine(client: Boolean): SSLEngine = context.createSSLEngine().apply {
        useClientMode = client
        enabledProtocols = arrayOf("TLSv1.3")
    }

    fun proof(s: SSLSocket, byClient: Boolean, hello: ByteArray) = proof(s.session, byClient, hello)

    /** Shows that the client or the server of the session [s] knows the secret and says [hello]. */
    fun proof(s: SSLSession, byClient: Boolean, hello: ByteArray): ByteArray {
        val session = (s as ExtendedSSLSession).exportKeyingMaterialData("EXPERIMENTAL korvai cluster", ByteArray(0), 32)
        return Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(secret, "HmacSHA256"))
            update(if (byClient) 1 else 2) // so that a side cannot be shown its own proof
            update(session)
            doFinal(hello)
        }
    }

    private object AcceptAny : X509ExtendedTrustManager() {
        override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) = Unit
        override fun checkClientTrusted(chain: Array<X509Certificate>, type: String, socket: Socket?) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, type: String, socket: Socket?) = Unit
        override fun checkClientTrusted(chain: Array<X509Certificate>, type: String, engine: SSLEngine?) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, type: String, engine: SSLEngine?) = Unit
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    }

    /** The smallest certificate that TLS takes. The JDK can read them but has no public way to make one. */
    private fun selfSigned(keys: java.security.KeyPair): X509Certificate {
        fun der(tag: Int, vararg parts: ByteArray): ByteArray {
            val body = parts.fold(ByteArray(0)) { a, b -> a + b }
            val n = body.size
            val length = when {
                n < 0x80 -> byteArrayOf(n.toByte())
                n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
                else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
            }
            return byteArrayOf(tag.toByte()) + length + body
        }
        fun sequence(vararg parts: ByteArray) = der(0x30, *parts)
        fun oid(vararg bytes: Int) = der(0x06, ByteArray(bytes.size) { bytes[it].toByte() })
        fun time(t: Instant) = der(0x18, DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'").withZone(ZoneOffset.UTC).format(t).toByteArray())

        val ecdsaWithSha256 = sequence(oid(0x2a, 0x86, 0x48, 0xce, 0x3d, 0x04, 0x03, 0x02))
        val name = sequence(der(0x31, sequence(oid(0x55, 0x04, 0x03), der(0x0c, "korvai".toByteArray()))))
        val now = Instant.now()
        val body = sequence(
            der(0xa0, der(0x02, byteArrayOf(2))), // version 3
            der(0x02, BigInteger(64, SecureRandom()).setBit(0).toByteArray()),
            ecdsaWithSha256, name, sequence(time(now.minusSeconds(86_400)), time(now.plusSeconds(3_650L * 86_400))), name,
            keys.public.encoded,
        )
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private)
            update(body)
            sign()
        }
        val certificate = sequence(body, ecdsaWithSha256, der(0x03, byteArrayOf(0), signature))
        return CertificateFactory.getInstance("X.509").generateCertificate(certificate.inputStream()) as X509Certificate
    }
}

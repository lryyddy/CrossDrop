package com.fastdrop.transfer.protocol

import java.security.*
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.net.Socket
import javax.net.ssl.*
import java.io.*

fun ByteArray.hex(): String {
    val alphabet = "0123456789abcdef"
    return buildString(size * 2) {
        for (b in this@hex) {
            append(alphabet[(b.toInt() and 255) ushr 4])
            append(alphabet[b.toInt() and 15])
        }
    }
}
fun ByteArray.sha() = MessageDigest.getInstance("SHA-256").digest(this).hex()
fun String.isPin() = length == 64 && all { it in "0123456789abcdef" }
fun String.isId() = length in 1..64 && all { it.isLetterOrDigit() || it in "-_" }

// An installation owns one non-exportable key. The certificate fingerprint is also the
// discovery id. Unknown devices may ask for consent, never inherit an old trust grant.
class TransportSecurity(key: PrivateKey, cert: X509Certificate) {
    val certificate = cert
    val pin = cert.encoded.sha()
    private val km = object : X509ExtendedKeyManager() {
        override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
            if (types?.any { it.startsWith("EC") } == true) "local" else null
        override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) =
            if (type?.startsWith("EC") == true) "local" else null
        override fun getClientAliases(type: String?, issuers: Array<out Principal>?) =
            if (type?.startsWith("EC") == true) arrayOf("local") else null
        override fun getServerAliases(type: String?, issuers: Array<out Principal>?) = getClientAliases(type, issuers)
        override fun getCertificateChain(alias: String?) = arrayOf(cert)
        override fun getPrivateKey(alias: String?) = key
    }
    // Only the local device protocol uses this verifier. The self-signature
    // is checked here. The full expected fingerprint is bound in open() and
    // the server binds each offer and upload to its TLS peer certificate.
    internal val tm = object : X509TrustManager {
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = validate(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) = validate(chain)
        private fun validate(chain: Array<out X509Certificate>) {
            val leaf = chain.singleOrNull() ?: throw CertificateException("设备证书无效")
            try {
                leaf.checkValidity()
                if (leaf.publicKey.algorithm != "EC") throw CertificateException("设备密钥类型错误")
                leaf.verify(leaf.publicKey)
            } catch (e: GeneralSecurityException) { throw CertificateException("设备证书验证失败", e) }
        }
    }
    private val context = SSLContext.getInstance("TLS").apply {
        init(arrayOf(km), arrayOf(tm), SecureRandom())
    }
    fun listener(app: Boolean = true) = (context.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
        enabledProtocols = supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
        needClientAuth = app
    }
    fun open(raw: Socket, host: String, port: Int, expected: String?): SSLSocket {
        val s = context.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        s.enabledProtocols = s.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
        s.startHandshake()
        val remote = s.session.peerCertificates.first().encoded.sha()
        if (expected != null && remote != expected) throw SSLPeerUnverifiedException("设备身份已变更，请重新扫码核对")
        return s
    }
    fun connect(raw: Socket, host: String, port: Int, expected: String?, block: (SSLSocket,String) -> Unit) {
        open(raw,host,port,expected).use { block(it,it.session.peerCertificates.first().encoded.sha()) }
    }
}

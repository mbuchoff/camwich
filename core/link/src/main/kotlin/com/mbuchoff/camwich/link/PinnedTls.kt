package com.mbuchoff.camwich.link

import com.mbuchoff.camwich.pairing.Identity
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

class PinnedTls(privateKey: KeyStore.PrivateKeyEntry, peerFingerprint: String) {
    private val context = SSLContext.getInstance(PROTOCOL).apply {
        init(arrayOf(IdentityManager(privateKey)), arrayOf(PinnedCertificate(peerFingerprint)), null)
    }

    fun listen(address: InetAddress, port: Int): SSLServerSocket =
        (context.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
            enabledProtocols = arrayOf(PROTOCOL)
            needClientAuth = true
            reuseAddress = true
            bind(InetSocketAddress(address, port))
            soTimeout = 1_000
        }

    fun connect(raw: Socket, address: InetAddress, port: Int): SSLSocket {
        raw.connect(InetSocketAddress(address, port), 1_500)
        return (context.socketFactory.createSocket(raw, address.hostAddress, port, true) as SSLSocket).apply {
            enabledProtocols = arrayOf(PROTOCOL)
        }
    }

    companion object {
        const val PROTOCOL = "TLSv1.3"
    }
}

internal class PinnedCertificate(private val fingerprint: String) : X509TrustManager {
    override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = verify(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = verify(chain)

    private fun verify(chain: Array<out X509Certificate>?) {
        val key = chain?.firstOrNull()?.publicKey ?: throw CertificateException("Peer did not present a certificate")
        val actual = Identity.fingerprint(key)
        if (!MessageDigest.isEqual(fingerprint.toByteArray(), actual.toByteArray())) {
            throw CertificateException("Peer identity differs from the tap")
        }
    }
}

private class IdentityManager(private val entry: KeyStore.PrivateKeyEntry) : X509ExtendedKeyManager() {
    private val certificates = entry.certificateChain.map { it as X509Certificate }.toTypedArray()

    override fun getCertificateChain(alias: String?) = certificates.takeIf { alias == IDENTITY }?.copyOf()
    override fun getPrivateKey(alias: String?): PrivateKey? = entry.privateKey.takeIf { alias == IDENTITY }
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = aliases(keyType)
    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = aliases(keyType)
    override fun chooseClientAlias(keyTypes: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = choose(keyTypes)
    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = aliases(keyType)?.first()
    override fun chooseEngineClientAlias(keyTypes: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = choose(keyTypes)
    override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = aliases(keyType)?.first()

    private fun choose(types: Array<out String>?) = IDENTITY.takeIf { types?.contains("EC") == true }
    private fun aliases(type: String?) = arrayOf(IDENTITY).takeIf { type == "EC" }

    companion object {
        private const val IDENTITY = "camwich"
    }
}

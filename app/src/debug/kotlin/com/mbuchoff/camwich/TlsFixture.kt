package com.mbuchoff.camwich

import android.content.Context
import com.mbuchoff.camwich.link.PinnedTls
import com.mbuchoff.camwich.pairing.Identity
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

internal object TlsFixture {
    fun run(context: Context, reject: Boolean): String {
        val a = Identity.open(context)
        FixtureIdentity("Fixture peer").use { b ->
            val host = PinnedTls(a.key, b.phone.key)
            val guest = PinnedTls(b.key, a.phone.key)
            if (!reject) {
                val protocol = requireNotNull(exchange(host, guest))
                return "ok: $protocol mutual authentication"
            }
            val wrongHost = PinnedTls(a.key, a.phone.key)
            val wrongGuest = PinnedTls(b.key, b.phone.key)
            check(exchange(wrongHost, guest) == null) { "The host accepted a foreign identity" }
            check(exchange(host, wrongGuest) == null) { "The guest accepted a foreign identity" }
            check(exchange(host, guest, oldClient = true) == null) { "The host accepted TLS 1.2" }
            return "ok: foreign identities and TLS 1.2 refused"
        }
    }

    private fun exchange(host: PinnedTls, guest: PinnedTls, oldClient: Boolean = false): String? {
        val loopback = InetAddress.getLoopbackAddress()
        host.listen(loopback, 0).use { server ->
            server.soTimeout = 3_000
            val accepted = FutureTask {
                (server.accept() as SSLSocket).use { connection ->
                    connection.soTimeout = 3_000
                    connection.startHandshake()
                    check(connection.inputStream.read() == 42)
                    connection.outputStream.write(29)
                    connection.session.protocol
                }
            }
            val serverThread = Thread(accepted, "Camwich TLS fixture").apply { start() }
            return try {
                Socket().use { raw ->
                    guest.connect(raw, loopback, server.localPort).use { connection ->
                        if (oldClient) connection.enabledProtocols = arrayOf("TLSv1.2")
                        connection.soTimeout = 3_000
                        connection.startHandshake()
                        connection.outputStream.write(42)
                        check(connection.inputStream.read() == 29)
                        check(connection.session.protocol == accepted.get(3, TimeUnit.SECONDS))
                        connection.session.protocol
                    }
                }
            } catch (error: java.io.IOException) {
                if (error is javax.net.ssl.SSLException) null else throw error
            } finally {
                serverThread.join(3_500)
            }
        }
    }
}

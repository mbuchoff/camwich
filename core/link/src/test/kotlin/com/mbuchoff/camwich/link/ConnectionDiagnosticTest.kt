package com.mbuchoff.camwich.link

import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.assertEquals

class ConnectionDiagnosticTest {
    @Test
    fun `TLS handshake, Hello, and packet diagnostic formatting returns only the stage and exception class`() {
        for ((stage, error) in listOf(
            ConnectionStage.HANDSHAKE to SSLHandshakeException("Inert handshake details"),
            ConnectionStage.HELLO to IOException("Inert Hello details"),
            ConnectionStage.PACKET to SocketTimeoutException("Inert packet details")
        )) {
            assertEquals("Direct connection ended stage=${stage.name.lowercase()} type=${error.javaClass.simpleName}",
                redactedConnectionFailure(stage, error))
        }
    }
}

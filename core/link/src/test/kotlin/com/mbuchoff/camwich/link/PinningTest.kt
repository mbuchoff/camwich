package com.mbuchoff.camwich.link

import com.mbuchoff.camwich.pairing.Identity
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.Date
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PinningTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `a matching pinned key is accepted in both directions when its certificate has expired or is not yet valid`() {
        val file = File(temp.root, "fixture.p12")
        keytool("-genkeypair", "-alias", "pinned", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=Old device", "-startdate", "2000/01/01 00:00:00", "-validity", "1", "-keystore", file.path)
        val expired = certificate(file, "pinned")
        keytool("-selfcert", "-alias", "pinned", "-dname", "CN=New device", "-startdate", "2099/01/01 00:00:00",
            "-validity", "1", "-keystore", file.path)
        val future = certificate(file, "pinned")
        val reference = Date.from(Instant.parse("2040-01-01T00:00:00Z"))
        assertFailsWith<CertificateExpiredException> { expired.checkValidity(reference) }
        assertFailsWith<CertificateNotYetValidException> { future.checkValidity(reference) }
        val pin = PinnedCertificate(Identity.fingerprint(expired.publicKey))
        for (fixture in arrayOf(expired, future)) {
            pin.checkClientTrusted(arrayOf(fixture), "EC")
            pin.checkServerTrusted(arrayOf(fixture), "EC")
        }
    }

    @Test
    fun `the pin check rejects a peer that presents no certificate in either role`() {
        val pin = PinnedCertificate("A".repeat(43))
        assertFailsWith<CertificateException> { pin.checkClientTrusted(emptyArray(), "EC") }
        assertFailsWith<CertificateException> { pin.checkServerTrusted(null, "EC") }
    }

    private fun certificate(file: File, alias: String): X509Certificate {
        val store = KeyStore.getInstance("PKCS12")
        file.inputStream().use { store.load(it, FIXTURE_PASSWORD.toCharArray()) }
        return store.getCertificate(alias) as X509Certificate
    }

    private fun keytool(vararg args: String) {
        val executable = File(System.getProperty("java.home"), "bin/keytool")
        val process = ProcessBuilder(listOf(executable.path, *args, "-storetype", "PKCS12",
            "-storepass", FIXTURE_PASSWORD, "-keypass", FIXTURE_PASSWORD, "-noprompt"))
            .redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, process.waitFor(), output)
    }

    companion object {
        private const val FIXTURE_PASSWORD = "CamwichFixture"
    }
}

package com.phonemic.handy

import com.phonemic.handy.pairing.Identity
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate

/** What the shared tests need from the machine they run on. This one is a PC. */
object TestPlatform {
    /** `host:port` of Handy's test server, see `.github/workflows/tests.yml`. */
    val handyServer: String? = System.getenv("HANDY_TEST_SERVER")

    fun newIdentity(): Identity {
        val file = File.createTempFile("phone", ".p12").apply { delete() }
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val process = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "phone", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=Phone Mic for Handy", "-validity", "3650",
            "-keystore", file.path, "-storetype", "PKCS12", "-storepass", PASSWORD
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { output }
        val store = KeyStore.getInstance("PKCS12")
        file.inputStream().use { store.load(it, PASSWORD.toCharArray()) }
        file.delete()
        return Identity(
            store.getKey("phone", PASSWORD.toCharArray()) as PrivateKey,
            store.getCertificate("phone") as X509Certificate
        )
    }

    private const val PASSWORD = "only for this test"
}

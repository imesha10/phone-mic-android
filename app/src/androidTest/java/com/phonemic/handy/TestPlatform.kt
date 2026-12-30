package com.phonemic.handy

import androidx.test.platform.app.InstrumentationRegistry
import com.phonemic.handy.pairing.Identity
import com.phonemic.handy.pairing.PhoneIdentity
import java.security.KeyStore

/** What the shared tests need from the machine they run on. This one is a phone. */
object TestPlatform {
    /** `host:port` of Handy's test server, see `.github/workflows/tests.yml`. */
    val handyServer: String? = InstrumentationRegistry.getArguments().getString("handyTestServer")

    /** A real key from the Android Keystore. Replaces the one from the last call. */
    fun newIdentity(): Identity {
        KeyStore.getInstance("AndroidKeyStore").run {
            load(null)
            deleteEntry("handy_phone_mic")
        }
        return PhoneIdentity.load()
    }
}

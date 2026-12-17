package com.lume.app.data.update

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.charset.StandardCharsets

/** Exercises the pinned RSA verifier on Android's runtime, not only on the host JVM. */
@RunWith(AndroidJUnit4::class)
class SignedMetadataVerifierAndroidTest {
    @Test
    fun verifiesExactHostsPayloadAndRejectsOneByteTamper() {
        val context = InstrumentationRegistry.getInstrumentation().context
        val payload = context.assets.open("update/hosts.json").use { it.readBytes() }
        val signature = context.assets.open("update/hosts.json.sig").bufferedReader(StandardCharsets.UTF_8).use { it.readText() }

        assertTrue("committed hosts metadata must verify against the app-pinned release key", SignedMetadataVerifier.verify(payload, signature))
        val tampered = payload.clone()
        tampered[0] = (tampered[0].toInt() xor 1).toByte()
        assertFalse("changing even one signed payload byte must invalidate the signature", SignedMetadataVerifier.verify(tampered, signature))
        println("UPDATE_SECURITY_ANDROID_OK algorithm=SHA256withRSA payload_bytes=${payload.size} tamper=rejected")
    }
}

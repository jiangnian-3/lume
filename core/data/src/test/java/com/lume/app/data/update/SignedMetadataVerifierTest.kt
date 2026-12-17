package com.lume.app.data.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.EdECPublicKey
import java.util.Base64

class SignedMetadataVerifierTest {
    @Test
    fun verifiesExactDetachedBytesAndRejectsMutation() {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val bytes = "{\"schemaVersion\":1,\"versionCode\":99}".toByteArray()
        val signature = Signature.getInstance("Ed25519").run { initSign(pair.private); update(bytes); sign() }
        val publicKey = rawPublicKey(pair.public as EdECPublicKey)
        val envelope = SignedMetadataVerifier.envelope("test-key", signature)
        val keys = mapOf("test-key" to publicKey)

        assertTrue(SignedMetadataVerifier.verify(bytes, envelope, keys))
        assertFalse(SignedMetadataVerifier.verify(bytes + byteArrayOf(0x20), envelope, keys))
        assertFalse(SignedMetadataVerifier.verify(bytes, "not-json", keys))
        assertFalse(SignedMetadataVerifier.verify(bytes, SignedMetadataVerifier.envelope("unknown-key", signature), keys))
        assertFalse(SignedMetadataVerifier.verify(bytes, "{\"keyId\":\"test-key\",\"signature\":\"${Base64.getEncoder().encodeToString(signature)}\",\"extra\":true}", keys))
    }

    @Test
    fun currentPinIsAnEd25519KeyWithExpectedFingerprint() {
        assertEquals("Ed25519", SignedMetadataVerifier.pinnedKeyAlgorithm())
        assertEquals("ae8632eb722f5a4a2883ce016a754f80a12d604421d78034b9b365fcd6b38bab", SignedMetadataVerifier.pinnedKeySha256())
    }

    private fun rawPublicKey(key: EdECPublicKey): ByteArray {
        // Tink Ed25519Verify expects RFC 8032's raw 32-byte public key, not the X.509 wrapper.
        val encoded = key.encoded
        return encoded.copyOfRange(encoded.size - 32, encoded.size)
    }
}

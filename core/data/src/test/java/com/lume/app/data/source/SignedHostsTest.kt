package com.lume.app.data.source

import com.lume.app.data.update.SignedMetadataVerifier
import com.lume.app.domain.HostOverrides
import com.lume.app.domain.HostsFile
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.EdECPublicKey
import java.util.Base64

class SignedHostsTest {
    @Test
    fun acceptsValidFreshSignedHostDocument() {
        val payload = document(configVersion = 3, issuedAt = NOW - 60, expiresAt = NOW + 600)
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val envelope = sign(payload, pair.private)
        val parsed = verifyHostsPayload(payload, envelope, NOW, verifier(pair.public as EdECPublicKey))

        assertNotNull(parsed)
        assertEquals(3L, parsed!!.configVersion)
        assertEquals("https://api.example.org", HostOverrides.sanitize(parsed).sources.getValue("example").apiBase)
    }

    @Test
    fun rejectsTamperedExpiredFutureAndMalformedDocuments() {
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val verify = verifier(pair.public as EdECPublicKey)
        val fresh = document(configVersion = 2, issuedAt = NOW - 1, expiresAt = NOW + 1)
        val signed = sign(fresh, pair.private)
        assertNull(verifyHostsPayload(fresh + byteArrayOf(0x20), signed, NOW, verify))
        assertNull(verifyHostsPayload(fresh, signed, NOW + 2, verify))
        val future = document(configVersion = 1, issuedAt = NOW + 601, expiresAt = NOW + 900)
        assertNull(verifyHostsPayload(future, sign(future, pair.private), NOW, verify))
        val malformed = "{}".toByteArray()
        assertNull(verifyHostsPayload(malformed, sign(malformed, pair.private), NOW, verify))
        assertNull(verifyHostsPayload(fresh, SignedMetadataVerifier.envelope("unknown-key", ByteArray(64)), NOW, verify))
    }

    @Test
    fun atomicCacheWriteReplacesOneCompleteFileAndClearsStalePart() {
        val directory = Files.createTempDirectory("signed-hosts-test-").toFile()
        try {
            val target = File(directory, "hosts.signed-cache.json")
            val part = File(directory, "hosts.signed-cache.json.part")
            target.writeText("previous-good-cache")
            part.writeText("interrupted-partial-cache")

            assertTrue(atomicReplaceFile(target, "complete-new-cache".toByteArray()))
            assertEquals("complete-new-cache", target.readText())
            assertFalse(part.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun expiredSignedHostOverridesStopApplyingWithoutResettingRollbackState() {
        val fresh = HostsFile(configVersion = 3, issuedAt = NOW - 60, expiresAt = NOW + 60)
        assertEquals(3L, freshHostsOrEmpty(fresh, NOW).configVersion)
        assertEquals(0L, freshHostsOrEmpty(fresh, NOW + 60).configVersion)
        assertFalse(isHostsVersionAcceptable(2, "old", 3, "latest"))
    }

    @Test
    fun rejectsRollbackAndDifferentContentsAtSameVersion() {
        assertTrue(isHostsVersionAcceptable(8, "aaa", 7, "bbb"))
        assertFalse(isHostsVersionAcceptable(6, "aaa", 7, "bbb"))
        assertTrue(isHostsVersionAcceptable(7, "bbb", 7, "bbb"))
        assertFalse(isHostsVersionAcceptable(7, "aaa", 7, "bbb"))
        assertTrue(isHostsVersionAcceptable(7, "aaa", 7, ""))
    }

    private fun verifier(publicKey: EdECPublicKey): (ByteArray, String) -> Boolean = { bytes, envelope ->
        SignedMetadataVerifier.verify(bytes, envelope, mapOf(TEST_KEY_ID to rawPublicKey(publicKey)))
    }

    private fun sign(bytes: ByteArray, privateKey: java.security.PrivateKey): String {
        val signature = Signature.getInstance("Ed25519").run { initSign(privateKey); update(bytes); sign() }
        return SignedMetadataVerifier.envelope(TEST_KEY_ID, signature)
    }

    private fun rawPublicKey(key: EdECPublicKey): ByteArray {
        val encoded = key.encoded
        return encoded.copyOfRange(encoded.size - 32, encoded.size)
    }

    private fun document(configVersion: Long, issuedAt: Long, expiresAt: Long): ByteArray = Json {
        encodeDefaults = true
        prettyPrint = false
    }.encodeToString(
        HostsFile(
            schemaVersion = 1,
            configVersion = configVersion,
            issuedAt = issuedAt,
            expiresAt = expiresAt,
            sources = mapOf("example" to com.lume.app.domain.HostEntry(apiBase = "https://api.example.org")),
        ),
    ).toByteArray(Charsets.UTF_8)

    private companion object {
        const val TEST_KEY_ID = "test-key"
        const val NOW = 1_797_500_000L
    }
}

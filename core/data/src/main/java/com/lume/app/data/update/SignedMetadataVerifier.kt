package com.lume.app.data.update

import com.google.crypto.tink.subtle.Ed25519Verify
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.security.MessageDigest
import java.util.Base64

/** Verifies exact detached metadata bytes using pinned Ed25519 keys and an explicit key id. */
object SignedMetadataVerifier {
    const val CURRENT_KEY_ID = "lume-metadata-2026-12-18"
    private const val MAX_ENVELOPE_CHARS = 4096
    private const val MAX_PAYLOAD_BYTES = 1024 * 1024
    private const val ED25519_PUBLIC_KEY_BYTES = 32
    private const val ED25519_SIGNATURE_BYTES = 64
    private val json = Json { ignoreUnknownKeys = false; isLenient = false }

    /** Raw 32-byte Ed25519 public key, separate from the APK installation certificate. */
    private const val CURRENT_PUBLIC_KEY = "ytgkS1EaMa1Q9W2yFeZRTRdOPzZLgs9uckcsUZ5ih3U="
    private val trustedKeys: Map<String, ByteArray> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        mapOf(CURRENT_KEY_ID to Base64.getDecoder().decode(CURRENT_PUBLIC_KEY))
    }

    @Serializable
    private data class SignatureEnvelope(val keyId: String, val signature: String)

    internal fun pinnedKeyAlgorithm(): String = "Ed25519"

    internal fun pinnedKeySha256(): String = MessageDigest.getInstance("SHA-256")
        .digest(trustedKeys.getValue(CURRENT_KEY_ID))
        .joinToString("") { "%02x".format(it) }

    fun verify(payload: ByteArray, envelopeText: String): Boolean = verify(payload, envelopeText, trustedKeys)

    /** Test seam for verifying key-id selection and tamper handling with ephemeral test keys. */
    internal fun verify(payload: ByteArray, envelopeText: String, keys: Map<String, ByteArray>): Boolean {
        if (payload.isEmpty() || payload.size > MAX_PAYLOAD_BYTES || envelopeText.length > MAX_ENVELOPE_CHARS) return false
        return try {
            val root = json.parseToJsonElement(envelopeText) as? JsonObject ?: return false
            if (root.keys != setOf("keyId", "signature")) return false
            val envelope = json.decodeFromJsonElement(SignatureEnvelope.serializer(), root)
            if (!envelope.keyId.matches(Regex("[a-z0-9][a-z0-9._-]{0,63}"))) return false
            val publicKey = keys[envelope.keyId] ?: return false
            if (publicKey.size != ED25519_PUBLIC_KEY_BYTES) return false
            val signature = Base64.getDecoder().decode(envelope.signature)
            if (signature.size != ED25519_SIGNATURE_BYTES) return false
            Ed25519Verify(publicKey).verify(signature, payload)
            true
        } catch (_: Exception) {
            false
        }
    }

    internal fun envelope(keyId: String, signature: ByteArray): String =
        json.encodeToString(SignatureEnvelope.serializer(), SignatureEnvelope(keyId, Base64.getEncoder().encodeToString(signature)))
}

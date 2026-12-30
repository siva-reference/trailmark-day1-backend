package com.example.trailmark.entitlements.account

import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Derives the obfuscated account and profile IDs that the app sends with a purchase.
 * Runs on the backend, which holds [key]; the app receives the result and never the key.
 *
 * Output: "<keyVersion>.<base64url HMAC-SHA256>", e.g. "k1." + 43 characters = 46,
 * inside Play's 64-character limit, with no characters that could form an email.
 */
class ObfuscatedIds(private val keyVersion: String, key: ByteArray) {
    private val keySpec = SecretKeySpec(key, ALGORITHM)

    init {
        require(key.size >= 32) { "Use at least a 256-bit key" }
        require(VERSION.matches(keyVersion)) {
            "Key version must be 1..8 letters or digits" }
    }

    fun accountId(internalUserId: String): String = derive("account:$internalUserId")

    fun profileId(internalUserId: String, profileId: String): String =
        derive("profile:$internalUserId:$profileId")

    /**
     * True if [obfuscated] was derived from [internalUserId] with this key
     * (Chapter 11's check).
     */
    fun matchesAccount(obfuscated: String?, internalUserId: String): Boolean =
        obfuscated != null && java.security.MessageDigest.isEqual(
            obfuscated.toByteArray(Charsets.US_ASCII),
            accountId(internalUserId).toByteArray(Charsets.US_ASCII),
        )

    private fun derive(input: String): String {
        // Mac isn't thread-safe: one per call
        val mac = Mac.getInstance(ALGORITHM).apply { init(keySpec) }
        val digest = mac.doFinal(input.toByteArray(Charsets.UTF_8))
        return keyVersion + "." + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(digest)
    }

    private companion object {
        const val ALGORITHM = "HmacSHA256"
        val VERSION = Regex("^[A-Za-z0-9]{1,8}$")
    }
}

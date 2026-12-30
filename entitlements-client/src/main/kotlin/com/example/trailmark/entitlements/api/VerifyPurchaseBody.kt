package com.example.trailmark.entitlements.api

import com.example.trailmark.entitlements.cache.EntitlementSnapshot
import kotlinx.serialization.Serializable

/**
 * The wire contract of POST /v1/purchases/verify, shared by the app and the backend
 * (Chapter 11). Plain strings, not :billing enums: the backend doesn't depend on
 * :billing.
 */
@Serializable
data class VerifyPurchaseBody(
    val purchaseToken: String,
    val productIds: List<String>,
    /** "subs" or "inapp", Play's product type names. */
    val productType: String,
    val obfuscatedAccountId: String? = null,
    val obfuscatedProfileId: String? = null,
    val purchaseTimeMillis: Long,
    val appVersion: String,
)

@Serializable
data class VerifyPurchaseResponse(
    val status: VerifyStatus,
    /** Set when [status] is REJECTED; unknown values are tolerated. */
    val rejection: String? = null,
    /** Set when [status] is VERIFIED. */
    val entitlements: EntitlementSnapshot? = null,
)

@Serializable
enum class VerifyStatus { VERIFIED, PENDING, REJECTED }

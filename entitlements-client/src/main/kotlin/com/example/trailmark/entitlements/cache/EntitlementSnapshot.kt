package com.example.trailmark.entitlements.cache

import com.example.trailmark.entitlements.EntitlementKind
import kotlinx.serialization.Serializable

/**
 * What the backend says this user may access, as of [serverTimeMillis]. The verify
 * endpoint returns one, and so does GET /v1/entitlements. Chapter 13 adds a
 * signature over it; until then the device trusts it because it came over TLS
 * from our own server, and only as far as [OfflinePolicy] allows.
 */
@Serializable
data class EntitlementSnapshot(
    val grants: List<Grant>,
    /** Spendable map credits. Shown on the device; spending is decided by the server. */
    val creditBalance: Long = 0,
    /** The server's clock when it built this snapshot, epoch millis UTC. */
    val serverTimeMillis: Long,
) {
    @Serializable
    data class Grant(
        /**
         * An [EntitlementKind] name. A String, not the enum, so that a kind added on
         * the server (Chapter 2's map) makes an older app skip one grant, not the whole
         * snapshot.
         */
        val kind: String,
        /** End of paid access, grace period included. Null for a lifetime unlock. */
        val validUntilMillis: Long? = null,
        /** True while the subscription is set to renew at [validUntilMillis]. */
        val willRenew: Boolean = false,
    ) {
        val entitlementKind: EntitlementKind? get() = EntitlementKind.entries.firstOrNull {
            it.name == kind }
    }
}

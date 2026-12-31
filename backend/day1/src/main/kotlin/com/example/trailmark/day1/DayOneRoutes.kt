package com.example.trailmark.day1

import com.example.trailmark.entitlements.account.ObfuscatedIds
import com.example.trailmark.entitlements.api.VerifyPurchaseBody
import com.example.trailmark.entitlements.api.VerifyPurchaseResponse
import com.example.trailmark.entitlements.api.VerifyStatus
import com.example.trailmark.entitlements.cache.EntitlementSnapshot
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.LoggerFactory

/**
 * Chapter 2's mapping, as code: Day 1 has one catalog and no versions. Unknown products
 * are refused with a 503 and an error log, never granted nothing.
 */
object DayOneCatalog {
    val grants = mapOf(
        "trailmark_pro" to listOf("PRO", "AD_FREE"),
        "trailmark_lifetime" to listOf("LIFETIME", "AD_FREE"),
    )
    val creditsPerUnit = mapOf("trailmark_credits_10" to 10L)

    /**
     * Which of them are subscriptions, so that one Play returns without an expiryTime
     * can't pass for a one-time unlock and grant Pro for life.
     */
    private val subscriptions = setOf("trailmark_pro")

    fun knows(productId: String): Boolean = productId in grants || productId in creditsPerUnit

    /**
     * Chapter 7's Table 7.3, cut down to what Day 1 can tell from four fields: access
     * runs to expiryTime while Play says ACTIVE, IN_GRACE_PERIOD or CANCELED, plus a
     * day for a renewal whose outcome Play hasn't reported yet. The other states Day 1
     * knows grant nothing. A state it doesn't know is an error: the caller tries again,
     * and nobody loses access over an answer we couldn't read.
     */
    fun grantsFor(productId: String, p: PlayPurchase): List<Grant> {
        val kinds = grants[productId].orEmpty()
        if (productId !in subscriptions) {
            // A state we can't read is a failure, never a grant.
            check(p.state == "PURCHASED") { "$productId is ${p.state}, not PURCHASED" }
            credits(productId, p)?.let {
                return listOf(Grant("CREDITS", validUntil = null, credits = it)) }
            return kinds.map { Grant(it, null) } // a one-time unlock: no end
        }
        // A subscription always has an end. If Play sent none, fail and change nothing.
        fun end(): Instant = checkNotNull(p.expiresAt) {
            "$productId is ${p.state} with no expiryTime" }
        val until = when (p.state) {
            "ACTIVE" -> if (p.autoRenewing == true) end() + Duration.ofDays(1) else end()
            "IN_GRACE_PERIOD", "CANCELED" -> end()
            "ON_HOLD", "PAUSED", "EXPIRED", "PENDING", "PENDING_PURCHASE_CANCELED" ->
                Instant.EPOCH // no access
            else -> error("unknown subscription state ${p.state} on $productId")
        }
        return kinds.map {
            Grant(it, until, willRenew = p.state == "ACTIVE" && p.autoRenewing == true) }
    }

    /** Null for anything that isn't a credit pack. */
    private fun credits(productId: String, p: PlayPurchase): Long? =
        creditsPerUnit[productId]?.let { it * p.quantity }
}

class DayOneVerifier(
    private val play: DayOnePlay,
    private val store: DayOneStore,
    private val tokens: DayOneTokens,
    private val accountIds: ObfuscatedIds,
    private val allowTestPurchases: Boolean,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger("trailmark.verify")

    /** Null means "answer 503": Play, or our own configuration, couldn't decide. */
    suspend fun verify(
        userId: String,
        body: VerifyPurchaseBody,
    ): VerifyPurchaseResponse? {
        val ref = tokens.ref(body.purchaseToken)
        store.remember(userId, accountIds.accountId(userId))
        store.ownerOf(tokens.hash(body.purchaseToken))?.let {
            if (it != userId) return rejected("OWNED_BY_ANOTHER_ACCOUNT", ref) }

        val readAt = store.readStart()
        val answer = play.read(body.productType, body.purchaseToken)
        val p = when (answer.status) {
            200 -> answer.purchase!!
            404, 400 -> return rejected("INVALID_TOKEN", ref)
            410 -> return rejected("NO_LONGER_VALID", ref)
            else -> {
                log.warn("Play answered {} for token {}", answer.status, ref); return null }
        }
        // Play's answer is the truth; the request is only what the app believes.
        // Each product the app names must be on Play's list. Not equality: see section 11.4.
        if (body.productIds.isEmpty() ||
                !p.productIds.containsAll(body.productIds))
            return rejected("PRODUCT_MISMATCH", ref)
        // Trailmark sells no bundles, but one product can span two line items.
        val productId = p.productIds.distinct().singleOrNull()
            ?: run { log.error("expected one product on token {}, Play listed {}", ref,
                p.productIds); return null }
        if (!DayOneCatalog.knows(productId)) {
            log.error("unknown product {} on token {}", productId, ref); return null }
        if (p.testPurchase && !allowTestPurchases)
            return rejected("TEST_PURCHASE_NOT_ALLOWED", ref)
        if (p.obfuscatedAccountId != null &&
                !accountIds.matchesAccount(p.obfuscatedAccountId, userId)) {
            return rejected("OWNED_BY_ANOTHER_ACCOUNT", ref)
        }
        when (p.state) {
            "PENDING" -> return VerifyPurchaseResponse(VerifyStatus.PENDING)
            "EXPIRED", "PENDING_PURCHASE_CANCELED",
                "CANCELLED" -> return rejected("NO_LONGER_VALID", ref)
        }
        // refunded before we saw it
        if (p.quantity == 0) return rejected("NO_LONGER_VALID", ref)

        val recorded = store.record(userId, body.purchaseToken, body.productType, productId,
            p.purchasedAt ?: clock.instant(), p,
                DayOneCatalog.grantsFor(productId, p), readAt)
        if (!recorded) return rejected("OWNED_BY_ANOTHER_ACCOUNT", ref)

        // After the commit, never inside it. Failure is fine: the sweep in PullLoop
        // retries.
        val consume = productId in DayOneCatalog.creditsPerUnit
        if (!(if (consume) p.consumed else p.acknowledged) &&
            play.settle(body.productType, productId, body.purchaseToken, consume)
        ) {
            store.markAcknowledged(tokens.hash(body.purchaseToken))
        }
        return VerifyPurchaseResponse(
            VerifyStatus.VERIFIED, entitlements = store.snapshot(userId, clock.instant()))
    }

    /**
     * The app calls this or verify on every start, so a user's account ID is stored
     * before their first purchase.
     */
    suspend fun entitlements(userId: String): EntitlementSnapshot {
        store.remember(userId, accountIds.accountId(userId))
        return store.snapshot(userId, clock.instant())
    }

    private fun rejected(reason: String, ref: String): VerifyPurchaseResponse {
        log.info("token {} rejected: {}", ref, reason)
        return VerifyPurchaseResponse(VerifyStatus.REJECTED, rejection = reason)
    }
}

/** Play's tokens are far shorter. Anything longer isn't one. */
private const val MAX_TOKEN_LENGTH = 4_096

/** Both routes take the user from the session, never from the request. */
fun Route.dayOneRoutes(verifier: DayOneVerifier) {
    post("/v1/purchases/verify") {
        val userId = call.principal<UserIdPrincipal>()!!.name
        val body = call.receive<VerifyPurchaseBody>()
        if (body.productType !in setOf("subs", "inapp") || body.purchaseToken.isBlank() ||
                body.purchaseToken.length > MAX_TOKEN_LENGTH) {
            call.respond(HttpStatusCode.BadRequest)
            return@post
        }
        val answer = verifier.verify(userId, body)
        if (answer == null) call.respond(HttpStatusCode.ServiceUnavailable)
        else call.respond(answer)
    }
    get("/v1/entitlements") {
        val userId = call.principal<UserIdPrincipal>()!!.name
        call.respond(verifier.entitlements(userId))
    }
}

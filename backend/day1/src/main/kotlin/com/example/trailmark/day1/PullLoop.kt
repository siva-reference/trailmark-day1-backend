package com.example.trailmark.day1

import com.example.trailmark.entitlements.api.VerifyPurchaseBody
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory

/**
 * Real-time developer notifications, Day 1 style: pull from the subscription created in
 * the Cloud Console, re-read Play for the token, write, then acknowledge the message.
 * Nothing is decided from the notification itself, so a duplicate or an out-of-order
 * message just causes one more re-read. Chapter 12 replaces this with the full worker.
 *
 * The same loop runs the acknowledgement sweep: purchases verify didn't manage to
 * acknowledge.
 */
class PullLoop(
    private val http: HttpClient,
    private val tokens: AccessTokens,
    /** projects/<project>/subscriptions/<name> */
    private val subscription: String,
    private val play: DayOnePlay,
    private val store: DayOneStore,
    private val hashing: DayOneTokens,
    private val verifier: DayOneVerifier,
    private val pubsub: String = "https://pubsub.googleapis.com",
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger("trailmark.rtdn")
    private val json = Json { ignoreUnknownKeys = true }
    private var lastSweep = Instant.EPOCH

    /** Sweeps every ten minutes and pulls in between, until the process ends. */
    suspend fun run() {
        while (true) {
            attempt("sweep") {
                if (Duration.between(lastSweep, clock.instant()) >= Duration.ofMinutes(10)) sweep()
            }
            attempt("pull") {
                val pulled = try {
                    pullOnce()
                } catch (e: HttpRequestTimeoutException) {
                    0 // Pub/Sub holds a pull open while there is nothing to deliver
                }
                if (pulled == 0) delay(1_000)
            }
        }
    }

    /** One failure is logged and waited out. It never stops the loop. */
    private suspend fun attempt(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("{} failed; trying again in five seconds", what, e)
            delay(5_000)
        }
    }

    /** One pull of up to ten messages. Returns how many arrived. */
    suspend fun pullOnce(): Int {
        val response = http.post("$pubsub/v1/$subscription:pull") {
            bearerAuth(tokens.token()); contentType(ContentType.Application.Json);
                setBody("""{"maxMessages":10}""")
        }
        // A 403 or a 404 has no receivedMessages either. Without this check, a missing
        // IAM role would look like a quiet subscription.
        check(response.status.value == 200) {
            "Pub/Sub answered ${response.status.value} to pull" }
        val received = json.parseToJsonElement(response.bodyAsText())
            .jsonObject["receivedMessages"]?.jsonArray.orEmpty()
        val done = mutableListOf<String>()
        for (item in received.map { it.jsonObject }) {
            val message = item["message"]!!.jsonObject
            val data = message["data"]?.jsonPrimitive?.content ?: ""
            try {
                val notification = json.parseToJsonElement(
                    String(Base64.getDecoder().decode(data))).jsonObject
                // False means "too early to decide": Pub/Sub will deliver it again.
                if (handle(notification, isRecent(message)))
                    done += item["ackId"]!!.jsonPrimitive.content
            } catch (e: Exception) {
                // Not acknowledged: Pub/Sub redelivers it after the subscription's ack
                // deadline.
                log.warn("notification {} failed; it will be redelivered",
                    message["messageId"]?.jsonPrimitive?.content, e)
            }
        }
        if (done.isNotEmpty()) {
            http.post("$pubsub/v1/$subscription:acknowledge") {
                bearerAuth(tokens.token()); contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("ackIds", buildJsonArray { done.forEach {
                    add(JsonPrimitive(it)) } }) }.toString())
            }
        }
        return received.size
    }

    /** Published so recently that a verify which began before it may still be running. */
    private fun isRecent(message: JsonObject): Boolean {
        val at = message["publishTime"]?.jsonPrimitive?.content ?: return false
        return Duration.between(Instant.parse(at), clock.instant()) < Duration.ofMinutes(10)
    }

    /** True when the message is dealt with, false to have it delivered again. */
    private suspend fun handle(n: JsonObject, recent: Boolean): Boolean {
        fun token(key: String) = n[key]?.jsonObject?.get("purchaseToken")
            ?.jsonPrimitive?.content
        // Nobody has verified this token. A first verify may be running, holding what Play
        // said before this message, and there is no row to correct yet. Leave the message
        // with Pub/Sub until that verify has stored its answer.
        val purchaseToken = listOf("voidedPurchaseNotification", "subscriptionNotification",
            "oneTimeProductNotification").firstNotNullOfOrNull { key -> token(key) }
        if (purchaseToken != null && recent &&
                store.find(hashing.hash(purchaseToken)) == null) return false

        when {
            "voidedPurchaseNotification" in n ->
                voided(n["voidedPurchaseNotification"]!!.jsonObject)
            "subscriptionNotification" in n ->
                token("subscriptionNotification")?.let { reread(it, "subs") }
            "oneTimeProductNotification" in n ->
                token("oneTimeProductNotification")?.let { reread(it, "inapp") }
            "testNotification" in n ->
                log.info("test notification received: the topic and subscription work")
            // acknowledged; nothing to do
            else -> log.warn("notification of a kind this build doesn't know: {}", n.keys)
        }
        return true
    }

    /**
     * Money went back, which is not the same as access ending. Play can refund one
     * period of a subscription and leave it running, and it can refund two credit packs
     * out of three. So only a one-time purchase refunded in full is revoked here. For
     * everything else, Play's current answer decides what is left.
     */
    private suspend fun voided(v: JsonObject) {
        fun field(key: String) = v[key]?.jsonPrimitive?.content
        val token = field("purchaseToken") ?: return
        val oneTime = field("productType") == "2"
        val inFull = field("refundType") == "1"
        if (oneTime && inFull) store.revoke(hashing.hash(token), clock.instant())
            else reread(token)
    }

    /**
     * [claimAs] is the product type to claim an unknown token as. A voided purchase
     * passes none: there is nothing to claim.
     */
    private suspend fun reread(token: String, claimAs: String? = null) {
        val known = store.find(hashing.hash(token))
        if (known == null) {
            if (claimAs != null) claim(claimAs, token)
            return
        }
        val readAt = store.readStart()
        val answer = play.read(known.productType, token)
        when (answer.status) {
            200 -> {
                val p = answer.purchase!!
                // a one-time purchase reversed, or with no units left
                if (p.state == "CANCELLED" || p.quantity == 0)
                    store.revoke(known.tokenHash, clock.instant())
                else store.refresh(
                    known, p, DayOneCatalog.grantsFor(known.productId, p), readAt)
            }
            404, 410 -> log.info("Play no longer knows token {}", hashing.ref(token))
            else -> error("Play answered ${answer.status}") // retried by redelivery
        }
    }

    /**
     * A token the app never sent: a cash payment that completed while the app was
     * closed, say. Play's answer names the buyer by the account ID the app set, so
     * verify can run for that user without the app.
     */
    private suspend fun claim(productType: String, token: String) {
        val answer = play.read(productType, token)
        if (answer.status in setOf(400, 404, 410)) return
        val p = answer.purchase ?: error("Play answered ${answer.status}")
        val userId = p.obfuscatedAccountId?.let { store.userFor(it) }
        if (userId == null) {
            log.warn("no user for token {}: it waits for the app", hashing.ref(token))
            return
        }
        // The checks, writes and acknowledgement of a call from the app. Null means
        // verify couldn't decide: fail, and Pub/Sub delivers the message again.
        val body = VerifyPurchaseBody(token, p.productIds.distinct(), productType,
            purchaseTimeMillis = 0, appVersion = "rtdn")
        checkNotNull(verifier.verify(userId, body)) { "verify couldn't decide" }
    }

    /**
     * Acknowledge what verify couldn't. Run every ten minutes; Play's
     * deadline is three days.
     */
    suspend fun sweep() {
        lastSweep = clock.instant()
        for (known in store.unacknowledged(limit = 50)) {
            val answer = play.read(known.productType, known.token)
            val p = answer.purchase ?: continue
            val consume = known.productId in DayOneCatalog.creditsPerUnit
            val settled = (if (consume) p.consumed else p.acknowledged) ||
                play.settle(known.productType, known.productId, known.token, consume)
            if (settled) store.markAcknowledged(known.tokenHash)
            else log.warn("token {} still unacknowledged after {}",
                hashing.ref(known.token), Duration.ofMinutes(10))
        }
    }
}

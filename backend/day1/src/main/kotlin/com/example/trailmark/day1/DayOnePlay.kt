package com.example.trailmark.day1

import com.google.auth.oauth2.GoogleCredentials
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory

/**
 * What Day 1 needs from a Play answer. The full mappers are Chapter 7's and
 * section 11.4's.
 */
data class PlayPurchase(
    val productIds: List<String>,
    /** subscriptionState without its prefix, or productsv2's purchaseState. */
    val state: String,
    val expiresAt: Instant?,
    val autoRenewing: Boolean?,
    val acknowledged: Boolean,
    val consumed: Boolean,
    /** Units paid for and not refunded. Zero means the whole purchase was refunded. */
    val quantity: Int,
    val obfuscatedAccountId: String?,
    val testPurchase: Boolean,
    val purchasedAt: Instant?,
)

/** The HTTP status and the body: Day 1 decides with a `when` on the status. */
data class PlayAnswer(val status: Int, val purchase: PlayPurchase?)

/** An OAuth access token for Google's APIs. Tests pass a constant. */
fun interface AccessTokens {
    suspend fun token(): String
}

/**
 * Application Default Credentials: the attached service account, no key file,
 * wherever you can.
 */
class GoogleTokens(scopes: List<String>) : AccessTokens {
    private val credentials = GoogleCredentials.getApplicationDefault().createScoped(scopes)
    override suspend fun token(): String = withContext(Dispatchers.IO) {
        synchronized(credentials) {
            credentials.refreshIfExpired(); credentials.accessToken.tokenValue }
    }
}

/** Five Publisher API calls: two reads, three writes. */
class DayOnePlay(private val http: HttpClient, private val tokens: AccessTokens,
        private val packageName: String) {
    private val log = LoggerFactory.getLogger("trailmark.play")
    private val base = "https://androidpublisher.googleapis.com/androidpublisher/v3/" +
        "applications/$packageName/purchases"
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun read(productType: String, token: String): PlayAnswer {
        val kind = if (productType == "subs") "subscriptionsv2" else "productsv2"
        val response = send { http.get("$base/$kind/tokens/${token.encodeURLPathPart()}") {
                bearerAuth(tokens.token()) } }
            ?: return PlayAnswer(0, null)
        if (response.status.value != 200) return PlayAnswer(response.status.value, null)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        return PlayAnswer(
            200, if (productType == "subs") subscription(body) else product(body))
    }

    /**
     * Acknowledge (or consume, for a consumable), retried three times. False
     * means "the sweep tries later".
     */
    suspend fun settle(
        productType: String,
        productId: String,
        token: String,
        consume: Boolean,
    ): Boolean {
        val path = when {
            productType == "subs" ->
                "subscriptions/${productId.encodeURLPathPart()}/tokens/" +
                "${token.encodeURLPathPart()}:acknowledge"
            consume -> "products/${productId.encodeURLPathPart()}/tokens/" +
                "${token.encodeURLPathPart()}:consume"
            else -> "products/${productId.encodeURLPathPart()}/tokens/" +
                "${token.encodeURLPathPart()}:acknowledge"
        }
        repeat(3) { attempt ->
            val response = send {
                http.post("$base/$path") { bearerAuth(tokens.token());
                    contentType(ContentType.Application.Json); setBody("{}") }
            }
            when (val status = response?.status?.value) {
                in 200..299 -> return true
                // Our problem, not the purchase's: credentials or Play Console
                // permissions. Retrying won't help; somebody has to fix it.
                401, 403 -> {
                    log.error("Play refused our credentials or permissions ({}) on {}",
                        status, productId)
                    return false
                }
                // Over quota: more calls now make it worse. The sweep tries later.
                429 -> {
                    log.warn("Play quota exceeded while settling {}", productId)
                    return false
                }
                // Any other 4xx is about this call or this purchase (refunded, say):
                // the sweep re-reads it rather than us hammering the same call.
                in 400..499 -> return false
            }
            delay(500L shl attempt)
        }
        return false
    }

    /** Null when no answer arrived: a timeout, a dropped connection, no credentials. */
    private suspend fun send(call: suspend () -> HttpResponse): HttpResponse? = try {
        call()
    } catch (e: IOException) {
        log.warn("no answer from Play: {}", e.toString())
        null
    }

    /** purchases.subscriptionsv2.get */
    private fun subscription(body: JsonObject): PlayPurchase {
        val lines = body.objects("lineItems")
        val plans = lines.mapNotNull { it["autoRenewingPlan"] as? JsonObject }
        return PlayPurchase(
            productIds = lines.mapNotNull { it.text("productId") },
            state = body.text("subscriptionState").orEmpty()
                .removePrefix("SUBSCRIPTION_STATE_").ifEmpty { "UNSPECIFIED" },
            // Null if Play sent none. DayOneCatalog refuses to grant on that.
            expiresAt = lines.mapNotNull { it.text("expiryTime") }.map(Instant::parse)
                .maxOrNull(),
            autoRenewing = if (plans.isEmpty()) null
                else plans.any { it.text("autoRenewEnabled") == "true" },
            acknowledged = body.text("acknowledgementState") == ACKNOWLEDGED,
            consumed = false,
            quantity = 1,
            obfuscatedAccountId = (body["externalAccountIdentifiers"] as? JsonObject)
                ?.text("obfuscatedExternalAccountId"),
            testPurchase = body["testPurchase"] is JsonObject,
            purchasedAt = body.text("startTime")?.let(Instant::parse),
        )
    }

    /**
     * purchases.productsv2.getproductpurchasev2. A product's quantity comes from
     * refundableQuantity, which is what is left after partial refunds.
     */
    private fun product(body: JsonObject): PlayPurchase {
        val lines = body.objects("productLineItem")
        val offers = lines.map { it["productOfferDetails"] as? JsonObject }
        return PlayPurchase(
            productIds = lines.mapNotNull { it.text("productId") },
            state = (body["purchaseStateContext"] as? JsonObject)?.text("purchaseState")
                ?: "UNSPECIFIED",
            expiresAt = null,
            autoRenewing = null,
            acknowledged = body.text("acknowledgementState") == ACKNOWLEDGED,
            consumed = offers.isNotEmpty() && offers.all {
                it?.text("consumptionState") == "CONSUMPTION_STATE_CONSUMED" },
            quantity = offers.sumOf {
                (it?.text("refundableQuantity") ?: it?.text("quantity"))?.toInt() ?: 1 },
            obfuscatedAccountId = body.text("obfuscatedExternalAccountId"),
            testPurchase = body["testPurchaseContext"] is JsonObject,
            purchasedAt = body.text("purchaseCompletionTime")?.let(Instant::parse),
        )
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.objects(key: String): List<JsonObject> =
        (this[key] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    private companion object {
        const val ACKNOWLEDGED = "ACKNOWLEDGEMENT_STATE_ACKNOWLEDGED"
    }
}

/**
 * SHA-256 for joins and logs, AES-GCM for the one column that keeps the token
 * (AAD = the hash).
 */
class DayOneTokens(key: ByteArray) {
    private val spec = SecretKeySpec(key.also { require(it.size == 32) }, "AES")
    private val random = SecureRandom()

    fun hash(token: String): ByteArray = MessageDigest.getInstance("SHA-256")
        .digest(token.toByteArray())

    /** Safe to log: eight hex digits of the hash, never the token. */
    fun ref(token: String): String =
        hash(token).take(4).joinToString("") { "%02x".format(it) }

    /** A fresh 96-bit IV, then the ciphertext and its tag. */
    fun seal(token: String): ByteArray {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = cipher(Cipher.ENCRYPT_MODE, iv, hash(token))
        return iv + cipher.doFinal(token.toByteArray())
    }

    /** Throws if the row's hash and ciphertext don't belong together. */
    fun open(sealed: ByteArray, hash: ByteArray): String {
        val cipher = cipher(Cipher.DECRYPT_MODE, sealed.copyOf(IV_BYTES), hash)
        return String(cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES))
    }

    private fun cipher(mode: Int, iv: ByteArray, aad: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, spec, GCMParameterSpec(128, iv))
            updateAAD(aad)
        }

    private companion object { const val IV_BYTES = 12 }
}

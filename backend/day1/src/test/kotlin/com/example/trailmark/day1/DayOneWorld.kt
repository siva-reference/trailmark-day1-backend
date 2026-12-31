package com.example.trailmark.day1

import com.example.trailmark.entitlements.account.ObfuscatedIds
import com.example.trailmark.entitlements.api.VerifyPurchaseBody
import com.example.trailmark.entitlements.api.VerifyPurchaseResponse
import com.example.trailmark.entitlements.cache.EntitlementSnapshot
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import java.time.Instant
import java.util.Base64
import org.flywaydb.core.Flyway
import org.postgresql.ds.PGSimpleDataSource

const val TEST_TOKEN = "day-one-token-0001"
val TEST_IDS = ObfuscatedIds("k1", ByteArray(32) { 3 })

/**
 * A real PostgreSQL: the interesting failures only exist in a database. Set
 * TEST_DATABASE_URL, or start the one in backend/docker-compose.yml. Tests own a schema
 * called day1_test and drop it before each test.
 */
object TestDatabase {
    private const val SCHEMA = "day1_test"
    private val jdbcUrl = System.getenv("TEST_DATABASE_URL")
        ?: "jdbc:postgresql://localhost:5432/trailmark?user=trailmark&password=trailmark-local-only"

    val dataSource = PGSimpleDataSource().apply { setURL(jdbcUrl); currentSchema = SCHEMA }

    fun reset() {
        dataSource.connection.use { c ->
            c.createStatement().use {
                it.execute("DROP SCHEMA IF EXISTS $SCHEMA CASCADE"); it.execute("CREATE SCHEMA $SCHEMA")
            }
        }
        Flyway.configure().dataSource(dataSource).schemas(SCHEMA)
            .locations("classpath:db/day1").load().migrate()
    }
}

/** Plays both Play and Pub/Sub around the test database, for user u1 and one token. */
class World(var playSays: String, allowTestPurchases: Boolean = true) {
    /** Paths of the acknowledge and consume calls that Play accepted. */
    val writes = mutableListOf<String>()
    var acknowledgeStatus = HttpStatusCode.OK
    private val queue = ArrayDeque<String>()
    private var acknowledged = false

    private val http = HttpClient(MockEngine { request ->
        val path = request.url.encodedPath
        when {
            path.endsWith(":pull") -> respond(
                """{"receivedMessages":[${queue.removeFirstOrNull().orEmpty()}]}""")
            path.startsWith("/v1/") && path.endsWith(":acknowledge") -> {
                acknowledged = true
                respond("{}")
            }
            request.method == HttpMethod.Get -> respond(playSays)
            else -> {
                if (acknowledgeStatus == HttpStatusCode.OK) writes += path
                respond("{}", acknowledgeStatus)
            }
        }
    }) { expectSuccess = false }

    private val google = AccessTokens { "test-access-token" }
    private val tokens = DayOneTokens(ByteArray(32) { 7 })
    private val play = DayOnePlay(http, google, "com.example.trailmark")
    val store = DayOneStore(TestDatabase.dataSource, tokens)
    val verifier = DayOneVerifier(play, store, tokens, TEST_IDS, allowTestPurchases)
    val loop = PullLoop(http, google, "projects/test/subscriptions/play-rtdn", play, store, tokens,
        verifier)

    suspend fun verify(productId: String, productType: String): VerifyPurchaseResponse =
        verifier.verify("u1", VerifyPurchaseBody(TEST_TOKEN, listOf(productId), productType,
            purchaseTimeMillis = 0, appVersion = "1.0"))!!

    suspend fun snapshot(): EntitlementSnapshot = store.snapshot("u1", Instant.now())

    /** Delivers a notification published an hour ago and expects it to be acknowledged. */
    suspend fun deliver(notification: String): EntitlementSnapshot {
        check(pull(notification, Instant.now().minusSeconds(3_600))) { "not acknowledged" }
        return snapshot()
    }

    /** Delivers one published just now. Returns whether it was acknowledged. */
    suspend fun offer(notification: String): Boolean = pull(notification, Instant.now())

    private suspend fun pull(notification: String, publishedAt: Instant): Boolean {
        val data = Base64.getEncoder().encodeToString(notification.toByteArray())
        queue += """{"ackId":"ack-1","message":{"messageId":"m-1","data":"$data",
            "publishTime":"$publishedAt"}}"""
        acknowledged = false
        check(loop.pullOnce() == 1)
        return acknowledged
    }
}

/** A purchases.subscriptionsv2.get answer for trailmark_pro. */
fun subscription(
    state: String,
    expiry: String? = "2099-01-01T00:00:00Z",
    account: String? = null,
    test: Boolean = false,
): String = """{
    "subscriptionState": "SUBSCRIPTION_STATE_$state",
    "startTime": "2026-12-20T10:00:00Z",
    "acknowledgementState": "ACKNOWLEDGEMENT_STATE_PENDING",
    ${account?.let { """"externalAccountIdentifiers":{"obfuscatedExternalAccountId":"$it"},""" }.orEmpty()}
    ${if (test) """"testPurchase":{},""" else ""}
    "lineItems": [{
        "productId": "trailmark_pro",
        ${expiry?.let { """"expiryTime":"$it",""" }.orEmpty()}
        "autoRenewingPlan": {"autoRenewEnabled": true}
    }]
}"""

/** A purchases.productsv2 answer: three packs of ten credits, [left] of them not refunded. */
fun credits(left: Int, state: String = "PURCHASED", account: String? = null): String = """{
    ${account?.let { """"obfuscatedExternalAccountId":"$it",""" }.orEmpty()}
    "purchaseStateContext": {"purchaseState": "$state"},
    "purchaseCompletionTime": "2026-12-20T10:00:00Z",
    "acknowledgementState": "ACKNOWLEDGEMENT_STATE_PENDING",
    "productLineItem": [{
        "productId": "trailmark_credits_10",
        "productOfferDetails": {"quantity": 3, "refundableQuantity": $left,
            "consumptionState": "CONSUMPTION_STATE_YET_TO_BE_CONSUMED"}
    }]
}"""

/** productType 1 is a subscription and 2 a one-time product; refundType 1 is full, 2 partial. */
fun voided(productType: Int, refundType: Int): String =
    """{"version":"1.0","voidedPurchaseNotification":{"purchaseToken":"$TEST_TOKEN",
        "orderId":"GPA.TEST","productType":$productType,"refundType":$refundType}}"""

fun subscriptionNotice(type: Int): String =
    """{"version":"1.0","subscriptionNotification":{"version":"1.0","notificationType":$type,
        "purchaseToken":"$TEST_TOKEN"}}"""

/** Type 1 is ONE_TIME_PRODUCT_PURCHASED. */
fun oneTimeNotice(type: Int): String =
    """{"version":"1.0","oneTimeProductNotification":{"version":"1.0","notificationType":$type,
        "purchaseToken":"$TEST_TOKEN","sku":"trailmark_credits_10"}}"""

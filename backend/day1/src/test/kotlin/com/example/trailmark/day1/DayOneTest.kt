package com.example.trailmark.day1

import com.example.trailmark.entitlements.api.VerifyPurchaseBody
import com.example.trailmark.entitlements.api.VerifyPurchaseResponse
import com.example.trailmark.entitlements.api.VerifyStatus
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.bearer
import io.ktor.server.testing.testApplication
import java.time.Instant
import javax.crypto.AEADBadTagException
import kotlinx.serialization.json.Json

class DayOneTest : FunSpec({
    beforeTest { TestDatabase.reset() }

    val json = Json { ignoreUnknownKeys = true }
    val token = TEST_TOKEN

    test("over HTTP: a purchase verifies, is acknowledged, " +
            "and is refused to a second user") {
        val world = World(subscription("ACTIVE"))
        testApplication {
            application {
                dayOneModule(world.verifier) {
                    bearer("session") { authenticate { c ->
                        c.token.removePrefix("session-").let(::UserIdPrincipal) } }
                }
            }
            suspend fun verifyAs(user: String) =
                    json.decodeFromString(VerifyPurchaseResponse.serializer(),
                    client.post("/v1/purchases/verify") {
                bearerAuth("session-$user"); contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(VerifyPurchaseBody.serializer(),
                    VerifyPurchaseBody(token, listOf("trailmark_pro"), "subs",
                        purchaseTimeMillis = 0, appVersion = "1.0")))
            }.bodyAsText())

            verifyAs("u1").entitlements!!.grants.map { it.kind } shouldBe
                listOf("AD_FREE", "PRO")
            world.writes shouldBe
                listOf("/androidpublisher/v3/applications/com.example.trailmark/" +
                "purchases/subscriptions/trailmark_pro/tokens/$token:acknowledge")
            verifyAs("u2").rejection shouldBe "OWNED_BY_ANOTHER_ACCOUNT"
        }
    }

    test("a refunded period keeps Pro while Play keeps the subscription, " +
            "and ends it when Play does") {
        val world = World(subscription("ACTIVE"))
        world.verify("trailmark_pro", "subs")

        // One period refunded, the subscription still renews.
        world.deliver(voided(productType = 1, refundType = 1)).grants.map {
            it.kind } shouldBe listOf("AD_FREE", "PRO")

        // Refunded and revoked: Play now says EXPIRED.
        world.playSays = subscription("EXPIRED")
        world.deliver(voided(productType = 1, refundType = 1)).grants shouldBe emptyList()
    }

    test("a partial refund takes back the refunded packs only, once; " +
            "a full refund takes the rest") {
        val world = World(credits(left = 3))
        world.verify("trailmark_credits_10", "inapp")
            .entitlements!!.creditBalance shouldBe 30L

        world.playSays = credits(left = 1)
        world.deliver(voided(productType = 2, refundType = 2)).creditBalance shouldBe 10L
        // a duplicate
        world.deliver(voided(productType = 2, refundType = 2)).creditBalance shouldBe 10L

        world.deliver(voided(productType = 2, refundType = 1)).creditBalance shouldBe 0L
    }

    test("an answer that arrives late never overwrites a newer one") {
        val world = World(subscription("ACTIVE"))
        world.verify("trailmark_pro", "subs")
        val slowRead = world.store.readStart() // a second verify asks Play, and stalls

        world.playSays = subscription("EXPIRED")
        world.deliver(voided(productType = 1, refundType = 1)).grants shouldBe emptyList()

        // The stalled verify comes back with what Play said before the refund.
        val stale = PlayPurchase(listOf("trailmark_pro"), "ACTIVE",
                Instant.parse("2099-01-01T00:00:00Z"), autoRenewing = true,
            acknowledged = true, consumed = false, quantity = 1, obfuscatedAccountId = null,
                testPurchase = false, purchasedAt = null)
        world.store.record("u1", token, "subs", "trailmark_pro", Instant.now(), stale,
            DayOneCatalog.grantsFor("trailmark_pro", stale), slowRead) shouldBe true
        world.store.snapshot("u1", Instant.now()).grants shouldBe emptyList()
    }

    test("a full refund that arrives during the first verify still ends access") {
        val world = World(credits(left = 3))
        val slowRead = world.store.readStart() // the first verify asks Play, and stalls

        // Refunded in full. There is no row to revoke yet, so the message is not acknowledged.
        world.offer(voided(productType = 2, refundType = 1)) shouldBe false

        // The stalled verify stores what Play said before the refund.
        val stale = PlayPurchase(listOf("trailmark_credits_10"), "PURCHASED",
            expiresAt = null, autoRenewing = null, acknowledged = true, consumed = true,
            quantity = 3, obfuscatedAccountId = null, testPurchase = false, purchasedAt = null)
        world.store.record("u1", token, "inapp", "trailmark_credits_10", Instant.now(), stale,
            DayOneCatalog.grantsFor("trailmark_credits_10", stale), slowRead) shouldBe true

        // Pub/Sub delivers the message again, and now the refund is applied.
        world.deliver(voided(productType = 2, refundType = 1)).creditBalance shouldBe 0L
    }

    test("a cash payment that completes while the app is closed is granted and consumed") {
        val world = World(credits(left = 3, account = TEST_IDS.accountId("u1")))
        world.verifier.entitlements("u1") // the app started once, before the purchase

        // Just published: a first verify may still be running, so it isn't decided yet.
        world.offer(oneTimeNotice(1)) shouldBe false
        // Delivered again later, and the app has still not called.
        world.deliver(oneTimeNotice(1)).creditBalance shouldBe 30L
        world.writes.size shouldBe 1 // consumed, inside Play's three days
    }

    // ---- Beyond Listing 11.10: the answers Day 1 must not turn into access ----

    test("a subscription with no expiry is refused, never granted for life") {
        val world = World(subscription("ACTIVE", expiry = null))
        shouldThrow<IllegalStateException> { world.verify("trailmark_pro", "subs") }
        world.snapshot().grants shouldBe emptyList()
        world.writes shouldBe emptyList() // nothing recorded, so nothing acknowledged
    }

    test("a one-time purchase in a state we can't read grants nothing") {
        val world = World(credits(left = 3, state = "PURCHASE_STATE_UNSPECIFIED"))
        shouldThrow<IllegalStateException> { world.verify("trailmark_credits_10", "inapp") }
        world.snapshot().creditBalance shouldBe 0L
    }

    test("a subscription state added later leaves access as it was, and is retried") {
        val world = World(subscription("ACTIVE"))
        world.verify("trailmark_pro", "subs")
        world.playSays = subscription("SOMETHING_NEW")
        world.offer(voided(productType = 1, refundType = 1)) shouldBe false
        world.snapshot().grants.map { it.kind } shouldBe listOf("AD_FREE", "PRO")
    }

    test("on hold ends access; recovery brings it back") {
        val world = World(subscription("ACTIVE"))
        world.verify("trailmark_pro", "subs")
        world.playSays = subscription("ON_HOLD")
        world.deliver(subscriptionNotice(5)).grants shouldBe emptyList()
        world.playSays = subscription("ACTIVE")
        world.deliver(subscriptionNotice(1)).grants.map { it.kind } shouldBe
            listOf("AD_FREE", "PRO")
    }

    test("a license tester's purchase is refused in production") {
        val world = World(subscription("ACTIVE", test = true), allowTestPurchases = false)
        world.verify("trailmark_pro", "subs").rejection shouldBe "TEST_PURCHASE_NOT_ALLOWED"
    }

    test("a real token for a cheaper product doesn't buy Pro") {
        val world = World(credits(left = 1))
        world.verify("trailmark_pro", "inapp").rejection shouldBe "PRODUCT_MISMATCH"
    }

    test("a purchase made by another account is refused") {
        val world = World(subscription("ACTIVE", account = TEST_IDS.accountId("somebody-else")))
        world.verify("trailmark_pro", "subs").rejection shouldBe "OWNED_BY_ANOTHER_ACCOUNT"
    }

    test("the sweep acknowledges what verify couldn't") {
        val world = World(subscription("ACTIVE"))
        world.acknowledgeStatus = HttpStatusCode.Forbidden
        world.verify("trailmark_pro", "subs").status shouldBe VerifyStatus.VERIFIED
        world.writes shouldBe emptyList()
        world.acknowledgeStatus = HttpStatusCode.OK
        world.loop.sweep()
        world.writes.size shouldBe 1
        world.loop.sweep() // already done: no second call
        world.writes.size shouldBe 1
    }

    test("a purchase whose account ID names nobody is left for the app") {
        val world = World(credits(left = 3, account = TEST_IDS.accountId("somebody-else")))
        world.verifier.entitlements("u1")
        world.deliver(oneTimeNotice(1)).creditBalance shouldBe 0L
        world.writes shouldBe emptyList()
        world.store.ownerOf(DayOneTokens(ByteArray(32) { 7 }).hash(token)) shouldBe null
    }

    test("tokens are stored sealed") {
        val tokens = DayOneTokens(ByteArray(32) { 7 })
        val sealed = tokens.seal(token)
        String(sealed, Charsets.ISO_8859_1).contains(token) shouldBe false
        tokens.open(sealed, tokens.hash(token)) shouldBe token
        shouldThrow<AEADBadTagException> { tokens.open(sealed, tokens.hash("another token")) }
    }
})

package com.example.trailmark.day1

import com.example.trailmark.entitlements.cache.EntitlementSnapshot
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import javax.sql.DataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One entitlement row to write: what a purchase grants, until when. */
data class Grant(val entitlement: String, val validUntil: Instant?,
    val willRenew: Boolean = false, val credits: Long = 0)

/** A stored token, opened: what the pull loop and the sweep need to ask Play again. */
class KnownToken(
    val tokenHash: ByteArray,
    val token: String,
    val userId: String,
    val productType: String,
    val productId: String,
)

/**
 * Plain JDBC over the four tables. Every write that must happen together is in
 * one transaction.
 */
class DayOneStore(private val dataSource: DataSource, private val tokens: DayOneTokens) {

    /**
     * Call it just before each read of Play. The database's clock orders the reads, so
     * two instances whose own clocks disagree still agree on which read is newer.
     */
    suspend fun readStart(): Instant = tx { c ->
        c.prepareStatement("SELECT clock_timestamp()").use { s ->
            s.executeQuery().use {
                it.next(); it.getObject(1, OffsetDateTime::class.java).toInstant() }
        }
    }

    /**
     * Keeps the account ID the app puts on this user's purchases. With it, a
     * notification for a token nobody has verified can still find its buyer.
     */
    suspend fun remember(userId: String, accountId: String) = tx { c ->
        c.exec("""INSERT INTO users (user_id, account_id) VALUES (?, ?)
                  ON CONFLICT (user_id) DO UPDATE SET account_id = EXCLUDED.account_id
                  WHERE users.account_id IS DISTINCT FROM EXCLUDED.account_id""",
            userId, accountId)
    }

    /** The user Play's account ID names. Null when that user never reached this backend. */
    suspend fun userFor(accountId: String): String? = tx { c ->
        c.prepareStatement("SELECT user_id FROM users WHERE account_id = ?").use { s ->
            s.setString(1, accountId)
            s.executeQuery().use { if (it.next()) it.getString(1) else null }
        }
    }

    /** The early refusal, before a Play call is spent. Null when nobody owns the token. */
    suspend fun ownerOf(hash: ByteArray): String? = tx { c ->
        c.prepareStatement("SELECT user_id FROM purchase_tokens WHERE token_hash = ?").use { s ->
            s.setBytes(1, hash); s.executeQuery().use { if (it.next()) it.getString(1) else null }
        }
    }

    /**
     * Claims the token for [userId] and writes what Play said, in one transaction.
     * False when the token already belongs to someone else: the insert lost the race.
     * An answer older than the one already stored changes nothing.
     */
    suspend fun record(
        userId: String, token: String, productType: String, productId: String,
        purchasedAt: Instant, purchase: PlayPurchase, grants: List<Grant>, readAt: Instant,
    ): Boolean = tx { c ->
        val hash = tokens.hash(token)
        c.exec("INSERT INTO users (user_id) VALUES (?) ON CONFLICT DO NOTHING", userId)
        c.exec("""INSERT INTO purchase_tokens (token_hash, token_ciphertext, user_id,
                product_type, product_id, purchased_at, acknowledged, last_read_at)
                  VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (token_hash) DO NOTHING""",
            hash, tokens.seal(token), userId, productType, productId, purchasedAt,
                purchase.acknowledged, readAt)
        val owner = c.prepareStatement(
                "SELECT user_id FROM purchase_tokens WHERE token_hash = ? FOR UPDATE")
                .use { s ->
            s.setBytes(1, hash); s.executeQuery().use { it.next(); it.getString(1) }
        }
        if (owner != userId) return@tx false
        if (!isNewest(c, hash, readAt)) return@tx true // a newer read is already stored
        if (productType == "subs") writeSubscription(c, hash, purchase)
        writeGrants(c, userId, hash, grants)
        true
    }

    /**
     * A re-read after a notification: the same writes, under the same guard, for a
     * token whose owner is already known.
     */
    suspend fun refresh(known: KnownToken, purchase: PlayPurchase, grants: List<Grant>,
            readAt: Instant) = tx { c ->
        if (!isNewest(c, known.tokenHash, readAt)) return@tx
        if (known.productType == "subs") writeSubscription(c, known.tokenHash, purchase)
        if (purchase.acknowledged) c.exec("UPDATE purchase_tokens SET acknowledged = " +
            "true WHERE token_hash = ?", known.tokenHash)
        writeGrants(c, known.userId, known.tokenHash, grants)
    }

    /**
     * A one-time purchase refunded in full or charged back: its grants stop for good.
     * Never call it for a subscription. Play can refund one period and keep renewing,
     * and revoked_at is never cleared, so the user would pay for access they can't use.
     */
    suspend fun revoke(hash: ByteArray, at: Instant) = tx { c ->
        c.exec("UPDATE entitlements SET revoked_at = ? WHERE source_token_hash = ? AND " +
            "revoked_at IS NULL", at, hash)
    }

    suspend fun markAcknowledged(hash: ByteArray) = tx { c ->
        c.exec("UPDATE purchase_tokens SET acknowledged = true WHERE token_hash = ?", hash)
    }

    suspend fun find(hash: ByteArray): KnownToken? = tx { c ->
        c.prepareStatement("SELECT * FROM purchase_tokens WHERE token_hash = ?").use { s ->
            s.setBytes(1, hash); s.executeQuery().use { if (it.next()) it.known() else null }
        }
    }

    /**
     * The sweep's work list: purchases still unacknowledged, first seen in the last four
     * days. After Play's three-day deadline there is nothing left to save. The order is
     * random, so [limit] purchases that can never settle don't block the ones that can.
     */
    suspend fun unacknowledged(limit: Int): List<KnownToken> = tx { c ->
        c.prepareStatement("""
            SELECT * FROM purchase_tokens
            WHERE NOT acknowledged AND first_seen_at > now() - interval '4 days'
            ORDER BY random() LIMIT ?
        """.trimIndent()).use { s ->
            s.setInt(1, limit); s.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.known()) } }
        }
    }

    /** The grants that are neither revoked nor past valid_until, one per entitlement. */
    suspend fun snapshot(userId: String, now: Instant): EntitlementSnapshot = tx { c ->
        val rows = c.prepareStatement("""
            SELECT entitlement, valid_until, will_renew, credits FROM entitlements
            WHERE user_id = ? AND revoked_at IS NULL AND (valid_until IS NULL OR valid_until > ?)
        """.trimIndent()).use { s ->
            s.setString(1, userId); s.setObject(2, OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
            s.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(Grant(rs.getString("entitlement"),
                        rs.getObject("valid_until", OffsetDateTime::class.java)?.toInstant(),
                        rs.getBoolean("will_renew"), rs.getLong("credits")))
                }
            }
        }
        val (credits, access) = rows.partition { it.entitlement == "CREDITS" }
        EntitlementSnapshot(
            // Two purchases can grant the same thing. The one that lasts longest wins, and
            // one with no end outlasts them all.
            grants = access.groupBy { it.entitlement }.toSortedMap().map { (kind, grants) ->
                val longest = grants.maxBy { it.validUntil ?: Instant.MAX }
                EntitlementSnapshot.Grant(
                    kind, longest.validUntil?.toEpochMilli(), longest.willRenew)
            },
            creditBalance = credits.sumOf { it.credits },
            serverTimeMillis = now.toEpochMilli(),
        )
    }

    /**
     * Claims the token's row for this read, or refuses a read that began before the one
     * already stored. The update also locks the row until commit, so two writers for one
     * token take turns, and the later read always has the last word.
     */
    private fun isNewest(c: Connection, hash: ByteArray, readAt: Instant): Boolean =
        c.prepareStatement("UPDATE purchase_tokens SET last_read_at = ? WHERE token_hash " +
                "= ? AND last_read_at <= ?").use { s ->
            val at = OffsetDateTime.ofInstant(readAt, ZoneOffset.UTC)
            s.setObject(1, at); s.setBytes(2, hash); s.setObject(3, at)
            s.executeUpdate() == 1
        }

    private fun writeSubscription(c: Connection, hash: ByteArray, p: PlayPurchase) {
        c.exec("""
            INSERT INTO subscriptions (token_hash, state, expires_at, auto_renewing)
            VALUES (?, ?, ?, ?)
            ON CONFLICT (token_hash) DO UPDATE SET state = EXCLUDED.state,
                expires_at = EXCLUDED.expires_at, auto_renewing = EXCLUDED.auto_renewing
        """.trimIndent(), hash, p.state, p.expiresAt, p.autoRenewing)
    }

    /**
     * revoked_at is never touched here, so a refund is final. A credit grant is only ever
     * lowered: a second verify of three packs, one refunded, must not bring the third back.
     */
    private fun writeGrants(
        c: Connection, userId: String, hash: ByteArray, grants: List<Grant>,
    ) {
        for (g in grants) c.exec("""
            INSERT INTO entitlements
                (user_id, entitlement, source_token_hash, valid_until, will_renew, credits)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (user_id, entitlement, source_token_hash) DO UPDATE SET
                valid_until = EXCLUDED.valid_until, will_renew = EXCLUDED.will_renew,
                credits = LEAST(entitlements.credits, EXCLUDED.credits)
        """.trimIndent(), userId, g.entitlement, hash, g.validUntil, g.willRenew, g.credits)
    }

    private fun ResultSet.known(): KnownToken {
        val hash = getBytes("token_hash")
        return KnownToken(hash, tokens.open(getBytes("token_ciphertext"), hash),
            getString("user_id"), getString("product_type"), getString("product_id"))
    }

    private fun Connection.exec(sql: String, vararg params: Any?): Int =
        prepareStatement(sql).use { s ->
            params.forEachIndexed { i, value ->
                when (value) {
                    is Instant -> s.setObject(i + 1, OffsetDateTime.ofInstant(value, ZoneOffset.UTC))
                    is ByteArray -> s.setBytes(i + 1, value)
                    else -> s.setObject(i + 1, value)
                }
            }
            s.executeUpdate()
        }

    private suspend fun <T> tx(block: (Connection) -> T): T = withContext(Dispatchers.IO) {
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                block(c).also { c.commit() }
            } catch (e: Throwable) {
                c.rollback()
                throw e
            }
        }
    }
}

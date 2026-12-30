package com.example.trailmark.day1

import com.auth0.jwk.JwkProviderBuilder
import com.example.trailmark.entitlements.account.ObfuscatedIds
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.AuthenticationConfig
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import java.net.URI
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.flywaydb.core.Flyway

/** One field for each environment variable. See .env.example. */
class DayOneConfig(
    val databaseUrl: String,
    val packageName: String,
    val pubsubSubscription: String,
    val pubsubEndpoint: String,
    val firebaseProjectId: String,
    val tokenKey: ByteArray,
    val accountIdKey: ByteArray,
    val allowTestPurchases: Boolean,
) {
    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): DayOneConfig {
            fun need(name: String) = env[name]?.takeIf { it.isNotBlank() }
                ?: error("$name is not set")
            fun key(name: String) = Base64.getDecoder().decode(need(name))
                .also { require(it.size == 32) { "$name must be 32 bytes, base64" } }
            return DayOneConfig(
                databaseUrl = need("DATABASE_URL"),
                packageName = need("PACKAGE_NAME"),
                pubsubSubscription = need("PUBSUB_SUBSCRIPTION"),
                pubsubEndpoint = env["PUBSUB_EMULATOR_HOST"]?.let { "http://$it" }
                    ?: "https://pubsub.googleapis.com",
                firebaseProjectId = need("FIREBASE_PROJECT_ID"),
                tokenKey = key("TOKEN_KEY"),
                accountIdKey = key("ACCOUNT_ID_KEY"),
                // Off unless someone turns it on: staging only.
                allowTestPurchases = env["ALLOW_TEST_PURCHASES"] == "true",
            )
        }
    }
}

fun main() {
    val config = DayOneConfig.fromEnv()
    val dataSource = HikariDataSource(
        HikariConfig().apply { jdbcUrl = config.databaseUrl; maximumPoolSize = 5 })
    Flyway.configure().dataSource(dataSource).locations("classpath:db/day1").load()
        .migrate()

    val http = HttpClient(CIO) {
        expectSuccess = false
        install(HttpTimeout) { requestTimeoutMillis = 10_000 }
    }
    val google = GoogleTokens(listOf("https://www.googleapis.com/auth/androidpublisher",
        "https://www.googleapis.com/auth/pubsub"))
    val tokens = DayOneTokens(config.tokenKey)
    val play = DayOnePlay(http, google, config.packageName)
    val store = DayOneStore(dataSource, tokens)
    val verifier = DayOneVerifier(play, store, tokens,
        ObfuscatedIds("k1", config.accountIdKey), config.allowTestPurchases)
    val loop = PullLoop(http, google, config.pubsubSubscription, play, store, tokens,
        pubsub = config.pubsubEndpoint)

    // One process: the HTTP server and the pull loop. Run one instance on Day 1 (or
    // several: Pub/Sub hands each message to one of them, every write is idempotent,
    // and an older read never overwrites a newer one).
    CoroutineScope(SupervisorJob() + Dispatchers.Default).launch { loop.run() }
    embeddedServer(Netty, port = System.getenv("PORT")?.toInt() ?: 8080) {
        dayOneModule(verifier, store) { firebase(config.firebaseProjectId) }
    }.start(wait = true)
}

fun Application.dayOneModule(
    verifier: DayOneVerifier,
    store: DayOneStore,
    auth: AuthenticationConfig.() -> Unit,
) {
    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; explicitNulls = false }) }
    install(Authentication) { auth() }
    routing {
        get("/healthz") { call.respond(HttpStatusCode.OK) }
        authenticate("session") { dayOneRoutes(verifier, store) }
    }
}

/** Firebase ID tokens as the session (section 11.7 has the alternatives). */
fun AuthenticationConfig.firebase(projectId: String) {
    val keys = JwkProviderBuilder(URI("https://www.googleapis.com/service_accounts/v1/" +
            "jwk/securetoken@system.gserviceaccount.com").toURL())
        .cached(10, 24, TimeUnit.HOURS).build()
    jwt("session") {
        verifier(keys, "https://securetoken.google.com/$projectId") {
            withAudience(projectId) }
        validate { credential -> credential.payload.subject?.let(::UserIdPrincipal) }
    }
}

# Trailmark Day 1 backend

The smallest safe backend for Google Play purchases: one Ktor service, four PostgreSQL tables, one Pub/Sub subscription.

This is the runnable version of section 11.0 of *Android App Monetization Unblocked* by Sivavishnu R. The book prints the parts that carry the ideas and marks the rest "Not shown". Here nothing is left out.

> The device asks, the server decides, Play is the ledger.

## What it does

| Entry point | Job |
| --- | --- |
| `POST /v1/purchases/verify` | Asks Play about a purchase token, records who owns it, grants access, acknowledges |
| `GET /v1/entitlements` | What the signed-in user may access now |
| Pull loop | Hears refunds and renewals through Pub/Sub, claims purchases the app never sent (a cash payment that completed while the app was closed), and retries acknowledgements every ten minutes |

It leaves out a dead-letter queue, a credit-spending ledger, rate limits and more. Table 11.2 in the book lists each one and the risk of launching without it. Read that table before you use this for real money.

## Run the tests

You need JDK 17 and Docker. On Windows, use `gradlew.bat` instead of `bash ./gradlew`.

```sh
docker compose -f backend/docker-compose.yml up -d postgres
bash ./gradlew test
```

The tests use a real PostgreSQL. They create and drop a schema called `day1_test`. To use another database, set `TEST_DATABASE_URL` to its JDBC URL.

## Run the service

1. Do the Google Cloud and Play Console steps in the book's "Day 1 setup checklist" (section 11.0). You need the Play Developer API enabled, a service account with access to your app, and a Pub/Sub topic with a pull subscription.
2. Copy `.env.example` to `.env` and fill it in. Make each key with `openssl rand -base64 32`.
3. Sign in with credentials that can read Play and pull from Pub/Sub, then start it:

```sh
set -a; . ./.env; set +a
bash ./gradlew :backend:day1:run
```

Change `DayOneCatalog` in `DayOneRoutes.kt` to your own products. List every subscription in `subscriptions` as well as in `grants`.

The app must set the obfuscated account ID on every purchase, made with the same `ACCOUNT_ID_KEY`. Without it, the pull loop can't find the buyer of a purchase the app never sent.

If you already run an older version, don't redeploy over its database as it is: `V1__day1_schema.sql` changed, so Flyway will refuse to start. Restore the old V1 file and add a `V2__users_account_id.sql` with `ALTER TABLE users ADD COLUMN account_id text UNIQUE;`.

Keep one instance running at all times. The pull loop lives inside the service, so a service scaled to zero hears no refunds.

## Where each listing is

| Listing | File |
| --- | --- |
| 4.13 | `entitlements-client/.../account/ObfuscatedIds.kt` |
| 5.2, 5.3 | `entitlements-client/.../cache/EntitlementSnapshot.kt`, `api/VerifyPurchaseBody.kt` |
| 11.1, 11.2 | `gradle/libs.versions.toml`, `backend/day1/build.gradle.kts` |
| 11.3 | `backend/day1/src/main/resources/db/day1/V1__day1_schema.sql` |
| 11.4 | `DayOnePlay.kt` |
| 11.5 | `DayOneStore.kt` |
| 11.6 | `DayOneRoutes.kt` |
| 11.7 | `PullLoop.kt` |
| 11.8 | `Application.kt` |
| 11.9 | `backend/docker-compose.yml` |
| 11.10 | `DayOneTest.kt`, with its helpers in `DayOneWorld.kt` |

## Security

Never commit `.env` or a service account key. `TOKEN_KEY` seals the purchase tokens in the database: lose it and you can't read them, so back it up in your secret store.

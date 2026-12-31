-- The Day 1 backend's whole schema: four tables. Its own database, its own migration
-- history; section 11.0 explains how you move to the full schema when you outgrow it.

CREATE TABLE users (
    user_id     text        PRIMARY KEY,
    -- the obfuscated account ID on this user's purchases (Chapter 4), so that a
    -- notification can find its buyer
    account_id  text        UNIQUE,
    created_at  timestamptz NOT NULL DEFAULT now()
);

-- One row per purchase token, ever. The primary key is the idempotency key and the
-- ownership arbiter: a token belongs to the first user who verified it, and only them.
CREATE TABLE purchase_tokens (
    token_hash        bytea       PRIMARY KEY,              -- SHA-256 of the token
    -- AES-GCM; the key is not in the database
    token_ciphertext  bytea       NOT NULL,
    user_id           text        NOT NULL REFERENCES users (user_id),
    product_type      text        NOT NULL CHECK (product_type IN ('subs', 'inapp')),
    product_id        text        NOT NULL,
    purchased_at      timestamptz NOT NULL,
    -- the sweep retries false rows for four days
    acknowledged      boolean     NOT NULL DEFAULT false,
    -- when the read of Play behind this row's grants began
    last_read_at      timestamptz NOT NULL,
    first_seen_at     timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX purchase_tokens_unacknowledged ON purchase_tokens (purchased_at)
    WHERE NOT acknowledged;

-- What Play last said about each subscription token.
CREATE TABLE subscriptions (
    token_hash     bytea       PRIMARY KEY REFERENCES purchase_tokens (token_hash),
    -- subscriptionState without its prefix
    state          text        NOT NULL,
    expires_at     timestamptz,
    auto_renewing  boolean
);

-- What each user may access, one row per entitlement per purchase.
CREATE TABLE entitlements (
    user_id            text        NOT NULL REFERENCES users (user_id),
    entitlement        text        NOT NULL
        CHECK (entitlement IN ('PRO', 'LIFETIME', 'AD_FREE', 'CREDITS')),
    source_token_hash  bytea       NOT NULL REFERENCES purchase_tokens (token_hash),
    valid_until        timestamptz,                         -- null: no end
    will_renew         boolean     NOT NULL DEFAULT false,
    credits            bigint      NOT NULL DEFAULT 0,      -- CREDITS rows only
    -- a one-time purchase refunded in full or charged back
    revoked_at         timestamptz,
    PRIMARY KEY (user_id, entitlement, source_token_hash)
);

-- Stored responses for POST requests carrying an Idempotency-Key header (used from Phase 5).
-- Keys are scoped per user, so two users choosing the same key never collide.
-- response_status/response_body are NULL while the first request is still executing.
CREATE TABLE idempotency_key (
    key             text        NOT NULL,
    user_id         text        NOT NULL,
    request_hash    text        NOT NULL,
    response_status integer,
    response_body   jsonb,
    created_at      timestamptz NOT NULL DEFAULT now(),
    expires_at      timestamptz NOT NULL,
    PRIMARY KEY (user_id, key)
);

CREATE INDEX idempotency_key_by_expiry ON idempotency_key (expires_at);

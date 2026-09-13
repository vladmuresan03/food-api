-- Save/feedback history survives catalog deletion; anonymous-owner deletion cascades.
CREATE TABLE saved_offer (
    owner_session_id UUID NOT NULL REFERENCES anonymous_session(id) ON DELETE CASCADE,
    offer_key VARCHAR(64) NOT NULL,
    saved_at TIMESTAMPTZ NOT NULL,
    snapshot JSONB NOT NULL,
    PRIMARY KEY(owner_session_id,offer_key)
);
CREATE TABLE feedback_event (
    id UUID PRIMARY KEY,
    owner_session_id UUID NOT NULL REFERENCES anonymous_session(id) ON DELETE CASCADE,
    offer_key VARCHAR(64) NOT NULL,
    recipe_fingerprint CHAR(64) NOT NULL,
    type VARCHAR(10) NOT NULL CHECK (type IN ('liked','disliked','chosen','eaten')),
    occurred_at TIMESTAMPTZ,
    recorded_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX feedback_owner_offer ON feedback_event(owner_session_id,offer_key);
CREATE TABLE feedback_idempotency (
    owner_session_id UUID NOT NULL REFERENCES anonymous_session(id) ON DELETE CASCADE,
    idempotency_key VARCHAR(128) NOT NULL,
    payload_hash CHAR(64) NOT NULL,
    response JSONB NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY(owner_session_id,idempotency_key)
);
CREATE INDEX feedback_idempotency_expiry ON feedback_idempotency(expires_at);

-- A short-lived snapshot. A later menu import cannot move a vote to another venue.
CREATE TABLE meal_poll (
    id UUID PRIMARY KEY,
    owner_hash CHAR(64) NOT NULL,
    meal_date DATE NOT NULL,
    departure TIME NOT NULL,
    meeting_point VARCHAR(80) NOT NULL,
    expected SMALLINT NOT NULL CHECK (expected BETWEEN 2 AND 30),
    revision BIGINT NOT NULL DEFAULT 0,
    winner VARCHAR(120),
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX ix_meal_poll_expiry ON meal_poll(expires_at);

CREATE TABLE meal_poll_option (
    poll_id UUID NOT NULL REFERENCES meal_poll(id) ON DELETE CASCADE,
    position_no SMALLINT NOT NULL CHECK (position_no BETWEEN 1 AND 3),
    restaurant_key VARCHAR(120) NOT NULL,
    venue VARCHAR(200) NOT NULL,
    address TEXT,
    hours TEXT,
    meal TEXT NOT NULL,
    details TEXT,
    price_label VARCHAR(60),
    PRIMARY KEY (poll_id, restaurant_key),
    UNIQUE (poll_id, position_no)
);

CREATE TABLE meal_poll_vote (
    poll_id UUID NOT NULL REFERENCES meal_poll(id) ON DELETE CASCADE,
    voter_hash CHAR(64) NOT NULL,
    nickname VARCHAR(32) NOT NULL,
    -- Bits 0 to 2 refer to the three immutable positions. Zero is an explicit pass.
    approvals SMALLINT NOT NULL CHECK (approvals BETWEEN 0 AND 7),
    PRIMARY KEY (poll_id, voter_hash),
    UNIQUE (poll_id, nickname)
);

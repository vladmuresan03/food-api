CREATE TABLE calibration_session (
    id UUID PRIMARY KEY,
    owner_session_id UUID NOT NULL REFERENCES anonymous_session(id) ON DELETE CASCADE,
    state VARCHAR(12) NOT NULL CHECK (state IN ('in_progress','completed','abandoned','expired')),
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    completed_at TIMESTAMPTZ,
    profile_snapshot JSONB NOT NULL,
    reduced_by_restrictions BOOLEAN NOT NULL,
    summary JSONB,
    CHECK (expires_at>created_at)
);
CREATE UNIQUE INDEX one_active_calibration_per_owner ON calibration_session(owner_session_id) WHERE state='in_progress';
-- Historical presentation snapshots intentionally survive catalog deletion. No mutable product join for answers.
CREATE TABLE calibration_item (
    calibration_id UUID NOT NULL REFERENCES calibration_session(id) ON DELETE CASCADE,
    position INTEGER NOT NULL CHECK (position>=0),
    offer_key VARCHAR(64) NOT NULL,
    recipe_fingerprint CHAR(64) NOT NULL,
    snapshot JSONB NOT NULL,
    answer VARCHAR(12) CHECK (answer IN ('like','dislike','not_tried')),
    PRIMARY KEY(calibration_id,position),
    UNIQUE(calibration_id,offer_key)
);
CREATE TABLE taste_correction (
    owner_session_id UUID NOT NULL REFERENCES anonymous_session(id) ON DELETE CASCADE,
    code VARCHAR(20) NOT NULL CHECK (code IN ('spice','richness','exploration')),
    value INTEGER NOT NULL CHECK (value BETWEEN 1 AND 5),
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY(owner_session_id,code)
);

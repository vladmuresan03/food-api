-- Daily lunch menu metadata: serving window (e.g. "12:00-15:00") and
-- transparent freshness classification so consumers can tell confirmed
-- daily menus apart from recurring weekday schedules and fixed lunches.

ALTER TABLE menu
    ADD COLUMN IF NOT EXISTS serving_hours VARCHAR(80),
    ADD COLUMN IF NOT EXISTS freshness VARCHAR(30);

ALTER TABLE menu
    DROP CONSTRAINT IF EXISTS ck_menu_freshness;

ALTER TABLE menu
    ADD CONSTRAINT ck_menu_freshness
        CHECK (freshness IS NULL OR freshness IN ('VERIFIED_TODAY', 'WEEKLY_SCHEDULE', 'FIXED_LUNCH'));

CREATE INDEX IF NOT EXISTS ix_menu_daily_validity
    ON menu (status, menu_type, valid_from, valid_to);

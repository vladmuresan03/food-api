-- Optional link between meal polls / votes and authenticated user accounts.
-- Guest (no-account) voting remains unchanged; ON DELETE SET NULL preserves
-- active colleague polls if a user deletes their account.
ALTER TABLE meal_poll
    ADD COLUMN owner_user_id UUID REFERENCES app_user(id) ON DELETE SET NULL;

CREATE INDEX ix_meal_poll_owner_user ON meal_poll(owner_user_id, meal_date DESC);

ALTER TABLE meal_poll_vote
    ADD COLUMN voter_user_id UUID REFERENCES app_user(id) ON DELETE SET NULL;

CREATE INDEX ix_meal_poll_vote_user ON meal_poll_vote(voter_user_id);

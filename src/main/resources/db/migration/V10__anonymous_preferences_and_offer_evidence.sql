-- Anonymous identity is separate from Spring/admin sessions. Only a SHA-256
-- digest of the 256-bit bearer cookie is stored; public UUID is not a credential.
CREATE TABLE anonymous_session (
    id UUID PRIMARY KEY,
    token_hash CHAR(64) NOT NULL UNIQUE,
    csrf_token VARCHAR(43) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    CHECK (expires_at > created_at)
);
CREATE INDEX ix_anonymous_session_expiry ON anonymous_session(expires_at);
CREATE TABLE explicit_preferences (
    owner_session_id UUID PRIMARY KEY REFERENCES anonymous_session(id) ON DELETE CASCADE,
    preferences JSONB NOT NULL CHECK (jsonb_typeof(preferences) = 'object'),
    updated_at TIMESTAMPTZ NOT NULL
);

-- An offer cannot silently become a different product/menu after being referenced.
CREATE FUNCTION protect_menu_item_identity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.menu_id, NEW.product_id, NEW.restaurant_id) IS DISTINCT FROM
       (OLD.menu_id, OLD.product_id, OLD.restaurant_id) THEN
        RAISE EXCEPTION 'Create a new menu item to change the offer identity' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER menu_item_identity_immutable BEFORE UPDATE ON menu_item
    FOR EACH ROW EXECUTE FUNCTION protect_menu_item_identity();

-- Empty tables: declarations require real verification, never restaurant seeds.
CREATE TABLE offer_recipe_evidence (
    offer_id BIGINT PRIMARY KEY REFERENCES menu_item(id) ON DELETE CASCADE,
    fingerprint CHAR(64) NOT NULL,
    ingredients JSONB NOT NULL CHECK (jsonb_typeof(ingredients) = 'array'),
    completeness VARCHAR(10) NOT NULL CHECK (completeness IN ('partial','complete')),
    source VARCHAR(20) NOT NULL CHECK (source IN ('menu','restaurant','staff')),
    source_reference TEXT NOT NULL CHECK (length(btrim(source_reference)) > 0),
    verified_at TIMESTAMPTZ NOT NULL
);
CREATE TABLE offer_verified_claim (
    offer_id BIGINT NOT NULL REFERENCES offer_recipe_evidence(offer_id) ON DELETE CASCADE,
    kind VARCHAR(12) NOT NULL CHECK (kind IN ('allergen','diet','ingredient')),
    code VARCHAR(80) NOT NULL,
    status VARCHAR(8) NOT NULL CHECK (status IN ('present','absent')),
    PRIMARY KEY (offer_id,kind,code)
);

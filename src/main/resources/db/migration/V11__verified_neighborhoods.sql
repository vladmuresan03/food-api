-- Operator-supplied verified geography; deliberately no invented neighborhood seeds.
CREATE TABLE verified_neighborhood (
    id VARCHAR(64) PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    lat NUMERIC(9,6) NOT NULL CHECK (lat BETWEEN -90 AND 90),
    lng NUMERIC(9,6) NOT NULL CHECK (lng BETWEEN -180 AND 180),
    source_reference TEXT NOT NULL CHECK (length(btrim(source_reference))>0),
    verified_at TIMESTAMPTZ NOT NULL
);
CREATE TABLE restaurant_neighborhood (
    restaurant_id BIGINT PRIMARY KEY REFERENCES restaurant(id) ON DELETE CASCADE,
    neighborhood_id VARCHAR(64) NOT NULL REFERENCES verified_neighborhood(id)
);

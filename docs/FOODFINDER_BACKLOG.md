# FoodFinder delivery backlog

Working branch: `codex/foodfinder-v1-catalog`, based on `2800c99`.
Existing main worktree changes (PDF import script and logo directory) are outside this worktree.
No production changes, database migrations, catalog/admin rewrites, or deployment.

| Slice | Status | Depends on | Acceptance |
|---|---|---|---|
| 1. Contract + catalog adapter | Implemented | Existing catalog | Four read-only /v1 routes, exact decimal price, unknown data preserved, contract examples and HTTP tests |
| 2. Anonymous sessions/preferences/strict filtering | Planned | 1; offer recipe provenance | Owner-scoped resources, expiry, CSRF/CORS decisions, independent gluten restriction, pescatarian/no_red_meat, unknown exclusions |
| 3. Search and diverse recommendations | Planned | 2; verified locations | Explicit precedence/null clearing, no hidden relaxation, deterministic diversity, geography/routing fallback |
| 4. Calibration and corrections | Planned | 2,3 | Variant-bound answers, not_tried neutral, repeatable completion, ownership and expiry tests |
| 5. Saves, feedback and UI integration | Planned | 2,3,4 | Stable offer references, mandatory feedback idempotency, same-key payload conflict handling, UI unknown states |

## Mapping and deliberate limits

- Existing restaurant row projects to restaurant_id = restaurant_key and one location_id = loc_ + restaurant_key. This is a transitional identity, not inferred brand deduplication. Renaming keys changes these identities; before multi-location expansion introduce explicit persisted mappings. No invented branches/locations.
- Offer identity is `of_` + menu_item primary key. Existing admin/import updates price in place; price, section and availability are absent from identity. Deletion/recreation produces a new offer. Future import replacement must retain identity or create explicit tombstones. Recipe slot is `rec_of_<id>`; product_key is the dish identifier, not a claim of cross-restaurant canonical equivalence.
- `price_lei` is a nullable string of exact RON units with two decimal places ("42.50"). Java BigDecimal and numeric(12,2) remain unchanged. Null price stays null; non-RON price is not mislabelled RON. Budget/filter fields in the proposed contract use the same decimal string representation. UI must parse using decimal arithmetic.
- Existing product ingredients may span menu appearances. They are not certified per-offer recipes. Until explicit provenance/variant mapping exists, /v1 recipe completeness and all 14 allergen claims are unknown; no legacy DietaryClassifier output is used for safety. Empty ingredients/tags/flags never mean absence or suitability. `unverified_allergens` is empty on public catalog because no avoided-allergen context is applied. Detail enumerates all unknown claims. Before slice 2, provide verified offer-specific recipe and allergen declarations, including present/absent/source/verification time.
- No verified neighborhood table: neighborhoods returns an empty list; neighborhood fields, missing coordinates, hours and walk remain null. Query context currently returns 422 rather than being silently ignored. Routing belongs to slice 3.
- Unavailable legacy boolean does not establish sold-out versus seasonal-off: return unknown. Published current menus and ACTIVE products/restaurants only. Future/expired menus hidden using Europe/Bucharest calendar dates.
- Database updated_at/published_at do not prove verification: freshness remains unknown. Images are null until a variant-correct active image is linked. Existing /api still exposes legacy enrichment/photos unchanged.
- Adapter follows existing small-catalog repository reads; optimize bulk fetching/pagination before expanding catalog volume.

## Contracts and proposed defaults

`catalog-v1.openapi.yaml` is the delivered four-route subset; `foodfinder-proposed.openapi.yaml` is the corrected full roadmap with implementation status markers. Planned routes are not promises of implementation. Fixes include closed preference response composition, complete OfferDetail example, precise decimals, pescatarian/no_red_meat and independent gluten restriction, required feedback key.

Session lifetime (180 days), idempotency retention (24h), calibration size (8), recommendation count (3), walk/budget bounds and freshness thresholds are proposed configurable product defaults. Confirm/configure them in their owning slice; none is implemented here as a definitive product requirement. Strict safety behavior must not be silently relaxed by a default.

## Verification

Run `mvn -Dtest=CatalogControllerTest,DietaryClassifierTest test`, then `python bin/validate_foodfinder_contract.py` with PyYAML, jsonschema and openapi-spec-validator installed. Validation checks both OpenAPI structures, all embedded response/request examples and four actual MockMvc responses.

Local validation used JDK 25 with compiler release 21. PostgreSQL/Testcontainers integration suite requires Docker and was not run in this environment. Run the existing complete suite on Java 21 with Docker before merging. No connection to the live database is required or authorized.

# FoodFinder delivery backlog

Working branch: `codex/foodfinder-v1-catalog`, based on `2800c99`.
Existing main worktree changes (PDF import script and logo directory) are outside this worktree.
No production changes, live database migrations, catalog/admin rewrites, or deployment. V10 is implemented and applied only to isolated test clusters.

| Slice | Status | Depends on | Acceptance |
|---|---|---|---|
| 1. Contract + catalog adapter | Implemented | Existing catalog | Four read-only /v1 routes, exact decimal price, unknown data preserved, contract examples and HTTP tests |
| 2. Anonymous sessions/preferences/strict filtering | Implemented | 1 | Persistent owner-scoped sessions/preferences, independent gluten, all four diets, strict shared filtering, empty verified evidence tables, CSRF and exact-origin CORS |
| 3. Search and diverse recommendations | Implemented | 2; verified locations | Explicit precedence/null clearing, no hidden relaxation, deterministic diversity, geography/routing fallback |
| 4. Calibration and corrections | Implemented | 2,3 | Variant-bound answers, not_tried neutral, repeatable completion, ownership and expiry tests |
| 5. Saves, feedback and UI integration | Planned | 2,3,4 | Stable offer references, mandatory feedback idempotency, same-key payload conflict handling, UI unknown states |

## Mapping and deliberate limits

- Existing restaurant row projects to restaurant_id = restaurant_key and one location_id = loc_ + restaurant_key. This is a transitional identity, not inferred brand deduplication. Renaming keys changes these identities; before multi-location expansion introduce explicit persisted mappings. No invented branches/locations.
- Offer identity is `of_` + menu_item primary key. Existing admin/import updates price in place; price, section and availability are absent from identity. V10 prevents menu/product/restaurant reassignment on the existing row; admin REST returns 409 for retargeting. Create a new offer for a different binding. Deletion/recreation produces a new offer. Future import replacement must retain identity or create explicit tombstones. Recipe slot is `rec_of_<id>`; product_key is the dish identifier, not a claim of cross-restaurant canonical equivalence.
- `price_lei` is a nullable string of exact RON units with two decimal places ("42.50"). Java BigDecimal and numeric(12,2) remain unchanged. Null price stays null; non-RON price is not mislabelled RON. Budget/filter fields in the proposed contract use the same decimal string representation. UI must parse using decimal arithmetic.
- Existing product ingredients may span menu appearances. They are not certified per-offer recipes. Slice 2 adds explicit verified per-offer declarations with provenance and recipe fingerprint; missing/stale evidence still yields unknown recipe/allergen claims; no legacy DietaryClassifier output is used for safety. Empty ingredients/tags/flags never mean absence or suitability. `unverified_allergens` is empty on public catalog because no avoided-allergen context is applied. Detail enumerates all 14 known/unknown claims. Evidence storage and an internal verified-ingestion boundary are implemented; real restaurant declarations and ingestion UI remain absent. No data were invented or seeded.
- No verified neighborhood table: neighborhoods returns an empty list; neighborhood fields, missing coordinates, hours and walk remain null. Query context currently returns 422 rather than being silently ignored. Routing belongs to slice 3.
- Unavailable legacy boolean does not establish sold-out versus seasonal-off: return unknown. Published current menus and ACTIVE products/restaurants only. Future/expired menus hidden using Europe/Bucharest calendar dates.
- Database updated_at/published_at do not prove verification: freshness remains unknown. Images are null until a variant-correct active image is linked. Existing /api still exposes legacy enrichment/photos unchanged.
- Adapter follows existing small-catalog repository reads; optimize bulk fetching/pagination before expanding catalog volume.

## Contracts and proposed defaults

`catalog-v1.openapi.yaml` (historical filename, version 1.1.0) is the delivered six-path/seven-operation contract, including sessions and preferences; `foodfinder-proposed.openapi.yaml` is the corrected full roadmap with implementation status markers. Planned routes are not promises of implementation. Fixes include closed preference response composition, complete OfferDetail example, precise decimals, pescatarian/no_red_meat and independent gluten restriction, required feedback key.

Session lifetime is now configurable with the requested 180-day default. Idempotency retention (24h), calibration size (8), recommendation count (3), walk/budget bounds and freshness thresholds remain proposed defaults for later slices, not definitive product requirements. Strict safety behavior must not be silently relaxed by a default.

## Verification

Slice 1: commit e22b525, 17 targeted tests on JDK 25/release 21.

Slice 2: full suite on downloaded local Java 21.0.12.1 and isolated PostgreSQL 17.10; V1–V10 applied from an empty cluster. Tests cover all existing catalog/admin/CSV behavior plus persistent sessions, owner isolation, expiry/renewal, cookie hashing/flags, CSRF, exact-origin CORS, admin separation, preference validation/idempotence, per-offer evidence invalidation, strict restriction combinations and immutable offer binding. Full run: **233 tests passed, 0 failures/errors/skips**. The later test-database mode hardening was separately checked with **10 passing guard/configuration/persistence tests**. Both contracts validate (47 draft examples, 15 implemented examples), and all seven actual HTTP responses match their schemas.

Reproduce with `bin/test_with_local_postgres.sh` (Java 21, Maven and PostgreSQL tools on PATH), then `python bin/validate_foodfinder_contract.py` using `bin/contract-requirements.txt`. The latter checks both OpenAPI structures, all examples and seven actual HTTP fixtures. Default `mvn test` still uses Testcontainers/PostgreSQL 16 when Docker is available. Docker was unavailable locally; browser/staging integration and the Docker image path are not claimed as tested.

See PERSONAL_API.md for exact frontend bootstrap, cookie and CSRF instructions and deployment configuration. No hosting changes. No live datasource was used.

## Next work

- Slice 3: consume StrictOfferFilter with visible candidates, search precedence/null clearing, diverse recommendations, verified geography and routing behavior. Missing recipe evidence will intentionally exclude restricted candidates.
- Slice 4: calibration records must use the same ownership/CSRF boundary and immutable offer identities; persist answers and explicit corrections without inferring dislike from not_tried.
- Slice 5: saves/feedback with mandatory idempotency, UI wiring and browser staging checks. Same-site food.treloc.com → api.food.treloc.com is the proposed configuration; Lovable preview is not implicitly compatible.
- Data work: real per-offer verification and an authorized ingestion path are needed before dietary recommendations can cover the actual catalog. Empty evidence tables are intentional.

## Stage 3 result

241 full-suite tests passed on Java 21/PostgreSQL 17 isolated cluster, V1–V11 from empty DB. Query/recommendations/context, strict filter integration, deterministic diversity and 503 mapping implemented. Contract and actual discovery response fixtures validated. See MVP_IMPLEMENTATION.md for the configurable pedestrian gateway and verified-geography requirements. No provider or geography was invented.

## Stage 4 result

245 full-suite tests passed, Java 21/PostgreSQL 17 isolated, V1–V12 from empty DB. Persistent calibration, neutral not_tried, immutable completion, recipe/profile change checks, owner isolation, corrections and recommendation ranking signals implemented. Both contracts and nine stage 3–4 HTTP fixtures validate. The catalog mock walking fixture was corrected to emit null, matching the actual service.

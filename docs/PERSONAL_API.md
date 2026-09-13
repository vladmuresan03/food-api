# Anonymous preferences and strict filtering (slice 2)

Implemented after e22b525 on codex/foodfinder-v1-catalog. Java/Spring/PostgreSQL only; no hosting changes, account requirement, production migration or seeded restaurant declarations.

## Delivered HTTP contract

The historical filename `catalog-v1.openapi.yaml` now describes all delivered routes, version 1.4.0: all 16 MVP paths / 20 operations, including catalog, discovery, calibration, saves and feedback. `foodfinder-proposed.openapi.yaml` remains the wider draft with planned routes marked. These later slices are now implemented; see MVP_IMPLEMENTATION.md for their behavior and external configuration.

1. Call POST /v1/session with `credentials: 'include'` and `X-FF-Client: 1`. Browser supplies Origin. The response supplies public session_id, created_at, expires_at, has_preferences, has_completed_calibration (from persisted completed sessions), and csrf_token. Cache-Control is no-store.
2. Cookie `ff_session` is random 256-bit bearer material, HttpOnly, Secure by default, SameSite=Lax, Path=/v1, host-only (no Domain). The public UUID is not accepted as a cookie or owner selector. Keep csrf_token in memory; reacquire it by POST /session after refresh.
3. GET /v1/me/preferences requires the cookie. PUT additionally requires `X-FF-CSRF: <csrf_token>` and an exact allowed Origin; use JSON and credentials included. The token is a synchronizer token bound to the anonymous session, not the admin CSRF token. Missing/wrong CSRF proof returns 403 csrf_failed. Rejected CORS requests can return framework 403 before the JSON handler. Missing/expired identity returns 401 no_session on private routes.
4. PUT fully replaces the profile. Missing fields reset to none/false/empty lists/strict/null; a read before editing helps preserve UI-hidden fields. Unknown fields (including owner_session_id), wrong types, normalized duplicate entries and unsupported diet/allergen codes return 422. Same normalized PUT preserves updated_at. A first empty PUT still establishes explicitly saved preferences.

Example PUT body:

```json
{"diet":"pescatarian","gluten_free":true,"avoided_ingredients":["ceapa"],"avoided_allergens":["lactate"],"allergen_policy":"strict","usual_budget_lei":"42.50","spice_preference":null}
```

Diet values: none, vegan, vegetarian, pescatarian, no_red_meat. Gluten is independent. Money remains an exact two-decimal RON string, with at most 10 integer digits (existing monetary storage scale); no float coercion. No new product budget limit is imposed. `spice_set=false` when spice_preference is null. Ingredient keys normalize Unicode NFKC, case and whitespace; no alias/synonym or diacritic inference. Allergen codes are the Romanian codes in the contract. Diet display labels can be localized by the UI.

## Security and configuration

Separate ordered security chain for /v1 is stateless with respect to Spring HttpSession: it neither consumes nor creates admin authentication/JSESSIONID. Existing /api and admin security retain their original chain. SQL sessions and preferences persist across process restarts. Only SHA-256 of the random bearer cookie is stored; CSRF token and public UUID cannot independently authorize requests. Every preferences query is bound to the resolved owner UUID. The shared owner guard returns 404 on mismatch for later private resources. No endpoint accepts arbitrary owner identifiers.

All unsafe /v1 requests require an exact allowed Origin. Bootstrap also requires the non-simple X-FF-Client header; subsequent private writes require the session-bound X-FF-CSRF token. This replaces Spring's HttpSession CSRF mechanism only on the anonymous chain. CORS runs before these checks; allowed preflight headers are Content-Type, X-FF-Client, X-FF-CSRF and Idempotency-Key. Cookie renewal and private responses do not use shared caches.

| Setting | Default | Meaning |
|---|---|---|
| FOODFINDER_PERSONAL_SESSION_TTL | 180d | Sliding lifetime, validated 1 minute–365 days; renewed by bootstrap/private use |
| FOODFINDER_PERSONAL_SECURE_COOKIE | true | Set false only for explicit loopback development |
| FOODFINDER_PERSONAL_ALLOWED_ORIGINS | empty | Comma-separated exact HTTPS origins; empty fails closed for browser writes |

Proposed deployment value is `https://food.treloc.com`, with API at `https://api.food.treloc.com`. This HTTPS topology is same-site but cross-origin, so use credentials included. The code does not change DNS, routing, TLS or hosting. An origin entry alone does not make `https://food-cluj.lovable.app` compatible with SameSite=Lax cross-site cookies. Test target browsers against a staging deployment before UI release. Wildcards, origin paths and insecure production origins are rejected at startup. HTTP localhost/127.0.0.1 origins require secure-cookie=false. Existing FOODFINDER_ALLOWED_ORIGINS continues to govern legacy /api; the personal allowlist is separate.

Expired rows cannot authenticate or be revived through personal endpoints. POST /session creates a new unrelated identity for expired/unknown bearer material. No account recovery is promised when a cookie is lost. Expired-row removal can use explicit maintenance of anonymous_session; foreign-key cascade removes its preferences. Automatic maintenance/rate limiting should be configured with deployment capacity requirements; no scheduled job or proxy change was introduced here.

Security reference used during implementation: [Spring Security servlet architecture](https://docs.spring.io/spring-security/reference/servlet/architecture.html), [CSRF](https://docs.spring.io/spring-security/reference/servlet/exploits/csrf.html), [per-chain CORS](https://docs.spring.io/spring-security/reference/7.0/servlet/integrations/cors.html).

## Offer-specific verified evidence

V10 adds empty offer_recipe_evidence / offer_verified_claim tables. OfferEvidenceStore.recordVerified is an internal ingestion boundary, not a public/admin write API in this slice. Callers must supply the fingerprint they verified, ingredient labels, partial/complete status, a real menu/restaurant/staff source, source reference, verification time and explicit claims. No evidence is inferred from the old DietaryClassifier or shared product ingredient list.

Fingerprint covers offer binding, product recipe-bearing fields, structured ingredient rows and offer spice level. Price/availability/sort order are excluded. A changed fingerprint makes the entire previous declaration unknown on read, including all diet/allergen claims; ingestion using an outdated fingerprint fails. Reading catalog evidence uses one repeatable-read snapshot. Source-reference provenance stays in storage; source and verified_at are exposed in the recipe/claim response. Existing freshness remains unknown because recipe verification does not establish that price/menu availability was checked.

Claims use kind allergen, diet or ingredient and status present/absent. For diet, present means explicitly verified suitable for that exact diet, absent means unsuitable; no cross-diet inference. Missing claims are always unknown. All claims in one declaration share its source and verification time; different-source aggregation is not implemented. Changes to an externally served recipe not reflected in local data require ingestion/reverification; the backend cannot detect them autonomously. No freshness expiry for evidence is silently invented.

StrictOfferFilter is a reusable internal service used by discovery/calibration. It unions saved and request restrictions, so request edits cannot clear profile restrictions. Only selected restrictions apply:

- Selected diet requires its positive verified claim; unknown/unsuitable excludes.
- Avoided ingredient requires its explicit absent claim. Even a complete ingredient list does not establish absence through string matching.
- Avoided allergen (including independent gluten) excludes present/unknown by default. Explicit **current-request** show_unverified admits unknown with unverifiedAllergens markers, never present. Saved allergen_policy alone cannot activate that exception.
- show_unverified never relaxes diets or avoided ingredients. No restrictions means incomplete evidence alone does not exclude an offer. Filtering does not check geographic/availability relevance; discovery must restrict its candidate set to visible offers first.

The review finding about admin retargeting is addressed: V10 rejects changing menu_id/product_id/restaurant_id on an existing menu_item, and the admin REST update returns 409 with a create-new-offer instruction before mutation. Price edits retain of_<id>. Delete/create intentionally yields a new identity. Catalog/admin have not been rewritten; the narrower retarget restriction is a deliberate compatibility change to prevent a saved reference becoming another dish.

## Reproducible checks

Default `mvn test` remains Testcontainers/PostgreSQL 16 and requires Docker. For machines with PostgreSQL tools but no Docker, `bin/test_with_local_postgres.sh` creates a fresh loopback cluster, runs the full suite with explicit datasource overrides and shuts down its own cluster. Test configuration checks local URLs before bean initialization; ordinary/default database port and non-test database names are rejected. Use a Java 21 JAVA_HOME and put Maven/PostgreSQL executables on PATH. No production datasource is consulted by this helper.

After tests, run `python bin/validate_foodfinder_contract.py` in an environment with PyYAML, jsonschema and openapi-spec-validator (versions in bin/contract-requirements.txt). This validates both contracts, embedded examples, four catalog HTTP fixtures plus real session/preferences/verified-offer responses. Contract fixtures contain ephemeral test credentials only and stay under ignored target/.

Local results for this slice are recorded in FOODFINDER_BACKLOG.md. Browser behavior and the Docker image path were not exercised; PostgreSQL persistence, migrations and complete Spring security chains were exercised locally.

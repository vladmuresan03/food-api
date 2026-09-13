# FoodFinder backend MVP stages 3–5

Worktree: food-api-v1-catalog, branch codex/foodfinder-v1-catalog. Main, live database and hosting are outside this implementation. Each stage has its own commit and full local Java 21/PostgreSQL verification.

## Discovery and geography (stage 3)

POST /v1/offers/query and /v1/recommendations are read-only discovery operations. Browser calls require an exact permitted Origin and X-FF-Client: 1, with optional credentials included. If a cookie is present but invalid/expired, return 401 instead of silently dropping saved restrictions. POST /session can establish a fresh identity. CSRF protection for private writes remains session-bound.

Context may omit origin for catalog browsing. Budget/walking context is overlaid by deterministic query interpretation, then explicit filter values; explicit null removes the corresponding earlier value. Saved diet/ingredient/allergen restrictions always apply through StrictOfferFilter. Only explicit current-request show_unverified relaxes unknown selected allergens. It never admits known-present allergens or relaxes unknown diets/avoided ingredients.

The parser supports literal ingredient/name terms, `sub N lei`, `picant`, diet codes and Romanian no-red-meat/gluten phrases. Text terms are matched in product names/descriptions or verified ingredient labels. It does not claim arbitrary natural-language understanding. Recommendations greedily prefer distinct dishes and locations; known spice and portion data contribute ranking against preferences/moods. Unknown texture/opening status cannot satisfy an explicit corresponding filter. No safety restriction is relaxed to fill the requested count. Missing evidence therefore legitimately produces an empty restricted result.

V11 adds empty verified_neighborhood and restaurant_neighborhood tables with source-reference/verification fields. There are no neighborhood seeds. Existing restaurant coordinates are retained; no coordinates are generated. The repository's deploy/compose/dependency configuration has no pedestrian routing provider. `foodfinder.routing.endpoint` is an optional trusted gateway URL; `foodfinder.routing.timeout-ms` defaults to 1500 (100–10000). Gateway request: `{origin:{lat,lng},destination:{lat,lng}}`; success must explicitly return `{mode:"walking",duration_seconds:number}`. Driving durations are rejected. Configure a real pedestrian provider/gateway before asserting route availability; no external service was deployed.

Without configuration, on timeout/provider failure or missing coordinates, walk.status is unavailable and walking time/meets_max_walk are null. A known straight-line distance is separately labelled, never converted into invented walking minutes. A strict max_walk_min excludes unknown routes. No origin means walk=null. Operator-supplied neighborhood identity is validated; unknown IDs return 422. UI can clear the walking limit to browse independently of routing.

Database connection/transaction-creation failures now produce the real 503 service_unavailable envelope both before controllers (anonymous cookie lookup) and inside API controllers. Integrity/validation/programming errors are not mislabeled service outages. No database error detail is exposed in this response.

Defaults remain configurable/product-scoped; recommendation default is foodfinder.discovery.recommendation-limit=3 (1–3). Existing /api, admin and import behavior is covered by the full regression suite. Stage 2's immutable offer binding remains enforced.

## Persistent calibration and corrections (stage 4)

V12 persists owner-scoped calibration sessions, presentation snapshots, answers and corrections. Defaults: foodfinder.calibration.item-limit=8 (1–8), foodfinder.calibration.ttl=24h. Resume returns the existing active session; restart/recalibrate abandon an active session only after a nonempty eligible replacement is available. Every selection uses the same strict filter and diverse candidates. A smaller eligible set stays smaller; zero eligible offers returns 422 no_eligible_items.

Answers reference immutable offer IDs and the recipe fingerprint actually presented. Repeated PUT/DELETE is idempotent; a changed/deleted recipe rejects new answers with 409 offer_changed. A changed explicit profile requires restart (409 calibration_preferences_changed). Session ownership is checked on every lookup; another owner receives 404. Expired active sessions return 410. Historical snapshots deliberately survive catalog deletion, rather than rebinding an answer to a new dish. Session completion locks the row and persists one immutable summary; repeats return that summary. Empty completion is rejected. `not_tried` counts as an answer but contributes no positive/negative taste signal.

Inference is deliberately narrow: liked offers with known spice yield a cautious spice indication. Cuisine/richness/exploration are not invented from missing metadata. GET/PATCH /me/taste persists explicit corrections separately; corrections survive later calibration and override inferred dimension values. The UI receives corrected flags and truthful signal counts. Recommendations use completed fingerprint-matching calibration votes and known/corrected dimensions as ranking signals only; they never override dietary restrictions. Session bootstrap now accurately reports has_completed_calibration.

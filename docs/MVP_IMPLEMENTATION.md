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

## Saves and feedback (stage 5)

V13 persists saves, feedback events and a separate idempotency ledger. All endpoints use the anonymous owner and existing origin/session-bound CSRF checks. Save PUT and DELETE are idempotent; a repeated PUT retains saved_at. Saved listings load current public catalog data when available. A deleted/withdrawn offer remains a clearly historical entry (`catalog_status: withdrawn`), with unknown availability and no current price, coordinates or allergen claims; it can still be removed. No history is silently rebound to another dish. The configurable save limit is foodfinder.personal.max-saves=100.

POST /v1/me/feedback requires Idempotency-Key (8–128 ASCII letters/digits or `._:-`). The canonical payload includes offer_id, type and normalized optional occurred_at. Future occurred_at is rejected; omit it to use server recording time. One owner lock serializes concurrent submissions. Same key and payload returns the original event with duplicate=true, even if the offer was later deleted. Different payload under an unexpired key returns 409 idempotency_conflict. Keys are scoped to the anonymous owner. Retention is foodfinder.feedback.idempotency-ttl=24h; after expiry the key may create a new event, while the prior event remains in history.

Saving, reading and choosing are not conflated: no feedback is created by a save/read. Only liked/disliked affect ranking; chosen/eaten alone do not imply liking. All taste votes are bounded ranking signals after strict filtering. Historical calibration/feedback fingerprints now include the verified declaration content as well as source recipe fields, so a change in per-offer claims or ingredients cannot silently reuse a prior vote.

## External configuration and handoff boundary

The backend routes of all five slices are delivered. UI implementation remains in the separate integration task; no parallel UI or hosting change was created. The intended HTTPS same-site UI/API origins still require deployment configuration and browser staging checks. A real pedestrian gateway and verified neighborhood/recipe data must be supplied by authorized operators for broad geographically/dietarily restricted results. No data ingestion, geographic routing deployment or restaurant verification is claimed here.

The routing gateway was tested against a local synthetic HTTP server: pedestrian success, rejected driving/negative duration, disabled configuration and connection failure. A genuine refused loopback PostgreSQL connection is tested to return HTTP 503 without internal connection details. No live database or routing credentials were used. Legacy /api/admin/CSV tests remain in every full-suite run.

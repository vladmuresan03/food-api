# FoodFinder backend delivery status

> **Program roadmap:** the next phases (catalog ingestion at scale, the AI/MCP surface, the
> national rollout) are tracked in [ROADMAP.md](ROADMAP.md). This document remains the record
> of the delivered backend slices.

**Deployment update, 14 September 2026:** MVP source c458358 is now deployed to https://api.food.treloc.com, healthy, with V1–V13 applied. See [production release record](DEPLOYMENT_2026-09-14.md). The implementation-stage notes below describe the original isolated delivery; deployment was authorized subsequently.

Branch: `codex/foodfinder-v1-catalog`. Worktree: `/Users/vladm/dev/projects/food-api-v1-catalog`.
Base: `2800c99`; main and the user's PDF-import/logo modifications remain untouched. No production access, deployment, hosting changes or live migrations.

| Slice | Status | Dependencies / result |
|---|---|---|
| 1. Contract and catalog adapter | Implemented, e22b525 | Existing Java catalog; exact decimal prices; stable offer binding; unknown data retained |
| 2. Anonymous sessions/preferences/strict filtering | Implemented, 8b74ced | SQL persistence, CSRF/CORS, strict selected restrictions, verified offer evidence |
| 3. Search and diverse recommendations | Implemented, 0da7fb2 | Filter precedence/null, strict profiles, configurable pedestrian gateway and verified geography; true DB-unavailable 503 |
| 4. Calibration and corrections | Implemented, 5914e03 | Owner-scoped snapshots/answers, neutral not_tried, immutable completion, corrected taste ranking |
| 5. Saves and feedback | Backend implemented, final stage commit | Idempotent saves, withdrawn-offer history, mandatory owner-scoped feedback deduplication; separate UI handoff ready |

## Final verification

- Stage 3: 241 full-suite tests passed.
- Stage 4: 245 full-suite tests passed.
- Final backend: **254 full-suite tests passed, 0 failures/errors/skips**, Java 21.0.12.1 and an isolated PostgreSQL 17.10 cluster, Flyway V1–V13 from an empty database.
- Both OpenAPI documents validate: 27 examples in the complete specification and 28 in the implementation document. **20 actual HTTP response fixtures** validate (4 catalog, 3 persistent profile/evidence, 13 discovery/calibration/saves/feedback).
- Includes concurrent feedback retry and calibration completion, owner isolation, CSRF/CORS, strict restriction precedence, recipe/provenance change invalidation, actual refused PostgreSQL connection → 503, pedestrian HTTP gateway behavior, legacy /api/admin/CSV regression tests.
- Docker/PostgreSQL 16 image path and deployed browser integration were not run. Default tests still use Testcontainers when Docker is available. All locally created PostgreSQL clusters are stopped by the test helper.

Reproduce: set Java 21 JAVA_HOME and Maven/PostgreSQL tools on PATH, run `bin/test_with_local_postgres.sh`, then `python bin/validate_foodfinder_contract.py` with `bin/contract-requirements.txt`. The helper creates a fresh loopback test cluster and never reuses an existing datasource.

## Current contract and documentation

`catalog-v1.openapi.yaml` is the historically named **complete implemented contract**, version 1.4.0: 16 paths / 20 operations. `foodfinder-proposed.openapi.yaml` now marks all MVP operations implemented. Examples are synthetic actual HTTP responses, not claimed production restaurant data. `MVP_IMPLEMENTATION.md` covers stages 3–5 and real external dependencies; `PERSONAL_API.md` describes bootstrap, owner identity and browser configuration.

Offer IDs remain menu_item identities. Rebinding an existing row to another menu/product/restaurant is forbidden; price updates retain identity. Historical calibration/feedback fingerprints include both source recipe data and the verified declarations shown. Saved unavailable offers are explicitly historical, not invented current catalog data. Money remains BigDecimal storage and exact two-decimal RON strings.

## External work still needed

1. Supply real verified offer recipes/claims and neighborhood mapping through an authorized ingestion process. Tables intentionally contain no fabricated restaurant data. Restricted queries may return empty while evidence is absent.
2. Configure a genuine pedestrian gateway for `foodfinder.routing.endpoint`; the repository did not contain a running routing service. Unconfigured/failed routing returns unavailable; a strict walking limit excludes it. No driving-time fallback is presented as walking.
3. Configure and verify UI `https://food.treloc.com` → API `https://api.food.treloc.com`, exact personal CORS origin, credentials and CSRF in a staging browser. Lovable cross-site preview is not implicitly compatible with SameSite=Lax.
4. Complete the separate UI integration task and obtain deployment authorization. No parallel UI was created here.

Search intentionally uses a documented deterministic parser, not an unrestricted language model. Unknown opening/texture metadata cannot satisfy explicit filters. Taste inference is limited to observed signals; no cuisine, nutrition or safety facts are invented. Dataset growth may require bulk query/routing optimization; current implementation follows the existing small-catalog read model.

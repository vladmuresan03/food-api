# Production deployment — 14 September 2026

API: https://api.food.treloc.com

- Portainer stack `foodfinder-api`, ID **175**, endpoint **3**. Historical scripts defaulting to stack 159 are stale: inspect the stack by name before using them.
- Deployed source: `c458358d3f65d34379128f73e3a688d93aa621b2`, branch `codex/foodfinder-v1-catalog` (pushed to GitHub). `main` was not merged or reset.
- Image: `foodfinder-api:mvp-c458358-20260914`.
- Image digest: `sha256:5144b5c1c87c8528cc20b0c3a56275e7481ffbedb6c1dab91664d54f290fb74e`.
- Image built on the existing Docker endpoint from the exact committed Dockerfile, pom.xml and src archive. No local secrets were uploaded in the build context.
- Previous image retained: `foodfinder-api:0.2.12`, digest `sha256:c5ea624e81c6db2beae7091eb7c158919882cec3170a092a2e55e7d6bfd4d634`.

## Database and readiness

Production is PostgreSQL 16 / PostGIS 3.4 in `postgres_foodfinder`; application database **foodfinder_spring**. Do not target the separate `foodfinder` database.

Before migration, a custom-format pg_dump was written in the persistent PostgreSQL data volume:
`/var/lib/postgresql/data/foodfinder-backups/mvp-c458358-20260914.dump` (179 KiB, permissions 0600). `pg_restore --list` succeeded (93 lines). This validates archive readability, not a full restore drill.

Flyway V1–V9 were already applied; V10–V13 applied successfully. After deployment the container reported **healthy**. Catalog counts before and after matched: **7 restaurants, 1,299 products, 1,347 offers**. Existing stack environment, media volume, networks and loopback-only port mapping were preserved.

`FOODFINDER_PERSONAL_ALLOWED_ORIGINS=https://food.treloc.com` was added. Secure session cookies remain enabled. Native clients must supply the documented Origin and X-FF-Client headers for discovery/session bootstrap; private writes also need the cookie and X-FF-CSRF. Do not assume the initial mobile client is already integrated. Lovable's cross-site preview has not been enabled for personal sessions.

## Public verification

All checks used TLS verification against api.food.treloc.com:

- Legacy restaurant list and v1 neighborhoods: HTTP 200.
- Recommendations with a 50.00 RON budget, no geographic restriction: 3 results, `state=ok`, each within budget.
- Selected offer detail: HTTP 200.
- Anonymous bootstrap, preferences, taste and saves: HTTP 200.
- Save → list → delete roundtrip: HTTP 200 and selected offer present in saved listing.
- Private write from an unapproved Origin: HTTP 403.
- The temporary smoke-test identity and its dependent data were deleted afterwards.

## Remaining integration work

Verified neighborhoods are currently empty. Verified offer-level recipe evidence and a real pedestrian gateway still need operator-supplied data/configuration. No unverified claims were invented. The web and mobile clients require end-to-end integration; publication alone does not switch them out of demo mode.

## Recovery

Retain the old image and backup. Re-selecting IMAGE_TAG=0.2.12 restores the prior application image while leaving additive V10–V13 tables present; this rollback was not exercised in production. A database restore is a separate deliberate recovery operation and must account for writes since the backup. Do not blindly run the older main-based deployment scripts: they do not contain the deployed MVP source.

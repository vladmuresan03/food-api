# FoodFinder program roadmap

**Status:** draft · **Date:** 2026-10-21 · **Branch:** `codex/foodfinder-v1-catalog`
**Scope:** AI-built restaurant catalog (Cluj-Napoca → Cluj county → Romania), AI-usable data surface, personal journal & feedback loop.

This roadmap covers the *program*, not one delivery slice. The backend slice is already
built and deployed (see [FOODFINDER_BACKLOG.md](FOODFINDER_BACKLOG.md)); what follows is the
data program and the AI surface that sits on top of it.

---

## 1. Where we are (verified 2026-10-21)

Facts, not aspirations. Sources: live API probes, repo inspection, catalog artifacts.

| Asset | State | Source |
|---|---|---|
| Backend catalog API | Live, `V1–V13` applied, 254 tests green | `food-api` @ `be568f4`, deployed to `api.food.treloc.com` |
| Live catalog size | **7 restaurants, 20 products**, 3 menus (Jaxx) | `GET https://food.treloc.com/api/restaurants` |
| Cluj-Napoca discovery | **509 unique locations** (478 brands), 438 with address, 149 with website, 268 with real Maps `place_id` | `foodfinder-menu-research/catalog-discovery/catalog.json` |
| Discovery provenance | `sources[]` (url + evidence + checked_at) on every record, `confidence` high/medium/low | same |
| Discovery coordinates | **0 / 509** have lat/lng (correctly not invented) | same |
| Discovery menus | **0 / 509** have `menu_url` — out of scope for the discovery task | same |
| Ingestion pipeline | discover → fetch (static + Playwright fallback) → normalize (`SourceDocument`, `contentHash`) → extract | `foodfinder-poc` (`foodfinder_ingest/`, `foodfinder_vision/`) |
| Staging schema | `ingestion_run`, `extraction_run`, `evidence`, `review_batch`, `review_decision`, `menu_version`, `dish_offer_version` | `foodfinder-poc/db/migrations/001_m1_core.sql` |
| Structured import path | CSV, atomic, upsert by natural key, dry-run, audited in `csv_import_log`; bundle zip endpoint | `docs/csv-contract.md`, `admin/BundleImporter.java` |
| Personal / feedback API | anonymous sessions, preferences, calibration, `taste_correction`, `saved_offer`, `feedback_event` + idempotency | `V10–V13` |
| Journal app | Kotlin Multiplatform, offline-first, private, photo contribution flow | `foodfinder-mobile` |
| MCP / AI surface | **none** — zero MCP references in the codebase, no LLM in the Spring runtime | repo-wide grep |
| Spring↔POC bridge | **none** — two Postgres databases with overlapping models and no transfer path | `foodfinder-poc/db/postgres.py`, `DATABASE_URL` |

**The gap in one line:** the machine that *discovers* restaurants is not connected to the
machine that *serves* them, and the menus — the actual product — do not exist yet.

### 1.1 Repo layout

This program spans five repositories. Know where each piece lives before touching anything.

| Repo | Role | Branch / notes |
|---|---|---|
| `food-api` | **root repo.** Spring Boot serving API | `main` — carries uncommitted user WIP (`bin/import_bigbelly_pdf.py`, `stiriscurte-logo-ident/`); do not sweep it into a commit |
| `food-api-v1-catalog` | worktree → catalog v1 + personal/feedback + admin + CSV import | `codex/foodfinder-v1-catalog` — **this is where the backend work continues**; V1–V13 live here |
| `food-api-journal` | worktree → journal associations | `codex/food-journal-associations` |
| `foodfinder-poc` | Python ingest pipeline + staging DB | not a git repo — stage carefully, it has no history to recover from |
| `foodfinder-menu-research` | discovery catalog + menu batches + OCR | not a git repo; `catalog-discovery/` holds the 509 locations |
| `foodfinder-mobile` | Kotlin Multiplatform journal app | the consumer app |
| `food-crawler` | Google Maps photo crawler | separate, photos only |

`food-api-v1-catalog`, `food-api-journal` and `food-api` are worktrees of one git repository
(`food-api/.git/worktrees/…`). A commit in one worktree is a commit in the shared repo —
branches are separate, the object store is not.

---

## 2. Goal and non-goals

**Goal.** A catalog where an AI can populate it, an AI can *read* it with confidence, and a
person can correct it — for Cluj-Napoca first, then the county, then Romania.

**Non-goals (explicit, so they stop being re-litigated):**

- No new consumer app. `foodfinder-mobile` is the app; it stays offline-first.
- No LLM in the request path of the Spring API. Extraction is an offline batch job.
  Search stays a deterministic parser, as the backlog already mandates.
- No new database, no migration off PostgreSQL 17, no Mongo, no vector store as primary.
- No fabricated facts. Unknown stays unknown. No inferred ratings, no invented coordinates,
  no invented neighborhood seeds, no dietary claims without allergen evidence.
- No scraping behind logins, no CAPTCHA circumvention.

---

## 3. Architecture decisions

### AD-1 — Two databases, explicit roles, one audited bridge

| | Staging (POC) | Serving (Spring) |
|---|---|---|
| DB | `foodfinder_poc` | `foodfinder_spring` |
| Holds | raw snapshots, extraction runs, evidence, review decisions, versions | restaurants, menus, products, menu items, photos, personal data |
| Written by | Python batch runner | CSV bundle importer / admin API |
| Read by | reviewers, runner | API, MCP, app |

Transfer happens **only** through the CSV bundle path, because it is atomic, dry-runnable,
upsert-idempotent and leaves an audit row. A direct POC→Spring DB write would bypass every
one of those properties.

*Rejected:* direct Postgres replication between the two DBs (no review gate, no atomicity,
two schema authorities drift immediately); a message queue between them (no consumer exists,
and the volume does not justify it).

### AD-2 — Extraction output is a claim, not a fact

Anything an LLM produced is a **claim** with an evidence trail: source URL, excerpt, content
hash, retrieval timestamp, extractor version, confidence, review state. It becomes a fact
only when promoted through review. Manual corrections are claims too — they just carry a
human author.

This is already modelled in the staging schema (`evidence`, `review_batch`, `review_decision`).
It is **not** modelled in Spring, and that is the single most important schema gap (§7, V14).

### AD-3 — The city pack is the unit of rollout

The pipeline code does not change per city. What changes is a declarative pack: boundaries,
neighborhoods, categories, and — critically — **the source registry for that city**.

```
city_pack/<city>/
  scope.json        boundary, municipalities, neighborhoods, categories, targets
  sources.json      the source registry for this city (see §5)
  exclusions.json   out-of-scope municipalities and reasons
  status.json       progress, coverage, gaps
```

Cluj's registry is Overpass + bear.menu + official sites + local directories. Bucharest's
will not be the same. If the pack abstraction is not built first, "Romania" degenerates into
40 cities × hand-run LLM sessions — unmaintainable and unresumable.

### AD-4 — The MCP server lives inside the Spring process

An MCP server that adapts the same JPA repositories the API already uses. One deployment,
one auth story, one schema. Tools are projections of existing services, so a schema change
breaks the MCP surface at compile time rather than silently.

*Rejected:* a separate Python MCP service (second auth surface, second deployment, HTTP hop,
and it would need to re-implement every query the API already has).

### AD-5 — Publish gate stays human-by-default

`DRAFT → ACTIVE → PUBLISHED` remains the ladder, and AI proposes while a human (or a
reviewed batch signed off by a human) promotes. The discovery catalog already models
`discovered` / `needs_review`; that vocabulary carries over unchanged.

---

## 4. The pipeline

```
city_pack/scope.json
   │
   ├─(1) DISCOVERY ──────────► catalog.json      {location_key, brand, address, cuisine,
   │      llm + sources                        neighborhood, website, maps, sources[],
   │                                            confidence, status}
   │
   ├─(2) MENU RESOLUTION ────► menu_queue.csv    {location_key, candidate_url, score,
   │      discover_menu_sources()               reasons[], source_type}
   │
   ├─(3) FETCH ──────────────► snapshot store    {contentHash, finalUrl, redirectChain,
   │      static + Playwright                  text/blocks/pages, retrievedAt}
   │      cached by contentHash
   │
   ├─(4) EXTRACT ────────────► extracted_menu_item + evidence   (staging DB)
   │      LLM + validators
   │
   ├─(5) REVIEW ─────────────► review_decision   (staging DB)
   │      human / batch sign-off
   │
   ├─(6) PUBLISH ────────────► CSV bundle ──► Spring DB (DRAFT) ──► gate ──► PUBLISHED
```

**Idempotency.** Every stage is keyed by content hash. Re-running discovery is a no-op for
known locations; re-fetching an unchanged page reuses the snapshot; re-extracting an unchanged
snapshot produces the same claim and does not create a duplicate. This is what makes a
national rollout resumable after a crash or a source change.

**Cost control.** Snapshots are cached and content-addressed, so a source is fetched once
per change, not once per restaurant. Extraction is per-source, not per-restaurant, where a
brand serves a shared menu PDF.

---

## 5. City pack spec

### `scope.json`

```json
{
  "city_key": "cluj-napoca",
  "display_name": "Cluj-Napoca",
  "country": "RO",
  "county": "Cluj",
  "municipalities": ["Cluj-Napoca"],
  "neighborhoods": ["Centru", "Gheorgheni", "Zorilor", "Grigorescu"],
  "categories": ["restaurant", "bistro", "pizzeria", "fast_food", "grill", "cantina", "cafe"],
  "targets": { "locations": 500, "menus": 150 },
  "boundary": { "type": "Polygon", "coordinates": [] }
}
```

### `sources.json`

Per-city source registry. Each entry declares how to query it and what it is good for.

```json
{
  "sources": [
    { "key": "osm-overpass", "kind": "query", "endpoint": "https://overpass-api.de/api/interpreter",
      "template": "file://sources/overpass-locations.txt", "yields": "locations",
      "notes": "Free, high coverage of addresses, no menu URLs." },
    { "key": "bear-menu", "kind": "directory", "base": "https://bear.menu", "yields": "locations",
      "notes": "Cluj-specific. Supplies place_id and cuisine." },
    { "key": "official-site", "kind": "crawl", "root": "official_website", "yields": "menu_urls",
      "notes": "149/509 locations. Exclude social hosts — see F1." }
  ],
  "excluded_hosts": ["facebook.com", "instagram.com"]
}
```

The `excluded_hosts` list is not cosmetic. Discovery filled `official_website` with
Facebook pages in a large share of the 149 (the first record's "official website" is
`facebook.com/1568Bistro/`). A Facebook page is a login-walled, JS-heavy page; the fetcher
will not get a menu out of it. Those locations need a different path (aggregator, or manual
capture), and the pack must say so explicitly rather than sending them down the crawl.

---

## 6. Phases

### F0 — Land the 509 locations (unblock everything)

**Why first:** production serves 7 restaurants while a verified 509-location catalog sits on
disk. Every later phase assumes the locations exist in the database.

**Deliverables**

1. `foodfinder-menu-research/catalog-discovery/tools/export_csv.py` — deterministic converter
   (no LLM) producing `restaurants.csv` per the CSV contract.
2. Mapping: `restaurant_key` ← `location_key`; `name` ← `location_name` (509/509 present);
   `website_url` ← `official_website`; `address_line` ← `physical_address` (null for 71);
   `city` ← `locality`; `latitude`/`longitude` ← **null for all 509** (the CSV requires both
   or neither); `status` ← `DRAFT`.
3. Slug repair for the 2 non-conforming keys: `cafe-bulgakov-strada-inocențiu-micu-klein-17`
   (diacritics) and `varzarie-bulevardul-er oilor-37` (space). Slugify + assert uniqueness
   across all 509 after repair.
4. Reconcile against the 7 live restaurants. The catalog includes Jaxx, Tortelli, Roata and
   Roata Făget under their own keys; the live DB uses different keys (`jaxx`,
   `big-belly-fabricii`). Match by normalized name + address, unify keys, and **do not**
   create duplicates.
5. Dry-run import, then commit import, then verify.

**Acceptance**

- `POST /admin/api/csv/restaurants?dryRun=true` reports 509 rows, 0 errors.
- After commit: 509 `DRAFT` rows exist; the 7 pre-existing `ACTIVE` rows are unchanged and
  not duplicated.
- `GET /api/restaurants` still returns exactly the 7 `ACTIVE` rows — the public surface is
  unchanged by an import of DRAFT rows. This is the regression test.
- `csv_import_log` has one `OK` row for the run.

**Risk:** the 71 locations with no address, and the key reconciliation with the live 7, are
where this will fail first. Do the reconciliation as a separate, reviewable step.

### F1 — Menu source resolution (produce the work queue)

**Deliverable:** `discover_menu_sources()` from `foodfinder-poc` run over every location that
has a fetchable source, emitting `menu_queue.csv`:
`location_key, candidate_url, score, reasons[], source_type, http_status, content_type`.

**Rules**

- Aggregator-hosted menus that are explicitly linked by the restaurant are valid official
  sources — a different domain is not disqualifying.
- A 200 response is not evidence of a menu. The candidate must contain dishes/prices.
- Locations whose only source is an excluded host go to `no_menu_source` with an explicit
  reason, not silently dropped.

**Acceptance**

- Every one of the 509 locations has an explicit outcome: `resolved` (with candidate URL) or
  `no_menu_source` (with reason). No silent omissions.
- `reasons[]` is non-empty for every candidate — the score must be explainable.

### F2 — Batch runner

**Deliverable:** `foodfinder-poc` gains `foodfinder_runner/` with a resumable,
queue-driven runner over a city pack. Stages F2a–F2d from §4, with snapshots cached by
content hash.

**Acceptance**

- Killing the runner mid-city and restarting changes no outcome and creates no duplicate
  claim.
- Every extracted dish row carries an `evidence` row (URL, excerpt, content hash,
  retrieved_at, extractor version).
- Cost per location is measured and recorded in `ingestion_run` (LLM tokens, fetches,
  snapshots reused).

### F3 — Review and publish bridge

**Deliverable:** the missing transfer path from staging to serving. Reviewed extractions
are exported as a CSV bundle (restaurants → menus → products → menu-items, key order
respected) and imported through `POST /admin/api/csv/bundle`.

**Acceptance**

- A reviewed batch produces a bundle that imports atomically; one bad row aborts the whole
  bundle with a row-level error report.
- The same bundle imported twice produces `unchanged`, not duplicate rows.
- Every published `menu_item` traces back to an `evidence` row.

**Guardrail (from this codebase):** do **not** import `product_ingredient` rows without
allergen codes. `DietaryClassifier` derives `is_vegan` from the *absence* of animal
allergens, so ingredients without `allergen_code` make every product vegan, vegetarian and
gluten-free. With no allergen data, ingredients stay inside `product.description`.

### F4 — AI surface (MCP)

**Deliverable:** an MCP server in the Spring process over the existing services.

**Tools**

| Tool | Purpose | Access |
|---|---|---|
| `search_restaurants` | filter by city, neighborhood, cuisine, price, dietary | public |
| `get_restaurant` | full detail, sources, claim state | public |
| `get_menu` | menu with sections and prices, with claim state | public |
| `get_dish` | dish detail, allergens, dietary, evidence | public |
| `get_neighborhoods` | verified neighborhoods only | public |
| `recommend` | reuse the existing `/v1/recommendations` service | public |
| `report_correction` | submit a correction with evidence | owner token |
| `log_visit` | write a journal/taste event | owner token |

**Resources:** `catalog_snapshot` (JSON Lines of the published catalog) and a schema
reference resource.

**Acceptance**

- A third-party agent can answer "what can I eat for lunch in Gheorgheni under 40 lei that
  is vegan" without writing SQL.
- Unknown dietary facts read as `unknown`, never as `false`.
- Correction and visit tools require owner identity and are scoped to the owner, reusing the
  existing personal-API owner model.

### F5 — Feedback and journal loop

The journal is the only proprietary dataset in this program. Extraction is a commodity; a
taste graph is not.

**Deliverables**

1. `correction` table: subject (type + key), field, claimed value, evidence, review state,
   author. Approved corrections become new claims — they never silently overwrite.
2. Voluntary sync of journal entries to `visit` / `taste_event` (owner-scoped, opt-in). The
   app stays offline-first and local by default; sync is an explicit user action.
3. A moderation queue in admin for corrections and photo contributions.
4. Derived signals: repeated visits ⇒ restaurant plausibly active; "I ate X at Y" ⇒ a
   product↔journal link; frequency ⇒ a personal ranking that is *observed*, not inferred.

**Acceptance**

- A correction to a price creates a new claim and a review item; the old claim is retained
  as superseded.
- No journal content is visible to another owner, and nothing leaves the device without an
  explicit action.

### F6 — National rollout

Order: **Cluj-Napoca → Cluj county → București → Iași → Timișoara → Brașov → Constanța →
Craiova → Ploiești → Sibiu → Oradea → Baia Mare → Galați → Brăila → Târgu Mureș → Suceava →
Botoșani → Piatra Neamț → Arad → Satu Mare → Drobeta → Râmnicu Vâlcea → Târgoviște.**

Recommendation: do **not** grind through the county before testing the pack abstraction on a
second, structurally different city. Run București early — it is the largest market and the
hardest source problem — while the pack machinery is still cheap to change.

Marginal cost per additional city ≈ one pack file + one LLM discovery run + one extraction
run. Engineering per additional city ≈ hours, not days. That ratio only holds if the pack
abstraction is real.

---

## 7. Schema changes

### V14 — catalog attributes and provenance (Spring, `foodfinder_spring`)

```sql
-- Discovery attributes that currently have nowhere to live.
ALTER TABLE restaurant
    ADD COLUMN brand_key        VARCHAR(120),
    ADD COLUMN brand_name       VARCHAR(200),
    ADD COLUMN category         VARCHAR(60),
    ADD COLUMN cuisine          VARCHAR(250),   -- comma-separated, app-layer allowlist
    ADD COLUMN maps_url         TEXT,
    ADD COLUMN maps_place_id    VARCHAR(120),
    ADD COLUMN maps_link_type   VARCHAR(20) CHECK (maps_link_type IN ('place','search')),
    ADD COLUMN operating_status VARCHAR(20) CHECK (operating_status IN ('active','unknown')),
    ADD COLUMN confidence       VARCHAR(10)  CHECK (confidence IN ('high','medium','low')),
    ADD COLUMN notes            TEXT;

-- Per-location source trail carried over from discovery.
CREATE TABLE restaurant_source (
    id             BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    restaurant_id  BIGINT NOT NULL REFERENCES restaurant(id) ON DELETE CASCADE,
    url            TEXT NOT NULL,
    evidence       TEXT,
    checked_at     DATE,
    source_kind    VARCHAR(40)
);

-- Unverified neighborhood labels. Deliberately SEPARATE from verified_neighborhood,
-- which V11 defines as operator-supplied with coordinates and a source reference.
-- A source label is not a verified neighborhood.
CREATE TABLE restaurant_neighborhood_label (
    restaurant_id  BIGINT NOT NULL REFERENCES restaurant(id) ON DELETE CASCADE,
    label          VARCHAR(120) NOT NULL,
    source_url     TEXT,
    PRIMARY KEY (restaurant_id, label)
);

-- Claims: the unit of provenance. Every AI-derived or human-corrected value is a claim.
CREATE TABLE data_claim (
    id             BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    subject_type   VARCHAR(40) NOT NULL,   -- restaurant | menu | product | menu_item
    subject_key    VARCHAR(160) NOT NULL,
    field          VARCHAR(60) NOT NULL,
    value          TEXT,
    source_url     TEXT,
    source_excerpt TEXT,
    content_hash   VARCHAR(64),
    retrieved_at   TIMESTAMPTZ,
    extractor      VARCHAR(60),
    confidence     NUMERIC(4,3),
    review_state   VARCHAR(20) NOT NULL DEFAULT 'claimed'
                   CHECK (review_state IN ('claimed','approved','rejected','superseded')),
    author         VARCHAR(120),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

`data_claim` is the answer to "how do I trust this". A published price carries the URL it
came from, the excerpt it was read from, the hash of the page, when it was fetched, which
model read it, how confident it was, and who approved it.

### V15 — correction and visit tables (with F5)

`correction` (subject, field, claimed value, evidence, review state) and `visit` /
`taste_event` (owner-scoped journal sync), reusing the `feedback_event` idempotency model
from V13.

### CSV contract extension

`restaurants.csv` gains the new attribute columns; all are optional, so existing bundles stay
valid. The importer's rule stays "unknown headers are rejected" — so the contract, the
importer and the exporter move together.

---

## 8. Open decisions

| # | Decision | Recommendation |
|---|---|---|
| 1 | Where does the batch runner live — in `foodfinder-poc` or a new repo? | `foodfinder-poc`. The ingest/vision code is already there and Python has the better LLM/OCR ecosystem. New repo only if it becomes a deployable service. |
| 2 | Who publishes — a human per batch, or an auto-gate? | Human per batch for v1. Auto-gate only for rows whose source is an official site, the extraction is unambiguous, and confidence is high. |
| 3 | Do we spend on Google Places API for national coverage? | Not yet. Overpass + bear.menu + official sites are free and cover Cluj well. Revisit when a city's pack yields <60% location coverage. |
| 4 | MCP in Spring (Java) vs a separate service? | In Spring — AD-4. |
| 5 | Do unverified neighborhood labels become verified ones? | No automatic promotion. Operator review, then insert into `verified_neighborhood` with coordinates and a source reference, exactly as V11 intends. |
| 6 | Journal sync: opt-in or default? | Opt-in, explicitly. The app's current privacy promise is local-only and should not be broken by a backend feature. |

---

## 9. Known traps in this codebase

- **Dietary inference from absent data.** `DietaryClassifier` derives vegan/vegetarian/
  gluten-free from ingredient absence. Ingredients without allergen codes ⇒ everything is
  vegan. (F3 guardrail.)
- **Geography is not a neighborhood.** `verified_neighborhood` requires lat/lng and a source
  reference. Source labels go in a separate table. (V14.)
- **Social hosts are not menus.** Facebook/Instagram pages will not yield a menu to the
  fetcher. They need an aggregator path or manual capture, and the pack must say so.
- **`git add` stages unrelated work.** The `main` worktree carries a modified
  `bin/import_bigbelly_pdf.py` and an untracked `stiriscurte-logo-ident/`. Neither belongs
  in a program commit. Check `git status` before staging, always.
- **Two databases, two schema authorities.** Flyway owns `foodfinder_spring`; the Python
  migrations own `foodfinder_poc`. Do not let them overlap in table ownership.

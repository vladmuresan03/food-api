# Journal photo associations and contributions

> **Production update, 1 November 2026:** photo contributions are now enabled on `https://api.food.treloc.com`. The deployment uses the exact previous production revision plus the journal changes. See [activation, verification and recovery](JOURNAL_ACTIVATION_2026-11-01.md).

The mobile journal stays on the device. Looking up a restaurant/product does
not upload the journal. A contribution is one explicitly selected photo plus
the restaurant, optional product, declared dish name and visit date. Journal
title, private note, mood, device coordinates and gallery path are not accepted.

The actual Spring API catalog already has restaurant → photo → optional product
relations, including a composite FK enforcing the same restaurant. This feature
adds the missing contributor and review lifecycle. It does not use the older
Python POC's prototype bindings.

## Public and owner contract

All IDs below are strings. `locationId` is the existing `restaurant_key`, and
`dishId` is the existing `product_key`. The current backend models one physical
place per restaurant; a separate branch/location identity is not introduced.

| Method and path | Result |
| --- | --- |
| `GET /api/journal/capabilities` | `{contractVersion:1, contributionsEnabled:boolean}` |
| `GET /api/journal/catalog/locations` | Array of `{id,restaurantId,name,address,latitude,longitude}` |
| `GET /api/journal/catalog/locations/{id}/dishes` | Array of `{id,locationId,name,description,price,currency,available,offerVersionId}` |
| `POST /api/journal/contributions` | Create (201) or exact retry (200), using the body below |
| `GET /api/journal/contributions/{id}` | Owner's current contribution status |
| `DELETE /api/journal/contributions/{id}` | Idempotent permanent withdrawal; returns status |
| `GET /api/journal/catalog/locations/{id}/photos?dishId=...&limit=100&offset=0` | Approved contributions only; product filter optional |
| `GET /api/journal/photos/{id}.jpg` | Approved photo only, `private, no-store` |

`price` is a decimal string or null. `available` considers product status,
published menu status and the menu validity dates. `offerVersionId` is null:
the existing catalog has mutable menu items, not immutable historical offers.
Only active restaurants and publicly published products appear in the lookup.

POST body (one JPEG per request):

```json
{
  "id": "d33d4272-76b2-4c6f-a6fa-e366dc4e5f22",
  "locationId": "restaurant-key",
  "dishId": "product-key-or-null",
  "declaredDishName": "What the user called the dish",
  "visitedOn": "2026-09-22",
  "imageBase64": "BASE64_JPEG",
  "consent": true
}
```

Use JSON null for `dishId` when associating only with the restaurant. The name
may be empty. Unknown POST fields are rejected, including private journal notes.
JPEGs are limited to 5 MiB and 16 megapixels; the entire JSON body is capped
before deserialization, including requests without a Content-Length. The server
re-encodes pixel data to at most 1600 px, removing EXIF/GPS/comments. Native
clients must flatten orientation before sending.

POST, owner GET and DELETE require `Authorization: Bearer <owner-capability>`.
The client generates a cryptographically random token per contribution (32–128
URL-safe alphanumeric, underscore or hyphen characters) and saves it locally
before sending. The server stores only its SHA-256 hash. The UUID alone is not
authorization. Reusing the UUID with different content returns 409; a different
owner gets 404. Exact retries never create another photo or republish a withdrawn
one. Owner status and withdrawal remain available while new uploads are disabled.

Owner responses contain `id`, `status` (`pending`, `approved`, `rejected`,
`withdrawn`), `locationId`, optional `dishId`/`dishName`, `declaredDishName`,
`visitedOn`, `reviewNote`, optional `imageUrl` and `verification`. The declared
name is preserved; the reviewed association is separate. Public lists omit
review notes. `verification` is `reviewer_confirmed` only for approved records.

## Administration

`/admin/journal` uses the existing admin login. New journal admin POSTs require
the session's CSRF header/token even though older legacy admin APIs do not.
The authenticated principal supplies the reviewer identity.

- `GET /admin/api/journal/contributions?status=pending&limit=100&offset=0`
- `GET /admin/api/journal/contributions/{id}/image.jpg`
- `POST /admin/api/journal/contributions/{id}/review`

The admin list is an array. It adds `locationName`, `claimedDishId`,
`claimedDishName`, `createdAt`, `reviewer` and `revision` to the status data;
`imageUrl` points at the authenticated review image route. Status may also be
`approved`, `rejected` or `withdrawn` when explicitly requested.

```json
{
  "decision": "approve",
  "dishId": null,
  "reason": "Optional review note",
  "expectedRevision": 0
}
```

Null/omitted dishId approves restaurant-only. Rejection requires a nonblank
reason, at most 1000 characters. Approval/rejection can be corrected later;
each changed decision adds an audit row and increments revision. Stale competing
edits return 409; an identical already-applied decision is an idempotent success.
Withdrawal increments revision, deletes stored bytes and is terminal. A racing
review cannot republish a withdrawal. Generic photo uploads/edits and CSV import
cannot create or modify journal contributions outside this workflow. Normal catalog CSV exports omit journal-managed photos so export/import remains usable; the contribution records and bytes remain in their separate journal storage.

## Persistence and rollout

This change extends the deployed codex/foodfinder-v1-catalog baseline (be568f4), preserving existing /v1 features and migrations V1–V13.

Migration V14__journal_contributions.sql adds `journal_photo_submission` and `journal_photo_review`
and extends `photo.source_type` with `USER_CONTRIBUTED`. Canonical photos stay
ARCHIVED until approved. Restaurant-only approval leaves product_id null. JPEG
bytes are stored transactionally in PostgreSQL for this bounded MVP; both the
new image route and existing `/api/photos/{photoKey}/content` and `/thumbnail`
check approval and use no-store. A public URL is never emitted while pending.

Uploads are **off by default**:

| Setting | Default |
| --- | --- |
| `FOODFINDER_JOURNAL_CONTRIBUTIONS_ENABLED` | `false` |
| `FOODFINDER_JOURNAL_MAX_PENDING` | `500` |
| `FOODFINDER_JOURNAL_MAX_STORED_BYTES` | `536870912` (512 MiB) |

Admission checks are serialized across API instances with a PostgreSQL advisory
transaction lock. The byte cap includes retained approved/rejected photos;
withdrawal frees their bytes. Exact retries are exempt from new-upload admission.
Capacity exhaustion returns 503 and must not erase the client's local draft.
Production enablement should retain the deployment's request-rate limits; this
change does not guess a trusted proxy/client-IP policy. No deployment, automatic
upload or AI recognition is part of this implementation.

Losing the local owner token also loses self-service withdrawal access; no account
recovery/synchronization is added. Admin rejection can still remove publication.
Restaurant and product names are snapshotted so catalog edits do not rewrite
the original claim or the local journal.

## Verification

The journal tests cover real PostgreSQL persistence and canonical photo relations,
private-by-default serving, explicit consent, same-restaurant validation,
idempotency/content conflicts, token isolation, moderation revisions, owner
withdrawal, CSRF, protected CSV paths, storage caps, metadata removal, bounded
bodies, and independent concurrent transactions. Run the complete suite with the
repository's `bin/test_with_local_postgres.sh` for an isolated temporary cluster,
or the existing Testcontainers setup when Docker is available.

Validated locally against the deployed baseline: **275 tests passed**, including 18 new journal tests, using the isolated PostgreSQL runner. No production migration or deployment was performed.

Final verification on 22 September 2026: all 275 backend tests passed (18 new journal tests), with no failures or skipped tests. The packaged application was also exercised over real HTTP against an isolated local PostgreSQL cluster. Browser QA covered sign-in, restaurant-only approval, product approval and the approved filter. Owner withdrawal removed the photo from the public list, and both public image routes returned 404. These checks used synthetic test data and did not change production.

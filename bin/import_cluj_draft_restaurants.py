#!/usr/bin/env python3
"""Convert reviewed Cluj restaurant discovery JSON into a food-api DRAFT CSV
and import it safely via /admin/api/csv/restaurants.

Safety invariants:
  * Only imports rows with status == "discovered", confidence == "high", and
    a non-empty physical_address.
  * Forces status = DRAFT so no menu-less venues pollute the public mobile app.
  * Checks existing restaurants on the target API (both ACTIVE and DRAFT) and
    skips any key or brand/name overlap so existing venues are NEVER modified
    or duplicated.
  * Always runs a server-side dryRun=true validation before any real write.
"""
from __future__ import annotations

import argparse
import base64
import csv
import io
import json
import os
import re
import subprocess
import sys
import unicodedata
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

DEFAULT_INPUT = Path(
    "/Users/vladm/dev/projects/foodfinder-menu-research/catalog-discovery/review/catalog-reviewed.json"
)
DEFAULT_OUT = Path("/Users/vladm/dev/projects/food-api/data/cluj-draft-restaurants.csv")
DEFAULT_BASE = "https://api.food.treloc.com"
OP_SECRET = Path("/Users/vladm/dev/projects/food-api/bin/op-secret.sh")

CSV_HEADERS = [
    "restaurant_key",
    "name",
    "website_url",
    "address_line",
    "city",
    "latitude",
    "longitude",
    "status",
]
SLUG_RE = re.compile(r"^[a-z0-9]+(?:-[a-z0-9]+)*$")
NON_SLUG_RE = re.compile(r"[^a-z0-9]+")

# Brand tokens for the 7 live restaurants already present with custom keys
# (e.g. big-belly-fabricii, big-belly-manastur, jaxx, my-thai, nobori,
# roata-faget, tortelli) so we never create duplicate DRAFT records for them.
EXISTING_BRAND_TOKENS = {
    "big-belly",
    "jaxx",
    "my-thai",
    "mythai",
    "nobori",
    "roata",
    "tortelli",
}


def ascii_slug(value: str, max_len: int = 120) -> str:
    folded = unicodedata.normalize("NFKD", value).encode("ascii", "ignore").decode("ascii")
    slug = NON_SLUG_RE.sub("-", folded.lower()).strip("-")
    if len(slug) > max_len:
        slug = slug[:max_len].rstrip("-")
    return slug


def normalize_website(value: Any) -> str:
    if not isinstance(value, str):
        return ""
    url = value.strip()
    if not url:
        return ""
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme in ("http", "https") and parsed.netloc:
        return url
    return ""


def resolve_credentials() -> tuple[str, str]:
    user = os.environ.get("FOODFINDER_ADMIN_USERNAME", "").strip()
    password = os.environ.get("FOODFINDER_ADMIN_PASSWORD", "").strip()
    if user and password:
        return user, password
    if OP_SECRET.is_file():
        try:
            user = subprocess.check_output(
                [str(OP_SECRET), "get", "foodfinder-env", "FOODFINDER_ADMIN_USERNAME"],
                text=True,
                stderr=subprocess.DEVNULL,
            ).strip()
            password = subprocess.check_output(
                [str(OP_SECRET), "get", "foodfinder-env", "FOODFINDER_ADMIN_PASSWORD"],
                text=True,
                stderr=subprocess.DEVNULL,
            ).strip()
            if user and password:
                return user, password
        except subprocess.CalledProcessError:
            pass
    # Fall back to the existing local importer helper if configured on this machine.
    try:
        sys.path.insert(0, str(Path(__file__).resolve().parent))
        import import_from_scrape  # type: ignore

        if import_from_scrape.DEFAULT_USER and import_from_scrape.DEFAULT_PASSWORD:
            return import_from_scrape.DEFAULT_USER, import_from_scrape.DEFAULT_PASSWORD
    except Exception:
        pass
    raise RuntimeError(
        "Admin credentials not found in env (FOODFINDER_ADMIN_USERNAME/PASSWORD) or 1Password."
    )


def auth_header(user: str, password: str) -> str:
    token = base64.b64encode(f"{user}:{password}".encode("utf-8")).decode("ascii")
    return f"Basic {token}"


def fetch_existing_restaurants(base: str, user: str, password: str) -> list[dict[str, Any]]:
    req = urllib.request.Request(
        f"{base.rstrip('/')}/admin/api/restaurants",
        headers={"Authorization": auth_header(user, password), "Accept": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=20) as resp:
        return json.loads(resp.read().decode("utf-8"))


def post_restaurants_csv(
    base: str, csv_bytes: bytes, user: str, password: str, *, dry_run: bool
) -> dict[str, Any]:
    boundary = "----FoodFinderDraftImportBoundary7MA4YWxkTrZu0gW"
    body = io.BytesIO()
    body.write(f"--{boundary}\r\n".encode("ascii"))
    body.write(
        b'Content-Disposition: form-data; name="file"; filename="cluj-draft-restaurants.csv"\r\n'
    )
    body.write(b"Content-Type: text/csv; charset=utf-8\r\n\r\n")
    body.write(csv_bytes)
    body.write(f"\r\n--{boundary}--\r\n".encode("ascii"))

    qs = "dryRun=true" if dry_run else "dryRun=false"
    url = f"{base.rstrip('/')}/admin/api/csv/restaurants?{qs}"
    req = urllib.request.Request(
        url,
        data=body.getvalue(),
        method="POST",
        headers={
            "Authorization": auth_header(user, password),
            "Content-Type": f"multipart/form-data; boundary={boundary}",
            "Accept": "application/json",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"HTTP {exc.code} from {url}: {detail}") from exc


def build_rows(
    items: list[dict[str, Any]], existing: list[dict[str, Any]]
) -> tuple[list[dict[str, str]], dict[str, int], list[str]]:
    existing_keys = {str(r.get("restaurantKey") or r.get("key") or "") for r in existing}
    existing_names = {
        ascii_slug(str(r.get("name") or "")) for r in existing if r.get("name")
    }

    rows: list[dict[str, str]] = []
    seen_keys: set[str] = set()
    skipped_reasons: dict[str, int] = {
        "status_not_discovered": 0,
        "confidence_not_high": 0,
        "missing_address": 0,
        "overlap_existing": 0,
        "invalid_slug": 0,
    }
    overlap_notes: list[str] = []

    for item in items:
        if item.get("status") != "discovered":
            skipped_reasons["status_not_discovered"] += 1
            continue
        if item.get("confidence") != "high":
            skipped_reasons["confidence_not_high"] += 1
            continue

        address = str(item.get("physical_address") or "").strip()
        if not address:
            skipped_reasons["missing_address"] += 1
            continue

        raw_key = str(item.get("location_key") or "").strip()
        key = ascii_slug(raw_key, max_len=120)
        if not key or not SLUG_RE.fullmatch(key):
            skipped_reasons["invalid_slug"] += 1
            continue

        name = str(item.get("location_name") or item.get("brand_name") or "").strip()[:200]
        if not name:
            skipped_reasons["invalid_slug"] += 1
            continue

        brand_slug = ascii_slug(str(item.get("brand_key") or item.get("brand_name") or ""))
        name_slug = ascii_slug(name)
        is_overlap = (
            key in existing_keys
            or name_slug in existing_names
            or any(
                tok == brand_slug
                or tok in key.split("-")
                or key.startswith(f"{tok}-")
                or f"-{tok}-" in f"-{key}-"
                for tok in EXISTING_BRAND_TOKENS
            )
        )
        if is_overlap:
            skipped_reasons["overlap_existing"] += 1
            overlap_notes.append(f"{key} ({name} — {address})")
            continue

        if key in seen_keys:
            suffix = 2
            while f"{key[:115]}-{suffix}" in seen_keys:
                suffix += 1
            key = f"{key[:115]}-{suffix}"
        seen_keys.add(key)

        city = str(item.get("locality") or "Cluj-Napoca").strip()[:120] or "Cluj-Napoca"
        address_line = address if city.lower() in address.lower() else f"{address}, {city}"
        rows.append(
            {
                "restaurant_key": key,
                "name": name,
                "website_url": normalize_website(item.get("official_website")),
                "address_line": address_line,
                "city": city,
                "latitude": "",
                "longitude": "",
                "status": "DRAFT",
            }
        )

    rows.sort(key=lambda r: r["restaurant_key"])
    return rows, skipped_reasons, overlap_notes


def render_csv(rows: list[dict[str, str]]) -> bytes:
    buf = io.StringIO()
    writer = csv.DictWriter(buf, fieldnames=CSV_HEADERS, lineterminator="\n")
    writer.writeheader()
    writer.writerows(rows)
    return buf.getvalue().encode("utf-8")


def main() -> int:
    parser = argparse.ArgumentParser(description="Import Cluj DRAFT restaurants into food-api")
    parser.add_argument("--input", type=Path, default=DEFAULT_INPUT)
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT)
    parser.add_argument("--base", default=DEFAULT_BASE)
    parser.add_argument("--apply", action="store_true", help="Actually import after dryRun succeeds")
    args = parser.parse_args()

    items = json.loads(args.input.read_text(encoding="utf-8"))
    user, password = resolve_credentials()
    existing = fetch_existing_restaurants(args.base, user, password)
    rows, skipped, overlaps = build_rows(items, existing)

    csv_bytes = render_csv(rows)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_bytes(csv_bytes)

    print(f"Input rows:        {len(items)}")
    print(f"Existing on API:   {len(existing)}")
    print(f"Selected DRAFT:    {len(rows)} -> {args.out}")
    print(f"Skipped summary:   {json.dumps(skipped)}")
    if overlaps:
        print(f"Skipped overlaps ({len(overlaps)}):")
        for note in overlaps:
            print(f"  - {note}")

    dry = post_restaurants_csv(args.base, csv_bytes, user, password, dry_run=True)
    print("Dry-run report:   ", json.dumps(dry, ensure_ascii=False))
    if not dry.get("ok") or dry.get("errorCount", 0) != 0:
        print("ABORT: dry-run failed.", file=sys.stderr)
        return 1

    if not args.apply:
        print("Dry-run succeeded. Re-run with --apply to import DRAFT rows.")
        return 0

    real = post_restaurants_csv(args.base, csv_bytes, user, password, dry_run=False)
    print("Apply report:     ", json.dumps(real, ensure_ascii=False))
    if not real.get("ok") or real.get("errorCount", 0) != 0:
        print("ERROR: apply returned errors.", file=sys.stderr)
        return 1

    after = fetch_existing_restaurants(args.base, user, password)
    by_status: dict[str, int] = {}
    for r in after:
        st = str(r.get("status") or "UNKNOWN")
        by_status[st] = by_status.get(st, 0) + 1
    print(f"After import total={len(after)} by_status={json.dumps(by_status)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

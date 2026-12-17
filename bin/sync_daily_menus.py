#!/usr/bin/env python3
"""
Smart periodic daily-menu sync for FoodFinder Cluj-Napoca.

Features:
  - Fetches verified public Cluj lunch sources with strict date/freshness checks
    (never publishes stale dates as "today").
  - Conditional HTTP (If-Modified-Since / If-None-Match -> 304 Not Modified)
    so unchanged pages incur near-zero bandwidth/load on local restaurants.
  - Per-source stop-once-confirmed: in --smart / --daemon mode, once a source
    is confirmed published for the target date, it is NOT polled again that day.
  - Publish-time learning: records observed publish timestamps per source in
    DAILY_SYNC_STATE_FILE (JSON) and computes predicted publish windows to avoid
    polling before a restaurant typically updates (once >= 5 observations exist).
  - Daemon mode (--daemon): runs 1 startup catch-up pass, then polls every
    10 minutes Mon-Fri during 08:30-12:30 Europe/Bucharest (only unconfirmed
    sources), plus one 17:00 Mon-Thu check for afternoon next-day publishers
    like Bistro One.

Usage:
  python3 bin/sync_daily_menus.py --dry-run
  python3 bin/sync_daily_menus.py --date 2026-12-09 --publish
  python3 bin/sync_daily_menus.py --smart --publish
  python3 bin/sync_daily_menus.py --daemon
"""

from __future__ import annotations

import argparse
import base64
import datetime as dt
import email.utils
import html as hmod
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import unicodedata
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

try:
    from zoneinfo import ZoneInfo
    BUCHAREST_TZ = ZoneInfo("Europe/Bucharest")
except Exception:
    BUCHAREST_TZ = dt.timezone(dt.timedelta(hours=2))

USER_AGENT = "FoodFinderCluj/1.0 (+https://food.treloc.com/pranz)"

WEEKDAY_NAMES_RO = {
    "luni": 0,
    "marti": 1,
    "miercuri": 2,
    "joi": 3,
    "vineri": 4,
}

# Exact legend printed on https://www.restauranteuropa.ro/meniul-zilei/
VILA_EUROPA_ALLERGENS = {
    1: ("ouă", "eggs"),
    2: ("pește", "fish"),
    3: ("gluten", "gluten"),
    4: ("arahide", "peanuts"),
    5: ("soia", "soybeans"),
    6: ("lapte", "milk"),
    7: ("fructe cu coajă lemnoasă", "nuts"),
    8: ("țelină", "celery"),
    9: ("muștar", "mustard"),
    10: ("susan", "sesame"),
    11: ("sulfiți", "sulphites"),
    12: ("lupin", "lupin"),
    13: ("moluște", "molluscs"),
    14: ("crustacee", "crustaceans"),
}

ALLERGEN_HINTS = [
    ("gluten", ("faina", "făină", "grau", "grâu", "pesmet", "paste", "spaghete", "taitei", "tortellini", "crutoane", "paine", "pâine", "cus-cus", "cuș-cuș", "galuste", "găluște", "clatite", "clătite", "pane", "gogoasa", "gogoașă")),
    ("eggs", ("ou", "oua", "ouă")),
    ("milk", ("lapte", "smantana", "smântână", "branza", "brânză", "cascaval", "cașcaval", "parmezan", "gorgonzola", "unt", "butter", "iaurt", "mozzarella", "formaggi", "frisca")),
    ("celery", ("telina", "țelină")),
    ("mustard", ("mustar", "muștar")),
    ("soybeans", ("soia",)),
    ("fish", ("peste", "pește", "ton", "somon", "pastrav", "păstrăv", "cod")),
    ("sesame", ("susan",)),
    ("nuts", ("nuci", "alune", "migdale", "fistic", "caju")),
    ("peanuts", ("arahide",)),
]

SOURCE_META = {
    "perla": {"label": "Restaurant Perla", "cadence": "weekly-dated", "menuPrefix": "restaurant-perla-meniul-zilei-"},
    "vila-europa": {"label": "Restaurant Vila Europa", "cadence": "weekly", "menuPrefix": "restaurant-vila-europa-meniul-zilei-"},
    "la-cina": {"label": "La Cina", "cadence": "weekly", "menuPrefix": "la-cina-meniul-zilei-"},
    "culina-nostra": {"label": "Culina Nostra", "cadence": "weekly-pdf", "menuPrefix": "culina-nostra-meniul-zilei-"},
    "bistro-one": {"label": "Bistro One", "cadence": "daily", "menuPrefix": "bistro-one-meniul-zilei-", "parserVersion": 2},
    "chios": {"label": "Chios Restaurant", "cadence": "weekly-pdf", "menuPrefix": "chios-meniul-zilei-"},
    "stradale-emerson": {"label": "Stradale Emerson", "cadence": "daily", "menuPrefix": "stradale-emerson-meniul-zilei-"},
    "apetit-catering": {"label": "Apetit Catering", "cadence": "weekly-pdf", "menuPrefix": "apetit-catering-meniul-zilei-"},
    "casa-goia": {"label": "Casa Goia", "cadence": "fixed", "menuPrefix": "casa-goia-pranz-fix"},
    "marty": {"label": "Marty Restaurants", "cadence": "weekly", "menuPrefix": "marty-meniul-zilei-"},
    "bruto": {"label": "Bruto (Record Park)", "cadence": "weekly", "menuPrefix": "bruto-meniul-zilei-"},
    "k-la-cluj": {"label": "K' la Cluj", "cadence": "weekly-dated", "menuPrefix": "k-la-cluj-meniul-zilei-"},
    "zebra-catering": {"label": "Zebra Catering Cluj", "cadence": "weekly-pdf", "menuPrefix": "zebra-catering-meniul-zilei-"},
    "nobori": {"label": "Nobori", "cadence": "fixed", "menuPrefix": "nobori-business-lunch"},
    "casa-dacilor-expire": {"label": "Casa Dacilor (expirat)", "cadence": "once", "menuPrefix": "casa-dacilor-meniul-zilei"},
}

VENUE_PREVIEW_PHOTOS = {
    "restaurant-perla": "https://perla-restaurant.ro/assets/img/cropped-logo-180x180.jpeg",
    "la-cina": "https://la-cina.ro/pics_restaurant/9.jpg",
    "restaurant-vila-europa": "https://www.restauranteuropa.ro/wp-content/uploads/2020/02/platouri-aperitive-reci-cluj-1-300x175.jpg",
    "culina-nostra": "https://culinanostra.ro/sites/default/files/2025-11/Ciorb%C4%83%20de%20legume%20%28vegetarian%29_3.JPG",
    "bistro-one": "https://bistroone.ro/wp-content/uploads/Mix-grill-600x596.jpg",
    "chios": "https://www.chios.ro/wp-content/uploads/2026/09/Meniul-zilei-Chios.jpg",
    "stradale-emerson": "https://stradale.ro/wp-content/uploads/2025/08/cover-1024x576.jpg",
    "casa-goia": "https://casa-goia.ro/wp-content/uploads/2018/09/Meniu-Crispy.jpg",
    "apetit-catering": "https://apetit-catering.ro/wp-content/uploads/2023/02/B16-1-scaled.jpg",
    "marty": "https://martydelivery.ro/storage/files/poza-buna-delivery-1200x630.png?token=da13c02dc60cce052fb1a455c7fe1a5f",
    "bruto": "https://blog.brutofood.ro/wp-content/uploads/2024/06/Sandei_Bruto_Cover_v2.jpg",
    "k-la-cluj": "https://cateringcluj.ro/wp-content/uploads/2025/10/F1-CIOLAN-IAHNIE-1024x768.jpg",
    "zebra-catering": "https://www.zebracateringcluj.ro/wp-content/uploads/2026/04/Zebra.jpg",
}

ROMANIAN_MONTHS = {
    "ianuarie": 1, "ian": 1,
    "februarie": 2, "feb": 2,
    "martie": 3, "mar": 3,
    "aprilie": 4, "apr": 4,
    "mai": 5,
    "iunie": 6, "iun": 6,
    "iulie": 7, "iul": 7,
    "august": 8, "aug": 8,
    "septembrie": 9, "sep": 9,
    "octombrie": 10, "oct": 10,
    "noiembrie": 11, "noi": 11, "nov": 11,
    "decembrie": 12, "dec": 12,
}

STOP_REQUESTED = False


def _handle_signal(_signum: int, _frame: Any) -> None:
    global STOP_REQUESTED
    STOP_REQUESTED = True


def norm_ascii(text: str) -> str:
    decomposed = unicodedata.normalize("NFKD", text or "")
    return "".join(c for c in decomposed if unicodedata.category(c) != "Mn").lower().strip()


def infer_allergen_code(ingredient_name: str) -> Optional[str]:
    low = norm_ascii(ingredient_name)
    tokens = set(re.findall(r"[a-z]+", low))
    for code, keywords in ALLERGEN_HINTS:
        for kw in keywords:
            kw_norm = norm_ascii(kw)
            if " " in kw_norm or "-" in kw_norm:
                if kw_norm in low:
                    return code
            elif kw_norm in tokens or (len(kw_norm) >= 4 and kw_norm in low):
                return code
    return None


def make_ingredients(names: List[str], extra_allergen_codes: Optional[List[Tuple[str, str]]] = None) -> List[Dict[str, Any]]:
    seen = set()
    out: List[Dict[str, Any]] = []
    present_codes = set()
    for raw in names:
        name = re.sub(r"\s+", " ", raw).strip(" .;,:")
        if not name or len(name) < 2:
            continue
        key = norm_ascii(name)
        if key in seen:
            continue
        seen.add(key)
        code = infer_allergen_code(name)
        if code:
            present_codes.add(code)
        out.append({
            "name": name[:200],
            "isAllergen": code is not None,
            "allergenCode": code,
        })
    if extra_allergen_codes:
        for label, code in extra_allergen_codes:
            if code not in present_codes:
                present_codes.add(code)
                out.append({
                    "name": f"Alergen declarat: {label}",
                    "isAllergen": True,
                    "allergenCode": code,
                })
    return out


# ------------------------------------------------------------------ State & Adaptive Learning

def load_state(path: Optional[str]) -> Dict[str, Any]:
    if not path or not os.path.isfile(path):
        return {"daemon": {}, "sources": {}}
    try:
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
            if isinstance(data, dict):
                data.setdefault("daemon", {})
                data.setdefault("sources", {})
                return data
    except Exception:
        pass
    return {"daemon": {}, "sources": {}}


def save_state(path: Optional[str], state: Dict[str, Any]) -> None:
    if not path:
        return
    p = Path(path)
    p.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = str(p) + ".tmp"
    with open(tmp_path, "w", encoding="utf-8") as f:
        json.dump(state, f, ensure_ascii=False, indent=2)
    os.replace(tmp_path, str(p))


def get_source_state(state: Dict[str, Any], source_name: str) -> Dict[str, Any]:
    meta = SOURCE_META.get(source_name, {"label": source_name, "cadence": "daily"})
    s = state.setdefault("sources", {}).setdefault(source_name, {})
    s["label"] = meta["label"]
    s["cadence"] = meta["cadence"]
    s.setdefault("httpCache", {})
    s.setdefault("observedPublishTimes", [])
    return s


def compute_predicted_window(observations: List[Dict[str, Any]]) -> Tuple[Optional[str], Optional[int]]:
    """
    Derive a human-readable predicted publish window from observed timestamps,
    plus an optional adaptive morning start minute-of-day (only when >= 5
    consistent morning observations exist, to prevent polling too early).
    """
    if not observations:
        return None, None
    prev_day_mins: List[int] = []
    same_day_mins: List[int] = []
    for obs in observations[-20:]:
        tod = obs.get("timeOfDay")
        if not tod or ":" not in tod:
            continue
        try:
            hh, mm = [int(x) for x in tod.split(":", 1)]
        except ValueError:
            continue
        mins = hh * 60 + mm
        if obs.get("publishedPreviousDay"):
            prev_day_mins.append(mins)
        else:
            same_day_mins.append(mins)

    def fmt(m: int) -> str:
        m = max(0, min(23 * 60 + 59, m))
        return f"{m // 60:02d}:{m % 60:02d}"

    if len(prev_day_mins) >= len(same_day_mins) and prev_day_mins:
        lo = min(prev_day_mins) - 15
        hi = max(prev_day_mins) + 15
        return f"{fmt(lo)}–{fmt(hi)} (ziua anterioară)", None

    if same_day_mins:
        lo = min(same_day_mins) - 15
        hi = max(same_day_mins) + 15
        adaptive_start = max(8 * 60 + 30, min(11 * 60, min(same_day_mins) - 20)) if len(same_day_mins) >= 5 else None
        return f"{fmt(lo)}–{fmt(hi)}", adaptive_start

    return None, None


def record_publish_observation(
    src_state: Dict[str, Any],
    target_date: dt.date,
    published_dt: Optional[dt.datetime],
    detected_dt: dt.datetime,
) -> None:
    obs_list: List[Dict[str, Any]] = src_state.setdefault("observedPublishTimes", [])
    iso_target = target_date.isoformat()
    if any(o.get("date") == iso_target for o in obs_list):
        return
    ref_dt = published_dt or detected_dt
    prev_day = ref_dt.date() < target_date
    obs_list.append({
        "date": iso_target,
        "publishedAt": published_dt.isoformat() if published_dt else None,
        "detectedAt": detected_dt.isoformat(),
        "timeOfDay": ref_dt.strftime("%H:%M"),
        "publishedPreviousDay": prev_day,
    })
    # Keep last 20 observations
    if len(obs_list) > 20:
        del obs_list[:-20]
    window_label, adaptive_start = compute_predicted_window(obs_list)
    src_state["predictedWindow"] = window_label
    src_state["adaptiveStartMinute"] = adaptive_start


# ------------------------------------------------------------------ HTTP helpers (with ETag / If-Modified-Since)

def fetch_url(
    url: str,
    timeout: int = 20,
    cache_entry: Optional[Dict[str, str]] = None,
) -> Tuple[int, Dict[str, str], bytes]:
    """Fetch over IPv4 using curl with optional conditional GET headers."""
    with tempfile.NamedTemporaryFile(delete=False) as hdr_f, tempfile.NamedTemporaryFile(delete=False) as body_f:
        hdr_path, body_path = hdr_f.name, body_f.name
    try:
        cmd = [
            "curl", "-4", "-sSL",
            "--max-time", str(timeout),
            "-A", USER_AGENT,
        ]
        if cache_entry:
            if cache_entry.get("etag"):
                cmd += ["-H", f"If-None-Match: {cache_entry['etag']}"]
            if cache_entry.get("lastModified"):
                cmd += ["-H", f"If-Modified-Since: {cache_entry['lastModified']}"]
        cmd += [
            "-D", hdr_path,
            "-o", body_path,
            "-w", "%{http_code}",
            url,
        ]
        res = subprocess.run(cmd, capture_output=True, text=True, check=False)
        status = int(res.stdout.strip() or "0") if res.returncode == 0 else 0
        headers: Dict[str, str] = {}
        with open(hdr_path, "r", encoding="latin-1", errors="replace") as f:
            for line in f:
                if line.upper().startswith("HTTP/"):
                    headers.clear()
                elif ":" in line:
                    k, v = line.split(":", 1)
                    headers[k.strip().lower()] = v.strip()
        with open(body_path, "rb") as f:
            body = f.read()
        return status, headers, body
    finally:
        for p in (hdr_path, body_path):
            try:
                os.unlink(p)
            except OSError:
                pass


def update_http_cache(src_state: Dict[str, Any], url: str, headers: Dict[str, str]) -> None:
    entry: Dict[str, str] = {}
    if headers.get("etag"):
        entry["etag"] = headers["etag"]
    if headers.get("last-modified"):
        entry["lastModified"] = headers["last-modified"]
    if entry:
        src_state.setdefault("httpCache", {})[url] = entry


def strip_html_to_lines(html: str) -> List[str]:
    cleaned = re.sub(r"<(script|style|noscript|svg)[^>]*>.*?</\1>", " ", html, flags=re.S | re.I)
    cleaned = re.sub(r"<(br|p|div|li|tr|h[1-6]|td|th)[^>]*>", "\n", cleaned, flags=re.I)
    cleaned = re.sub(r"<[^>]+>", " ", cleaned)
    cleaned = hmod.unescape(cleaned)
    lines = [re.sub(r"\s+", " ", line).strip() for line in cleaned.splitlines()]
    return [line for line in lines if line]


def week_monday(d: dt.date) -> dt.date:
    if d.weekday() >= 5:
        return d + dt.timedelta(days=(7 - d.weekday()))
    return d - dt.timedelta(days=d.weekday())


def next_weekday(d: dt.date) -> dt.date:
    nxt = d + dt.timedelta(days=1)
    while nxt.weekday() >= 5:
        nxt += dt.timedelta(days=1)
    return nxt


def prev_weekday(d: dt.date) -> dt.date:
    prv = d - dt.timedelta(days=1)
    while prv.weekday() >= 5:
        prv -= dt.timedelta(days=1)
    return prv


def target_week_dates(target_date: dt.date, single_day: bool) -> List[dt.date]:
    if single_day:
        return [target_date]
    mon = week_monday(target_date)
    return [mon + dt.timedelta(days=i) for i in range(5) if mon + dt.timedelta(days=i) >= target_date]


# ------------------------------------------------------------------ Source Result container

class SourceResult:
    def __init__(
        self,
        payloads: List[Dict[str, Any]],
        notes: List[str],
        http_status: Optional[int] = None,
        outcome: str = "ok",
        published_at: Optional[dt.datetime] = None,
        confirmed_dates: Optional[Set[str]] = None,
    ) -> None:
        self.payloads = payloads
        self.notes = notes
        self.http_status = http_status
        self.outcome = outcome
        self.published_at = published_at
        self.confirmed_dates = confirmed_dates or set()


# ------------------------------------------------------------------ Source 1: Restaurant Perla (native JSON)

def fetch_perla(target_date: dt.date, single_day: bool, src_state: Dict[str, Any], use_cache: bool = True) -> SourceResult:
    url = "https://www.perla-restaurant.ro/data/meniul-zilei.json"
    cache = src_state.get("httpCache", {}).get(url) if use_cache else None
    status, headers, body = fetch_url(url, cache_entry=cache)
    if status == 304:
        return SourceResult([], ["perla: HTTP 304 Not Modified"], http_status=304, outcome="not_modified")
    if status != 200:
        return SourceResult([], [f"perla: HTTP {status}"], http_status=status, outcome="error")
    update_http_cache(src_state, url, headers)
    data = json.loads(body.decode("utf-8", errors="replace"))

    updated_dt: Optional[dt.datetime] = None
    if data.get("updatedAt"):
        try:
            updated_dt = dt.datetime.fromisoformat(str(data["updatedAt"])).astimezone(BUCHAREST_TZ)
        except Exception:
            pass

    restaurant = {
        "restaurantKey": "restaurant-perla",
        "name": "Restaurant Perla",
        "addressLine": "Str. Louis Pasteur 56, Zorilor, Cluj-Napoca",
        "city": "Cluj-Napoca",
        "latitude": 46.7573,
        "longitude": 23.5887,
        "websiteUrl": "https://www.perla-restaurant.ro/meniul-zilei",
    }

    payloads: List[Dict[str, Any]] = []
    confirmed: Set[str] = set()
    for day in data.get("days", []):
        label = str(day.get("label", ""))
        m = re.search(r"(\d{1,2})\.(\d{1,2})\.(\d{4})", label)
        if not m:
            continue
        day_date = dt.date(int(m.group(3)), int(m.group(2)), int(m.group(1)))
        if single_day and day_date != target_date:
            continue
        if not single_day and day_date < target_date:
            continue
        items: List[Dict[str, Any]] = []
        order = 0
        for cat in day.get("categories", []):
            section = re.sub(r"\s+", " ", str(cat.get("title") or "Meniul zilei")).strip()
            weight_m = re.search(r"\(([^)]+)\)", section)
            default_weight = weight_m.group(1).strip() if weight_m else None
            section_clean = re.sub(r"\s*\([^)]*\)\s*$", "", section).strip() or section
            for it in cat.get("items", []):
                name = re.sub(r"\s+", " ", str(it.get("name") or "")).strip()
                if not name:
                    continue
                price_raw = it.get("price")
                price = float(price_raw) if isinstance(price_raw, (int, float)) and price_raw > 0 else None
                low = norm_ascii(name)
                tags = "de-post,vegetarian,vegan" if "de post" in low else None
                items.append({
                    "name": name,
                    "sectionName": section_clean,
                    "price": price,
                    "currency": "RON",
                    "weightText": default_weight,
                    "category": section_clean,
                    "tags": tags,
                    "available": True,
                    "sortOrder": order,
                })
                order += 1
        if items:
            iso = day_date.isoformat()
            confirmed.add(iso)
            payloads.append({
                "restaurant": restaurant,
                "menuKey": f"restaurant-perla-meniul-zilei-{iso}",
                "menuName": f"Meniul zilei · {label.strip()}",
                "menuType": "DAILY",
                "freshness": "VERIFIED_TODAY",
                "servingHours": "12:00–15:00",
                "sourceUrl": "https://www.perla-restaurant.ro/meniul-zilei",
                "validFrom": iso,
                "validTo": iso,
                "replaceItems": True,
                "items": items,
            })

    if not payloads:
        return SourceResult([], [f"perla: no dated days matching >= {target_date.isoformat()}"], http_status=200, outcome="stale")
    return SourceResult(
        payloads,
        [f"perla: parsed {len(payloads)} verified daily menus"],
        http_status=200,
        outcome="parsed",
        published_at=updated_dt,
        confirmed_dates=confirmed,
    )


# ------------------------------------------------------------------ Source 2: Restaurant Vila Europa (weekly HTML + allergens)

def fetch_vila_europa(target_date: dt.date, single_day: bool, src_state: Dict[str, Any], use_cache: bool = True) -> SourceResult:
    url = "https://www.restauranteuropa.ro/meniul-zilei/"
    cache = src_state.get("httpCache", {}).get(url) if use_cache else None
    status, headers, body = fetch_url(url, cache_entry=cache)
    if status == 304:
        return SourceResult([], ["vila-europa: HTTP 304 Not Modified"], http_status=304, outcome="not_modified")
    if status != 200:
        return SourceResult([], [f"vila-europa: HTTP {status}"], http_status=status, outcome="error")
    update_http_cache(src_state, url, headers)
    lines = strip_html_to_lines(body.decode("utf-8", errors="replace"))

    price_val: Optional[float] = None
    for line in lines[:50]:
        pm = re.search(r"(\d+(?:[.,]\d{1,2})?)\s*lei", line, re.I)
        if pm and "meniul zilei" in norm_ascii(line):
            price_val = float(pm.group(1).replace(",", "."))
            break
    if price_val is None:
        price_val = 36.0

    by_weekday: Dict[int, List[Dict[str, Any]]] = {}
    current_day: Optional[int] = None
    i = 0
    while i < len(lines):
        line = lines[i]
        low = norm_ascii(line)
        if low == "lista cu alergeni":
            break
        if low in WEEKDAY_NAMES_RO:
            current_day = WEEKDAY_NAMES_RO[low]
            by_weekday.setdefault(current_day, [])
            i += 1
            continue
        if current_day is not None and re.search(r"felul\s*[12]", low):
            dish_title = re.sub(r"\s*[–—-]\s*felul\s*[12]\s*$", "", line, flags=re.I).strip()
            course_num = 1 if re.search(r"felul\s*1", low) else 2
            ing_line = ""
            allergen_nums: List[int] = []
            weight_text: Optional[str] = None
            j = i + 1
            while j < len(lines):
                nxt = lines[j]
                nxt_low = norm_ascii(nxt)
                if nxt_low in WEEKDAY_NAMES_RO or nxt_low == "lista cu alergeni" or re.search(r"felul\s*[12]", nxt_low) or nxt.startswith("––"):
                    break
                if nxt_low.startswith("alergeni:"):
                    allergen_nums = [int(n) for n in re.findall(r"\d+", nxt)]
                elif nxt_low.startswith("gramaj:"):
                    weight_text = nxt.split(":", 1)[1].strip()
                elif not nxt_low.startswith("meniul zilei"):
                    ing_line = (ing_line + ", " + nxt).strip(", ")
                j += 1
            raw_ings = [p.strip() for p in re.split(r"[,;]", ing_line) if p.strip()]
            extra_algs = [VILA_EUROPA_ALLERGENS[n] for n in allergen_nums if n in VILA_EUROPA_ALLERGENS]
            by_weekday[current_day].append({
                "course": course_num,
                "name": dish_title,
                "weightText": weight_text,
                "ingredients": make_ingredients(raw_ings, extra_algs),
            })
            i = j
            continue
        i += 1

    restaurant = {
        "restaurantKey": "restaurant-vila-europa",
        "name": "Restaurant Vila Europa",
        "addressLine": "Str. Iacob Bologa nr. 5, Grigorescu, Cluj-Napoca",
        "city": "Cluj-Napoca",
        "latitude": 46.7689,
        "longitude": 23.5620,
        "websiteUrl": url,
    }

    payloads: List[Dict[str, Any]] = []
    confirmed: Set[str] = set()
    for day_date in target_week_dates(target_date, single_day):
        dishes = by_weekday.get(day_date.weekday())
        if not dishes:
            continue
        price_str = f"{int(price_val)} lei" if price_val.is_integer() else f"{price_val:.2f} lei"
        items: List[Dict[str, Any]] = []
        for idx, d in enumerate(dishes):
            is_second = (d["course"] == 2) or (idx == len(dishes) - 1)
            items.append({
                "name": f"{d['name']} (Felul {d['course']})",
                "sectionName": f"Meniu complet · {price_str}",
                "description": (
                    f"Preț meniu complet Felul 1 + Felul 2 ({price_str})"
                    if is_second else f"Inclus în meniul zilei ({price_str})"
                ),
                "price": price_val if is_second else None,
                "currency": "RON",
                "weightText": d["weightText"],
                "category": "Meniul zilei",
                "available": True,
                "sortOrder": idx,
                "ingredients": d["ingredients"],
            })
        iso = day_date.isoformat()
        confirmed.add(iso)
        payloads.append({
            "restaurant": restaurant,
            "menuKey": f"restaurant-vila-europa-meniul-zilei-{iso}",
            "menuName": f"Meniul zilei ({price_str})",
            "menuType": "DAILY",
            "freshness": "WEEKLY_SCHEDULE",
            "servingHours": "12:30–15:00",
            "sourceUrl": url,
            "validFrom": iso,
            "validTo": iso,
            "replaceItems": True,
            "items": items,
        })
    return SourceResult(
        payloads,
        [f"vila-europa: parsed {len(payloads)} weekday schedules ({price_val:.0f} lei)"],
        http_status=200,
        outcome="parsed",
        confirmed_dates=confirmed,
    )


# ------------------------------------------------------------------ Source 3: La Cina (weekly PHP HTML)

def fetch_la_cina(target_date: dt.date, single_day: bool, src_state: Dict[str, Any], use_cache: bool = True) -> SourceResult:
    url = "https://la-cina.ro/meniul_zilei.php"
    cache = src_state.get("httpCache", {}).get(url) if use_cache else None
    status, headers, body = fetch_url(url, cache_entry=cache)
    if status == 304:
        return SourceResult([], ["la-cina: HTTP 304 Not Modified"], http_status=304, outcome="not_modified")
    if status != 200:
        return SourceResult([], [f"la-cina: HTTP {status}"], http_status=status, outcome="error")
    update_http_cache(src_state, url, headers)
    lines = strip_html_to_lines(body.decode("utf-8", errors="replace"))

    header_re = re.compile(r"^(LUNI|MARTI|MARȚI|MIERCURI|JOI|VINERI)\s*-\s*(MENIU[L]?\s*\d+.*)$", re.I)
    price_re = re.compile(r"PRE[TȚ]\s*:\s*(\d+(?:[.,]\d{1,2})?)\s*(?:lei|ron)", re.I)

    by_weekday: Dict[int, List[Dict[str, Any]]] = {}
    current_day: Optional[int] = None
    current_block: Optional[Dict[str, Any]] = None

    for line in lines:
        hm = header_re.match(line)
        if hm:
            day_key = norm_ascii(hm.group(1))
            if day_key in WEEKDAY_NAMES_RO:
                current_day = WEEKDAY_NAMES_RO[day_key]
                current_block = {
                    "label": re.sub(r"\s+", " ", hm.group(2)).strip(),
                    "components": [],
                    "price": None,
                }
                by_weekday.setdefault(current_day, []).append(current_block)
            continue
        if current_block is not None:
            pm = price_re.search(line)
            if pm:
                current_block["price"] = float(pm.group(1).replace(",", "."))
                current_block = None
                continue
            if "rezervare" in norm_ascii(line) or "evenimente" in norm_ascii(line):
                current_block = None
                continue
            cleaned_comp = re.sub(r"\bgr0\b", "gr)", line)
            current_block["components"].append(cleaned_comp)

    restaurant = {
        "restaurantKey": "la-cina",
        "name": "La Cina",
        "addressLine": "Str. Dobrogeanu Gherea nr. 25, Centru, Cluj-Napoca",
        "city": "Cluj-Napoca",
        "latitude": 46.7764,
        "longitude": 23.5924,
        "websiteUrl": url,
    }

    payloads: List[Dict[str, Any]] = []
    confirmed: Set[str] = set()
    for day_date in target_week_dates(target_date, single_day):
        blocks = by_weekday.get(day_date.weekday())
        if not blocks:
            continue
        items: List[Dict[str, Any]] = []
        for idx, b in enumerate(blocks):
            comps = [c for c in b["components"] if c]
            if not comps:
                continue
            label_clean = b["label"].title().replace("Meniul", "Meniu")
            is_post = "post" in norm_ascii(b["label"])
            is_premium = "premium" in norm_ascii(b["label"])
            short_parts = [re.sub(r"\s*\([^)]*\)", "", c).strip() for c in comps[:2]]
            short_parts = [re.sub(r"\s+\d+/\d+\s*gr$", "", p, flags=re.I).strip() for p in short_parts]
            title = f"{label_clean}: {' + '.join(short_parts)}"
            desc = " · ".join(comps)
            section = "Meniu Premium" if is_premium else ("Meniu de post" if is_post else "Meniul zilei")
            items.append({
                "name": title[:240],
                "sectionName": section,
                "description": desc,
                "price": b["price"] or (45.0 if is_premium else 40.0),
                "currency": "RON",
                "category": section,
                "tags": "de-post,vegetarian,vegan" if is_post else None,
                "available": True,
                "sortOrder": idx,
            })
        if items:
            iso = day_date.isoformat()
            confirmed.add(iso)
            payloads.append({
                "restaurant": restaurant,
                "menuKey": f"la-cina-meniul-zilei-{iso}",
                "menuName": "Meniul zilei",
                "menuType": "DAILY",
                "freshness": "WEEKLY_SCHEDULE",
                "servingHours": "12:00–15:00",
                "sourceUrl": url,
                "validFrom": iso,
                "validTo": iso,
                "replaceItems": True,
                "items": items,
            })
    return SourceResult(
        payloads,
        [f"la-cina: parsed {len(payloads)} weekday schedules (40–45 lei)"],
        http_status=200,
        outcome="parsed",
        confirmed_dates=confirmed,
    )


# ------------------------------------------------------------------ Source 4: Culina Nostra (weekly PDF + fixed lunch)

def parse_culina_pdf_text(
    text: str,
    target_date: dt.date,
    single_day: bool,
    restaurant: Dict[str, Any],
    pdf_url: str,
) -> Tuple[List[Dict[str, Any]], str, Set[str]]:
    rm = re.search(r"(\d{4}-\d{2}-\d{2})\s*-\s*(\d{4}-\d{2}-\d{2})", text)
    if not rm:
        return [], "culina-nostra PDF: no explicit date range found (skipped for safety)", set()
    start_date = dt.date.fromisoformat(rm.group(1))
    end_date = dt.date.fromisoformat(rm.group(2))
    if end_date < target_date:
        return [], f"culina-nostra PDF: expired ({start_date}..{end_date} < {target_date}), skipped", set()

    # Culina Nostra's centered PDF table puts the weekday label in the middle of
    # each day's rows, while every day ends cleanly with "Pâine felii ...".
    by_weekday: Dict[int, List[str]] = {}
    in_table = False
    cur_lines: List[str] = []
    cur_day: Optional[int] = None
    next_fallback_day = 0

    def flush_block() -> None:
        nonlocal cur_lines, cur_day, next_fallback_day
        if not cur_lines:
            cur_day = None
            return
        day_idx = cur_day if cur_day is not None else next_fallback_day
        if 0 <= day_idx <= 4:
            by_weekday[day_idx] = list(cur_lines)
            next_fallback_day = day_idx + 1
        cur_lines = []
        cur_day = None

    for raw_line in text.splitlines():
        stripped = raw_line.strip()
        if not stripped:
            continue
        low_full = norm_ascii(stripped)
        if not in_table:
            if low_full == "pranz":
                in_table = True
            continue
        if "l.s." in low_full or "alergeni:" in low_full or "konviktus" in low_full:
            break

        left = raw_line[:16].strip()
        right = raw_line[16:].strip()
        left_norm = norm_ascii(left)
        if left_norm in WEEKDAY_NAMES_RO:
            cur_day = WEEKDAY_NAMES_RO[left_norm]

        dish_line = right if right else ("" if left_norm in WEEKDAY_NAMES_RO else stripped)
        if dish_line:
            cur_lines.append(dish_line)
            if "paine felii" in norm_ascii(dish_line):
                flush_block()

    flush_block()

    payloads: List[Dict[str, Any]] = []
    confirmed: Set[str] = set()
    for day_idx in sorted(by_weekday.keys()):
        day_date = start_date + dt.timedelta(days=day_idx)
        if single_day and day_date != target_date:
            continue
        if not single_day and day_date < target_date:
            continue
        items = []
        order = 0
        for dl in by_weekday[day_idx]:
            clean = re.sub(r"^[#\-]\s*", "", dl).strip()
            if not clean or "paine felii" in norm_ascii(clean):
                continue
            items.append({
                "name": clean[:240],
                "sectionName": "Meniul zilei (39 lei)",
                "description": (
                    "Preț meniu complet (39 lei · include pâine)"
                    if order == 0 else "Inclus în meniul zilei (39 lei)"
                ),
                "price": 39.0 if order == 0 else None,
                "currency": "RON",
                "category": "Meniul zilei",
                "tags": "vegetarian" if "vegetarian" in norm_ascii(clean) else None,
                "available": True,
                "sortOrder": order,
            })
            order += 1
        if items:
            iso = day_date.isoformat()
            confirmed.add(iso)
            payloads.append({
                "restaurant": restaurant,
                "menuKey": f"culina-nostra-meniul-zilei-{iso}",
                "menuName": "Meniul zilei (39 lei)",
                "menuType": "DAILY",
                "freshness": "VERIFIED_TODAY",
                "servingHours": "11:00–15:00",
                "sourceUrl": pdf_url,
                "validFrom": iso,
                "validTo": iso,
                "replaceItems": True,
                "items": items,
            })
    return payloads, f"culina-nostra PDF: parsed {len(payloads)} verified daily menus ({start_date}..{end_date})", confirmed


def parse_culina_pdf(
    pdf_bytes: bytes,
    target_date: dt.date,
    single_day: bool,
    restaurant: Dict[str, Any],
    pdf_url: str,
) -> Tuple[List[Dict[str, Any]], str, Set[str]]:
    if not shutil.which("pdftotext"):
        return [], "culina-nostra PDF: pdftotext not installed, skipped", set()
    with tempfile.NamedTemporaryFile(suffix=".pdf", delete=False) as tf:
        tf.write(pdf_bytes)
        pdf_path = tf.name
    try:
        text = subprocess.check_output(["pdftotext", "-layout", pdf_path, "-"], text=True, stderr=subprocess.DEVNULL)
    except Exception as exc:
        return [], f"culina-nostra PDF: parse error ({exc})", set()
    finally:
        try:
            os.unlink(pdf_path)
        except OSError:
            pass
    return parse_culina_pdf_text(text, target_date, single_day, restaurant, pdf_url)


def fetch_culina_nostra(target_date: dt.date, single_day: bool, src_state: Dict[str, Any], use_cache: bool = True) -> SourceResult:
    url = "https://culinanostra.ro/comanda-pranz"
    # We always fetch the lightweight PDF link when PDF is not yet confirmed for target_date.
    status, headers, body = fetch_url(url, cache_entry=None)
    if status != 200:
        return SourceResult([], [f"culina-nostra: HTTP {status}"], http_status=status, outcome="error")
    update_http_cache(src_state, url, headers)
    html = body.decode("utf-8", errors="replace")
    restaurant = {
        "restaurantKey": "culina-nostra",
        "name": "Culina Nostra",
        "addressLine": "Bd. 21 Decembrie 1989 nr. 9, Centru, Cluj-Napoca",
        "city": "Cluj-Napoca",
        "latitude": 46.7707,
        "longitude": 23.5919,
        "websiteUrl": url,
    }

    payloads: List[Dict[str, Any]] = []
    notes: List[str] = []
    confirmed: Set[str] = set()
    pdf_http_status = status

    # 1) Check the dated weekly PDF strictly
    pdf_m = re.search(r'href="(https://culinanostra\.ro/[^"]*public-menu/current/\d+)"', html, re.I)
    if pdf_m:
        pdf_url = hmod.unescape(pdf_m.group(1))
        pdf_cache = src_state.get("httpCache", {}).get(pdf_url) if use_cache else None
        p_status, p_hdrs, p_body = fetch_url(pdf_url, cache_entry=pdf_cache)
        pdf_http_status = p_status
        if p_status == 304:
            notes.append("culina-nostra PDF: HTTP 304 Not Modified")
        elif p_status == 200 and p_body.startswith(b"%PDF"):
            update_http_cache(src_state, pdf_url, p_hdrs)
            pdf_payloads, pdf_note, pdf_dates = parse_culina_pdf(p_body, target_date, single_day, restaurant, pdf_url)
            payloads.extend(pdf_payloads)
            confirmed.update(pdf_dates)
            notes.append(pdf_note)
        else:
            notes.append(f"culina-nostra PDF: HTTP {p_status}")

    # 2) Permanent weekday lunch options with full ingredients
    fixed_sections = {"preparate din carne de pui", "preparate din carne de porc", "preparate vegetariene"}
    items: List[Dict[str, Any]] = []
    order = 0
    for block in re.split(r"<h2[^>]*>", html)[1:]:
        sec_title = hmod.unescape(re.sub(r"<[^>]+>", "", block.split("</h2>", 1)[0])).strip()
        if norm_ascii(sec_title) not in fixed_sections:
            continue
        card_re = re.compile(
            r'<div class="description[^"]*"><p>(.*?)</p></div>.*?'
            r'<span class="title">(.*?)</span>(?:\s*<span class="weight">(.*?)</span>)?.*?'
            r'data-price="([^"]+)"',
            re.S,
        )
        sec_count = 0
        for cm in card_re.finditer(block):
            if sec_count >= 5:
                break
            ing_raw = hmod.unescape(re.sub(r"<[^>]+>", " ", cm.group(1))).strip()
            title = hmod.unescape(re.sub(r"<[^>]+>", "", cm.group(2))).strip()
            weight = hmod.unescape(cm.group(3) or "").strip("() ") or None
            try:
                price = float(cm.group(4))
            except ValueError:
                price = None
            if not title or "tocanita de mazare" in norm_ascii(title):
                continue
            ing_parts = [p.strip() for p in re.split(r"[,;]", ing_raw) if p.strip()]
            is_veg = "vegetarian" in norm_ascii(sec_title) or "vegetarian" in norm_ascii(title)
            items.append({
                "name": title[:240],
                "sectionName": sec_title,
                "price": price,
                "currency": "RON",
                "weightText": weight,
                "category": sec_title,
                "tags": "vegetarian" if is_veg else None,
                "available": True,
                "sortOrder": order,
                "ingredients": make_ingredients(ing_parts),
            })
            order += 1
            sec_count += 1

    if items:
        mon = week_monday(target_date)
        fri = mon + dt.timedelta(days=4)
        payloads.append({
            "restaurant": restaurant,
            "menuKey": "culina-nostra-pranz-fix",
            "menuName": "Prânz la comandă (L–V)",
            "menuType": "WEEKLY",
            "freshness": "FIXED_LUNCH",
            "servingHours": "11:00–15:00",
            "sourceUrl": url,
            "validFrom": mon.isoformat(),
            "validTo": fri.isoformat(),
            "replaceItems": True,
            "items": items,
        })
        notes.append(f"culina-nostra fixed lunch: parsed {len(items)} items with full ingredients")

    outcome = "parsed" if confirmed else ("not_modified" if pdf_http_status == 304 else "stale")
    return SourceResult(payloads, notes, http_status=pdf_http_status, outcome=outcome, confirmed_dates=confirmed)


# ------------------------------------------------------------------ Source 5: Bistro One (WooCommerce + strict Last-Modified)

def bistro_one_menu_date_from_last_modified(lm_dt: dt.datetime) -> dt.date:
    """
    Bistro One serves lunch until 15:00 and often updates WooCommerce around
    16:00-17:00 with the NEXT weekday's menu.
      - Updated Mon-Fri before 15:00 -> menu is for that same day.
      - Updated >= 15:00 (or on weekend) -> menu is for the next weekday.
    """
    if lm_dt.date().weekday() >= 5 or lm_dt.hour >= 15:
        return next_weekday(lm_dt.date())
    return lm_dt.date()


def _parse_bistro_one_modified_dt(html: str, headers: Dict[str, str]) -> Optional[dt.datetime]:
    """
    Prefer WordPress/Yoast article:modified_time or JSON-LD dateModified (actual edit time
    of the WooCommerce product), falling back to HTTP Last-Modified.
    """
    m = (
        re.search(r'article:modified_time"\s+content="([^"]+)"', html, re.I)
        or re.search(r'"dateModified"\s*:\s*"([^"]+)"', html)
    )
    if m:
        raw_iso = m.group(1).strip()
        try:
            parsed = dt.datetime.fromisoformat(raw_iso.replace("Z", "+00:00"))
            return parsed.astimezone(BUCHAREST_TZ)
        except Exception:
            pass
    lm_raw = headers.get("last-modified")
    if lm_raw:
        try:
            return email.utils.parsedate_to_datetime(lm_raw).astimezone(BUCHAREST_TZ)
        except Exception:
            pass
    return None


def fetch_bistro_one(target_date: dt.date, _single_day: bool, src_state: Dict[str, Any], use_cache: bool = True) -> SourceResult:
    cat_url = "https://bistroone.ro/product-category/ofertele-zilei/"
    cache = src_state.get("httpCache", {}).get(cat_url) if use_cache else None
    status, headers, body = fetch_url(cat_url, cache_entry=cache)
    if status == 304:
        return SourceResult([], ["bistro-one: HTTP 304 Not Modified (awaiting update)"], http_status=304, outcome="not_modified")
    if status != 200:
        return SourceResult([], [f"bistro-one: HTTP {status}"], http_status=status, outcome="error")
    update_http_cache(src_state, cat_url, headers)

    cat_html = body.decode("utf-8", errors="replace")
    product_urls: List[str] = []
    for m in re.finditer(r'href="(https://bistroone\.ro/produs/[^"]+)"', cat_html):
        u = hmod.unescape(m.group(1))
        if u not in product_urls:
            product_urls.append(u)
    if not product_urls:
        product_urls = ["https://bistroone.ro/produs/meniul-zilei/"]

    # Put "Meniul Zilei" first when present, keeping category order for the rest
    product_urls.sort(key=lambda u: 0 if "/produs/meniul-zilei/" in u else 1)

    items: List[Dict[str, Any]] = []
    latest_mod_dt: Optional[dt.datetime] = None
    stale_notes: List[str] = []
    prices_seen: List[float] = []
    meat_fish_hints = (
        "pui", "porc", "vita", "rata", "curcan", "miel", "peste", "cod", "somon",
        "ton", "pastrav", "bacon", "sunca", "piept", "pulpa", "ceafa", "cotlet",
        "cordon bleu", "carnat", "carne", "chiftele", "friptura", "snitel",
    )

    for p_url in product_urls:
        p_status, p_hdrs, p_body = fetch_url(p_url, cache_entry=None)
        if p_status != 200:
            continue
        p_html = p_body.decode("utf-8", errors="replace")
        mod_dt = _parse_bistro_one_modified_dt(p_html, p_hdrs)
        if not mod_dt:
            continue
        offer_date = bistro_one_menu_date_from_last_modified(mod_dt)
        if offer_date != target_date:
            stale_notes.append(f"{p_url.rstrip('/').split('/')[-1]}->{offer_date.isoformat()}")
            continue
        if latest_mod_dt is None or mod_dt > latest_mod_dt:
            latest_mod_dt = mod_dt

        title_m = re.search(r"<h1[^>]*>(.*?)</h1>", p_html, re.S)
        offer_title = hmod.unescape(re.sub(r"<[^>]+>", "", title_m.group(1))).strip() if title_m else "Meniul Zilei"
        offer_title = re.sub(r"\s+", " ", offer_title)

        dish_lines = [
            re.sub(r"\s+", " ", hmod.unescape(re.sub(r"<[^>]+>", "", m.group(1)))).strip()
            for m in re.finditer(r'<div class="brxe-rzgpwb brxe-text-basic product__item">(.*?)</div>', p_html, re.S)
        ]
        dish_lines = [d for d in dish_lines if d]
        if not dish_lines:
            continue

        price_m = re.search(r'<bdi>(\d+(?:[.,]\d{1,2})?)[^<]*<span[^>]*>lei', p_html, re.I)
        price = float(price_m.group(1).replace(",", ".")) if price_m else None
        if price is not None:
            prices_seen.append(price)
        weight_m = re.search(r"Gramaj:\s*<br\s*/?>\s*</b></span>\s*([^<]+)", p_html, re.I)
        total_weight = re.sub(r"\s+", " ", weight_m.group(1)).strip() if weight_m else None

        low_title = norm_ascii(offer_title)
        low_dishes = norm_ascii(" ".join(dish_lines))
        tags: Optional[str] = None
        if "post" in low_title or "vegan" in low_title:
            tags = "de-post,vegetarian,vegan"
        elif "vegetarian" in low_title:
            tags = "vegetarian"
        elif not any(term in low_dishes for term in meat_fish_hints):
            dairy_egg = ("iaurt", "smantana", "branza", "cascaval", "parmezan", "mozzarella", "ou", "oua", "unt", "lapte")
            tags = "vegetarian" if any(d in low_dishes for d in dairy_egg) else "de-post,vegetarian,vegan"

        clean_components: List[str] = []
        for dl in dish_lines:
            comp = re.sub(r"\s+\d+(?:[.,]\d+)?\s*(?:ml|g|gr)$", "", dl, flags=re.I).strip()
            if comp:
                clean_components.append(comp)

        desc_text = " + ".join(dish_lines)
        if total_weight:
            desc_text = f"{desc_text} ({total_weight})"

        items.append({
            "name": offer_title[:240],
            "sectionName": "Ofertele Zilei",
            "description": desc_text[:500],
            "price": price,
            "currency": "RON",
            "weightText": total_weight,
            "category": "Ofertele Zilei",
            "tags": tags,
            "available": True,
            "sortOrder": len(items),
            "ingredients": make_ingredients(clean_components),
        })

    if not items:
        detail = ", ".join(stale_notes[:4]) if stale_notes else "no fresh offers"
        return SourceResult(
            [],
            [f"bistro-one: SKIPPED ({detail} != target {target_date.isoformat()})"],
            http_status=200,
            outcome="stale",
        )

    if prices_seen:
        min_p, max_p = min(prices_seen), max(prices_seen)
        fmt_p = lambda v: str(int(v)) if v.is_integer() else f"{v:.2f}".replace(".", ",")
        price_range = f"{fmt_p(min_p)} lei" if min_p == max_p else f"{fmt_p(min_p)}–{fmt_p(max_p)} lei"
        menu_name = f"Ofertele Zilei ({price_range})"
    else:
        menu_name = "Ofertele Zilei"

    restaurant = {
        "restaurantKey": "bistro-one",
        "name": "Bistro One",
        "addressLine": "Str. Aurel Suciu nr. 9, Mărăști, Cluj-Napoca",
        "city": "Cluj-Napoca",
        "latitude": 46.7779,
        "longitude": 23.6132,
        "websiteUrl": cat_url,
    }
    iso = target_date.isoformat()
    payload = {
        "restaurant": restaurant,
        "menuKey": f"bistro-one-meniul-zilei-{iso}",
        "menuName": menu_name,
        "menuType": "DAILY",
        "freshness": "VERIFIED_TODAY",
        "servingHours": "10:30–15:30 (L–V)",
        "sourceUrl": cat_url,
        "validFrom": iso,
        "validTo": iso,
        "replaceItems": True,
        "items": items,
    }
    return SourceResult(
        [payload],
        [f"bistro-one: verified fresh ({latest_mod_dt.isoformat() if latest_mod_dt else 'n/a'} -> {iso}), {len(items)} daily offers ({menu_name})"],
        http_status=200,
        outcome="parsed",
        published_at=latest_mod_dt,
        confirmed_dates={iso},
    )


# ------------------------------------------------------------------ Source 6: Chios Restaurant (dated PDF with full ingredients & allergens)

def parse_chios_date_range(text: str, ref_year: int) -> Optional[Tuple[dt.date, dt.date]]:
    # Matches "7-18 decembrie" or "25 noiembrie - 5 decembrie"
    m_same = re.search(r"(\d{1,2})\s*[-–—]\s*(\d{1,2})\s+([a-zA-ZăâîșțĂÂÎȘȚ]+)", text)
    if m_same:
        mon = ROMANIAN_MONTHS.get(norm_ascii(m_same.group(3)))
        if mon:
            d1, d2 = int(m_same.group(1)), int(m_same.group(2))
            try:
                return dt.date(ref_year, mon, d1), dt.date(ref_year, mon, d2)
            except ValueError:
                pass
    m_cross = re.search(
        r"(\d{1,2})\s+([a-zA-ZăâîșțĂÂÎȘȚ]+)\s*[-–—]\s*(\d{1,2})\s+([a-zA-ZăâîșțĂÂÎȘȚ]+)",
        text,
    )
    if m_cross:
        mon1 = ROMANIAN_MONTHS.get(norm_ascii(m_cross.group(2)))
        mon2 = ROMANIAN_MONTHS.get(norm_ascii(m_cross.group(4)))
        if mon1 and mon2:
            y2 = ref_year + 1 if mon2 < mon1 else ref_year
            try:
                return dt.date(ref_year, mon1, int(m_cross.group(1))), dt.date(y2, mon2, int(m_cross.group(3)))
            except ValueError:
                pass
    return None


def infer_chios_diet_tags(name: str, ing_list: List[str]) -> Optional[str]:
    blob = norm_ascii(name + " " + " ".join(ing_list))
    meat_terms = ("pui", "porc", "vita", "ciolan", "afumat", "carne", "guanciale", "bacon", "somon", "ton", "peste", "curcan", "carnaciori", "meatball")
    if any(t in blob for t in meat_terms):
        return None
    dairy_egg = ("lapte", "smantana", "unt", "parmezan", "branza", "ou", "oua", "mozzarella", "telemea", "iaurt", "lactoza")
    if any(t in blob for t in dairy_egg):
        return "vegetarian"
    return "de-post,vegetarian,vegan"


def fetch_chios(target_date: dt.date, single_day: bool, src_state: Dict[str, Any], use_cache: bool = True) -> SourceResult:
    page_url = "https://www.chios.ro/meniul-zilei/"
    status, headers, body = fetch_url(page_url, cache_entry=None)
    if status != 200:
        return SourceResult([], [f"chios: HTTP {status}"], http_status=status, outcome="error")
    html = body.decode("utf-8", errors="replace")
    pdf_m = re.search(r'href="(https://(?:www\.)?chios\.ro/wp-content/uploads/[^"]*Meniul[^"]*\.pdf)"', html, re.I)
    if not pdf_m:
        return SourceResult([], ["chios: PDF link not found"], http_status=200, outcome="error")
    pdf_url = hmod.unescape(pdf_m.group(1))
    cache = src_state.get("httpCache", {}).get(pdf_url) if use_cache else None
    p_status, p_hdrs, pdf_bytes = fetch_url(pdf_url, cache_entry=cache)
    if p_status == 304:
        return SourceResult([], ["chios: PDF HTTP 304 Not Modified"], http_status=304, outcome="not_modified")
    if p_status != 200 or not pdf_bytes.startswith(b"%PDF"):
        return SourceResult([], [f"chios: PDF HTTP {p_status}"], http_status=p_status, outcome="error")
    if not shutil.which("pdftotext"):
        return SourceResult([], ["chios: pdftotext missing"], http_status=200, outcome="error")
    update_http_cache(src_state, pdf_url, p_hdrs)

    with tempfile.NamedTemporaryFile(suffix=".pdf", delete=False) as tf:
        tf.write(pdf_bytes)
        pdf_path = tf.name
    try:
        text = subprocess.check_output(["pdftotext", pdf_path, "-"], text=True, stderr=subprocess.DEVNULL)
    finally:
        try:
            os.unlink(pdf_path)
        except OSError:
            pass

    dr = parse_chios_date_range(text[:500], target_date.year)
    if not dr:
        return SourceResult([], ["chios: no explicit date range in PDF"], http_status=200, outcome="stale")
    start_date, end_date = dr
    if end_date < target_date:
        return SourceResult([], [f"chios: PDF expired ({start_date}..{end_date} < {target_date})"], http_status=200, outcome="stale")

    price_m = re.search(r"(\d{2}(?:[.,]\d{1,2})?)\s*(?:ron|lei)", text[:600], re.I)
    price = float(price_m.group(1).replace(",", ".")) if price_m else 40.9

    # Parse clean single-column "Declarații nutriționale" section on page 2
    idx = text.find("Declarații nutriționale")
    sec_text = text[idx:] if idx != -1 else text
    lines = [re.sub(r"\s+", " ", l).strip() for l in sec_text.splitlines()]

    def is_heading_caps(s: str) -> bool:
        letters = [ch for ch in s if ch.isalpha()]
        return len(letters) >= 4 and all(ch.isupper() for ch in letters) and not s.startswith("UE")

    items: List[Dict[str, Any]] = []
    cur_course = "Felul 1"
    i = 0
    order = 0
    while i < len(lines):
        line = lines[i]
        if not line:
            i += 1
            continue
        if re.match(r"^Felul\s*[12]$", line, re.I):
            cur_course = line
            i += 1
            continue
        if is_heading_caps(line):
            title_parts = [line]
            j = i + 1
            while j < len(lines) and (not lines[j] or is_heading_caps(lines[j])):
                if lines[j]:
                    title_parts.append(lines[j])
                j += 1
            dish_name = " ".join(title_parts).title()
            dish_name = dish_name.replace("Și", "și").replace("Cu", "cu").replace("De", "de").replace("În", "în").replace("À La", "à la")
            ing_lines: List[str] = []
            weight_text: Optional[str] = None
            allergen_raw: List[str] = []
            in_nutrition = False
            while j < len(lines):
                nxt = lines[j]
                if re.match(r"^Felul\s*[12]$", nxt, re.I) or is_heading_caps(nxt):
                    break
                if not nxt:
                    j += 1
                    continue
                low_n = norm_ascii(nxt)
                if low_n.startswith("valori nutritionale"):
                    in_nutrition = True
                elif low_n.startswith("alergeni:"):
                    allergen_raw.append(nxt.split(":", 1)[1].strip())
                elif not in_nutrition and re.match(r"^\d+(?:\s*/\s*\d+)?\s*(?:g|gr|ml)$", low_n):
                    weight_text = nxt
                elif not in_nutrition:
                    ing_lines.append(nxt)
                j += 1
            raw_ings = [p.strip() for p in re.split(r"[,;]", " ".join(ing_lines)) if p.strip()]
            raw_ings = [re.sub(r"vinetePD", "vinete", r) for r in raw_ings]
            extra_algs = []
            for a_str in allergen_raw:
                for tok in re.split(r"[,;]", a_str):
                    code = infer_allergen_code(tok)
                    if code:
                        extra_algs.append((tok.strip(), code))
            section_name = f"{cur_course} (la alegere · {price:.1f} lei)".replace(".", ",")
            items.append({
                "name": dish_name[:240],
                "sectionName": section_name,
                "description": (
                    f"Meniu complet 1x Felul 1 + 1x Felul 2 ({price:.1f} lei)".replace(".", ",")
                    if order == 0 else "Opțiune din Meniul Zilei (40,9 lei)"
                ),
                "price": price if order == 0 else None,
                "currency": "RON",
                "weightText": weight_text,
                "category": cur_course,
                "tags": infer_chios_diet_tags(dish_name, raw_ings),
                "available": True,
                "sortOrder": order,
                "ingredients": make_ingredients(raw_ings, extra_algs),
            })
            order += 1
            i = j
            continue
        i += 1

    if not items:
        return SourceResult([], ["chios: could not parse dishes from PDF"], http_status=200, outcome="error")

    lm_dt: Optional[dt.datetime] = None
    if p_hdrs.get("last-modified"):
        try:
            lm_dt = email.utils.parsedate_to_datetime(p_hdrs["last-modified"]).astimezone(BUCHAREST_TZ)
        except Exception:
            pass

    restaurant = {
        "restaurantKey": "chios",
        "name": "Chios Restaurant",
        "addressLine": "Parcul Central Simion Bărnuțiu, Cluj-Napoca",
        "city": "Cluj-Napoca",
        "latitude": 46.7689,
        "longitude": 23.5777,
        "websiteUrl": page_url,
    }
    payloads: List[Dict[str, Any]] = []
    confirmed: Set[str] = set()
    for day_date in target_week_dates(target_date, single_day):
        if day_date < start_date or day_date > end_date:
            continue
        iso = day_date.isoformat()
        confirmed.add(iso)
        payloads.append({
            "restaurant": restaurant,
            "menuKey": f"chios-meniul-zilei-{iso}",
            "menuName": f"Meniul Zilei ({price:.1f} lei)".replace(".", ","),
            "menuType": "DAILY",
            "freshness": "VERIFIED_TODAY",
            "servingHours": "12:00–16:00",
            "sourceUrl": page_url,
            "validFrom": iso,
            "validTo": iso,
            "replaceItems": True,
            "items": items,
        })
    return SourceResult(
        payloads,
        [f"chios: parsed {len(items)} dishes for {len(payloads)} days ({start_date}..{end_date}, {price} lei)"],
        http_status=200,
        outcome="parsed",
        published_at=lm_dt,
        confirmed_dates=confirmed,
    )


# ------------------------------------------------------------------ Source 7: Stradale Emerson (daily HTML with explicit date)

def fetch_stradale_emerson(target_date: dt.date, _single_day: bool, src_state: Dict[str, Any], use_cache: bool = True) -> SourceResult:
    url = "https://stradale.ro/locatie/stradale-emerson/"
    cache = src_state.get("httpCache", {}).get(url) if use_cache else None
    status, headers, body = fetch_url(url, cache_entry=cache)
    if status == 304:
        return SourceResult([], ["stradale-emerson: HTTP 304 Not Modified"], http_status=304, outcome="not_modified")
    if status != 200:
        return SourceResult([], [f"stradale-emerson: HTTP {status}"], http_status=status, outcome="error")
    update_http_cache(src_state, url, headers)

    lines = strip_html_to_lines(body.decode("utf-8", errors="replace"))
    # Look for explicit date header like "MARTI / 08.12.2026"
    menu_date: Optional[dt.date] = None
    start_idx = -1
    for idx, line in enumerate(lines):
        dm = re.search(r"(\d{1,2})\.(\d{1,2})\.(\d{4})", line)
        if dm and any(d in norm_ascii(line) for d in ("luni", "marti", "miercuri", "joi", "vineri")):
            menu_date = dt.date(int(dm.group(3)), int(dm.group(2)), int(dm.group(1)))
            start_idx = idx + 1
            break
    if not menu_date:
        return SourceResult([], ["stradale-emerson: no explicit daily date header found"], http_status=200, outcome="stale")
    if menu_date != target_date:
        return SourceResult(
            [],
            [f"stradale-emerson: SKIPPED date {menu_date.isoformat()} != target {target_date.isoformat()}"],
            http_status=200,
            outcome="stale",
        )

    allowed_sections = {"supe / ciorbe", "salate", "feluri principale", "garnituri", "pizza"}
    items: List[Dict[str, Any]] = []
    cur_section = "Meniul zilei"
    order = 0
    i = start_idx
    while i < len(lines):
        line = lines[i]
        low = norm_ascii(line)
        if low.startswith("mic dejun") or low.startswith("contact") or low.startswith("luni – vineri") or low.startswith("luni - vineri"):
            break
        if low in allowed_sections:
            cur_section = line
            i += 1
            continue
        # Expect triplet: Dish name, weight (e.g. "350g"), price ("16 lei")
        if i + 2 < len(lines) and re.match(r"^\d+(?:[.,]\d+)?\s*(?:lei|ron)$", norm_ascii(lines[i + 2])):
            name = line
            weight = lines[i + 1] if re.match(r"^\d+.*(?:g|ml|buc)$", norm_ascii(lines[i + 1])) else None
            price_val = float(re.search(r"\d+(?:[.,]\d+)?", lines[i + 2]).group(0).replace(",", "."))
            tags = "de-post,vegetarian,vegan" if "(post)" in low or "de post" in low else None
            items.append({
                "name": name[:240],
                "sectionName": cur_section,
                "price": price_val,
                "currency": "RON",
                "weightText": weight,
                "category": cur_section,
                "tags": tags,
                "available": True,
                "sortOrder": order,
            })
            order += 1
            i += 3
            continue
        i += 1

    if not items:
        return SourceResult([], ["stradale-emerson: 0 items parsed"], http_status=200, outcome="error")

    lm_dt: Optional[dt.datetime] = None
    if headers.get("last-modified"):
        try:
            lm_dt = email.utils.parsedate_to_datetime(headers["last-modified"]).astimezone(BUCHAREST_TZ)
        except Exception:
            pass

    iso = menu_date.isoformat()
    payload = {
        "restaurant": {
            "restaurantKey": "stradale-emerson",
            "name": "Stradale Emerson",
            "addressLine": "Str. Emerson 4 (Tetarom II), Cluj-Napoca",
            "city": "Cluj-Napoca",
            "latitude": 46.7945,
            "longitude": 23.6612,
            "websiteUrl": url,
        },
        "menuKey": f"stradale-emerson-meniul-zilei-{iso}",
        "menuName": f"Meniul zilei ({iso})",
        "menuType": "DAILY",
        "freshness": "VERIFIED_TODAY",
        "servingHours": "10:00–15:30",
        "sourceUrl": url,
        "validFrom": iso,
        "validTo": iso,
        "replaceItems": True,
        "items": items,
    }
    return SourceResult(
        [payload],
        [f"stradale-emerson: verified date {iso}, {len(items)} items"],
        http_status=200,
        outcome="parsed",
        published_at=lm_dt,
        confirmed_dates={iso},
    )


# ------------------------------------------------------------------ Source 8: Apetit Catering (dated weekly PDF with full ingredients)

def fetch_apetit_catering(target_date: dt.date, single_day: bool, src_state: Dict[str, Any], use_cache: bool = True) -> SourceResult:
    home_url = "https://apetit-catering.ro/"
    status, _, body = fetch_url(home_url, cache_entry=None)
    if status != 200:
        return SourceResult([], [f"apetit-catering: HTTP {status}"], http_status=status, outcome="error")
    html = body.decode("utf-8", errors="replace")
    pdf_m = re.search(r"""href=["'](https?://(?:www\.)?apetit-catering\.ro/wp-content/uploads/[^"']*Meniu[^"']*\.pdf)["']""", html, re.I)
    if not pdf_m:
        return SourceResult([], ["apetit-catering: weekly PDF link not found"], http_status=200, outcome="error")
    pdf_url = hmod.unescape(pdf_m.group(1))

    # Extract explicit date range from filename like Meniu-07.12-11.12-1.pdf
    dm = re.search(r"(\d{1,2})\.(\d{1,2})\s*[-_]\s*(\d{1,2})\.(\d{1,2})", pdf_url)
    if not dm:
        return SourceResult([], [f"apetit-catering: no dates in PDF URL {pdf_url}"], http_status=200, outcome="stale")
    y_m = re.search(r"/uploads/(\d{4})/", pdf_url)
    year = int(y_m.group(1)) if y_m else target_date.year
    d1, m1, d2, m2 = int(dm.group(1)), int(dm.group(2)), int(dm.group(3)), int(dm.group(4))
    start_date = dt.date(year, m1, d1)
    end_date = dt.date(year + 1 if m2 < m1 else year, m2, d2)
    if end_date < target_date:
        return SourceResult([], [f"apetit-catering: PDF expired ({start_date}..{end_date} < {target_date})"], http_status=200, outcome="stale")

    cache = src_state.get("httpCache", {}).get(pdf_url) if use_cache else None
    p_status, p_hdrs, pdf_bytes = fetch_url(pdf_url, cache_entry=cache)
    if p_status == 304:
        return SourceResult([], ["apetit-catering: PDF HTTP 304 Not Modified"], http_status=304, outcome="not_modified")
    if p_status != 200 or not pdf_bytes.startswith(b"%PDF"):
        return SourceResult([], [f"apetit-catering: PDF HTTP {p_status}"], http_status=p_status, outcome="error")
    if not shutil.which("pdftotext"):
        return SourceResult([], ["apetit-catering: pdftotext missing"], http_status=200, outcome="error")
    update_http_cache(src_state, pdf_url, p_hdrs)

    with tempfile.NamedTemporaryFile(suffix=".pdf", delete=False) as tf:
        tf.write(pdf_bytes)
        pdf_path = tf.name
    try:
        text = subprocess.check_output(["pdftotext", "-layout", pdf_path, "-"], text=True, stderr=subprocess.DEVNULL)
    finally:
        try:
            os.unlink(pdf_path)
        except OSError:
            pass

    by_weekday: Dict[int, List[Dict[str, Any]]] = {}
    cur_day: Optional[int] = None
    day_re = re.compile(r"\b(Luni|Marti|Marți|Miercuri|Joi|Vineri)\s*-\s*pranz", re.I)
    item_re = re.compile(r"^\s*(?:Supe|Fel\s*2|Desert)?\s+(Sa1|Va1|Sa2|Mz1|Mz2|Va2|D)\s+(.+)$")
    stop_row_re = re.compile(r"^\s*(?:Meniul\s+zilei|Salate|Supe|Fel\s*2|Desert)\b|\b(?:A[1-5]|M)\b", re.I)

    raw_lines = text.splitlines()
    idx = 0
    while idx < len(raw_lines):
        raw_line = raw_lines[idx]
        dm_line = day_re.search(raw_line)
        if dm_line:
            dk = norm_ascii(dm_line.group(1))
            cur_day = WEEKDAY_NAMES_RO.get(dk)
            if cur_day is not None:
                by_weekday.setdefault(cur_day, [])
            idx += 1
            continue
        if cur_day is None:
            idx += 1
            continue
        if "preparatele sa1" in norm_ascii(raw_line):
            break
        im = item_re.match(raw_line)
        if not im:
            idx += 1
            continue
        code = im.group(1)
        rest = im.group(2)

        # Collect continuation lines belonging to this dish row
        block_lines = [raw_line]
        nxt_idx = idx + 1
        while nxt_idx < len(raw_lines):
            nl = raw_lines[nxt_idx]
            if (
                not nl.strip()
                or day_re.search(nl)
                or item_re.match(nl)
                or "preparatele sa1" in norm_ascii(nl)
                or re.match(r"^\s*(?:Meniul\s+zilei|Salate)\b", nl, re.I)
                or re.match(r"^\s+M\s+\d", nl)
            ):
                break
            block_lines.append(nl)
            nxt_idx += 1
        idx = nxt_idx

        # Extract weight and price from right-hand columns (col >= 115) across the block
        right_cols = " ".join(bl[115:] for bl in block_lines if len(bl) > 115)
        wm = re.search(r"(\d{3}(?:/\d{2,3})?)\s*(?:[^a-z0-9]{0,20}(?:[a-z,.\s]{0,16}))?\b(ml|gr)\b", right_cols, re.I)
        weight_text = f"{wm.group(1)} {wm.group(2).lower()}" if wm else None
        # Remove 3-digit gramaj tokens (e.g. 400, 180/220, 150/340) before matching 2-digit price
        price_scan = re.sub(r"\d{3}(?:/\d{2,3})?", " ", right_cols)
        price_val: Optional[float] = None
        for pm in re.finditer(r"(?<!\d)(\d{1,2}(?:[.,]5)?)(?!\d)", price_scan):
            cand = float(pm.group(1).replace(",", "."))
            if 8.0 <= cand <= 55.0:
                price_val = cand
                break

        # Clean dish title & parenthesized ingredients from first line (+ clean wrapped text)
        ing_m = re.search(r"\(([^)]+)", rest)
        if ing_m:
            dish_title = rest[:ing_m.start()].strip(" -–—")
            ing_text = ing_m.group(1)
            ing_text = re.sub(r"\b\d+(?:/\d+)?\s*(?:ml|gr|g)\b", "", ing_text, flags=re.I)
            ing_text = re.sub(r"\b\d{2,3}(?:/\d{2,3})?\b", "", ing_text)
            raw_ings = [p.strip() for p in re.split(r"[,;]", ing_text) if len(p.strip()) >= 2]
        else:
            dish_title = re.sub(r"\s+\d+(?:/\d+)?\s*(?:ml|gr|g).*$", "", rest, flags=re.I).strip()
            raw_ings = []
        dish_title = re.sub(r"\s{2,}.*$", "", dish_title).strip()
        if not dish_title:
            continue
        sec = "Supe / Ciorbe" if code in ("Sa1", "Va1") else ("Desert" if code == "D" else "Fel principal")
        low_t = norm_ascii(dish_title)
        tags = None
        if "post" in low_t:
            tags = "de-post,vegetarian,vegan"
        elif code in ("Va1", "Va2"):
            tags = "vegetarian"
        by_weekday[cur_day].append({
            "name": dish_title[:240],
            "sectionName": sec,
            "price": price_val,
            "currency": "RON",
            "weightText": weight_text,
            "category": sec,
            "tags": tags,
            "available": True,
            "sortOrder": len(by_weekday[cur_day]),
            "ingredients": make_ingredients(raw_ings),
        })

    restaurant = {
        "restaurantKey": "apetit-catering",
        "name": "Apetit Catering",
        "addressLine": "Str. Petőfi Sándor nr. 20, Centru, Cluj-Napoca",
        "city": "Cluj-Napoca",
        "latitude": 46.7644,
        "longitude": 23.5882,
        "websiteUrl": home_url,
    }
    payloads: List[Dict[str, Any]] = []
    confirmed: Set[str] = set()
    for day_idx, items in sorted(by_weekday.items()):
        if not items:
            continue
        day_date = start_date + dt.timedelta(days=day_idx)
        if single_day and day_date != target_date:
            continue
        if not single_day and day_date < target_date:
            continue
        iso = day_date.isoformat()
        confirmed.add(iso)
        payloads.append({
            "restaurant": restaurant,
            "menuKey": f"apetit-catering-meniul-zilei-{iso}",
            "menuName": "Meniul zilei (15–41 lei)",
            "menuType": "DAILY",
            "freshness": "VERIFIED_TODAY",
            "servingHours": "08:00–13:00 (comenzi)",
            "sourceUrl": pdf_url,
            "validFrom": iso,
            "validTo": iso,
            "replaceItems": True,
            "items": items,
        })
    return SourceResult(
        payloads,
        [f"apetit-catering: parsed {len(payloads)} verified daily menus ({start_date}..{end_date})"],
        http_status=200,
        outcome="parsed" if payloads else "stale",
        confirmed_dates=confirmed,
    )


# ------------------------------------------------------------------ Source 9: Casa Goia (Mărăști, 23-37 RON, full ingredients + kcal)

def fetch_casa_goia(target_date: dt.date, _single_day: bool, src_state: Dict[str, Any], use_cache: bool = True) -> SourceResult:
    url = "https://casa-goia.ro/meniul-zilei/"
    cache = src_state.get("httpCache", {}).get(url) if use_cache else None
    status, headers, body = fetch_url(url, cache_entry=cache)
    if status == 304:
        return SourceResult([], ["casa-goia: HTTP 304 Not Modified"], http_status=304, outcome="not_modified")
    if status != 200:
        return SourceResult([], [f"casa-goia: HTTP {status}"], http_status=status, outcome="error")
    update_http_cache(src_state, url, headers)
    lines = strip_html_to_lines(body.decode("utf-8", errors="replace"))

    items: List[Dict[str, Any]] = []
    i = 0
    order = 0
    while i < len(lines):
        line = lines[i]
        if line.startswith("LISTA CU GRUPELE"):
            break
        if line.startswith("Meniu ") and i + 2 < len(lines):
            title = line
            weight_kcal = lines[i + 1] if re.search(r"\d+\s*g", lines[i + 1], re.I) else None
            ing_text = ""
            alg_text = ""
            price_val: Optional[float] = None
            j = i + 1
            while j < len(lines):
                nxt = lines[j]
                if j > i and (nxt.startswith("Meniu ") or nxt.startswith("LISTA CU GRUPELE")):
                    break
                low_n = norm_ascii(nxt)
                if low_n.startswith("ingrediente:"):
                    ing_text = nxt.split(":", 1)[1].strip()
                elif low_n.startswith("alergeni:"):
                    alg_text = nxt.split(":", 1)[1].strip()
                elif low_n.startswith("pret:"):
                    pm = re.search(r"(\d+(?:[.,]\d{1,2})?)", nxt)
                    if pm:
                        price_val = float(pm.group(1).replace(",", "."))
                j += 1
            if price_val is not None:
                raw_ings = [p.strip() for p in re.split(r"[,;.]", ing_text) if p.strip() and not norm_ascii(p).startswith("plus suc")]
                extra_algs = []
                for tok in re.split(r"[,;.]", alg_text):
                    code = infer_allergen_code(tok)
                    if code:
                        extra_algs.append((tok.strip(), code))
                low_all = norm_ascii(title + " " + ing_text)
                has_meat = any(m in low_all for m in ("pui", "vita", "porc", "bacon", "sunca", "peste", "ton"))
                has_dairy_egg = any(d in low_all for d in ("mozzarella", "cheddar", "branza", "ou", "maioneza", "lapte", "smantana"))
                tags = None if has_meat else ("vegetarian" if has_dairy_egg else "de-post,vegetarian,vegan")
                items.append({
                    "name": title[:240],
                    "sectionName": "Meniul Zilei (23–37 lei)",
                    "description": weight_kcal,
                    "price": price_val,
                    "currency": "RON",
                    "weightText": weight_kcal.split("/")[0].strip() if weight_kcal else None,
                    "category": "Meniul zilei",
                    "tags": tags,
                    "available": True,
                    "sortOrder": order,
                    "ingredients": make_ingredients(raw_ings, extra_algs),
                })
                order += 1
            i = j
            continue
        i += 1

    if not items:
        return SourceResult([], ["casa-goia: 0 menus parsed"], http_status=200, outcome="error")

    mon = week_monday(target_date)
    fri = mon + dt.timedelta(days=4)
    payload = {
        "restaurant": {
            "restaurantKey": "casa-goia",
            "name": "Casa Goia",
            "addressLine": "Str. Aurel Vlaicu nr. 10, Mărăști, Cluj-Napoca",
            "city": "Cluj-Napoca",
            "latitude": 46.7779,
            "longitude": 23.6213,
            "websiteUrl": url,
        },
        "menuKey": "casa-goia-pranz-fix",
        "menuName": "Meniul Zilei (23–37 lei)",
        "menuType": "WEEKLY",
        "freshness": "FIXED_LUNCH",
        "servingHours": "09:00–16:00 (L–V)",
        "sourceUrl": url,
        "validFrom": mon.isoformat(),
        "validTo": fri.isoformat(),
        "replaceItems": True,
        "items": items,
    }
    return SourceResult(
        [payload],
        [f"casa-goia: parsed {len(items)} lunch combos (23–37 lei) with ingredients & kcal"],
        http_status=200,
        outcome="parsed",
        confirmed_dates={target_date.isoformat()},
    )


# ------------------------------------------------------------------ Source 10: Marty Restaurants (live Out4Food modifierGroups JSON)

def fetch_marty(target_date: dt.date, single_day: bool, src_state: Dict[str, Any], use_cache: bool = True) -> SourceResult:
    url = "https://martydelivery.ro/meniu-restaurant/meniul-zilei"
    cache = src_state.get("httpCache", {}).get(url) if use_cache else None
    status, headers, body = fetch_url(url, cache_entry=cache)
    if status == 304:
        return SourceResult([], ["marty: HTTP 304 Not Modified"], http_status=304, outcome="not_modified")
    if status != 200:
        return SourceResult([], [f"marty: HTTP {status}"], http_status=status, outcome="error")
    update_http_cache(src_state, url, headers)
    raw = body.decode("utf-8", errors="replace")
    m = re.search(r"var modifierGroups\s*=\s*(\[.*?\]);", raw, re.S)
    if not m:
        return SourceResult([], ["marty: modifierGroups JSON not found"], http_status=200, outcome="error")
    try:
        groups = json.loads(m.group(1))
    except Exception as exc:
        return SourceResult([], [f"marty: JSON parse error {exc}"], http_status=200, outcome="error")

    # Try to read live combo price if rendered during lunch hours
    combo_price: Optional[float] = None
    pm = re.search(r'class="[^"]*price[^"]*"[^>]*>\s*(\d{2}(?:[.,]\d{1,2})?)\s*(?:lei|ron)', raw, re.I)
    if pm:
        try:
            v = float(pm.group(1).replace(",", "."))
            if 25.0 <= v <= 65.0:
                combo_price = v
        except ValueError:
            pass

    items: List[Dict[str, Any]] = []
    order = 0
    for g in groups:
        gname = str(g.get("name") or "")
        if gname == "Fel1 MP Marty":
            sec = "Felul 1 (Meniul Zilei)"
        elif gname == "Fel2 MP Marty":
            sec = "Felul 2 (Meniul Zilei)"
        else:
            continue
        for it in g.get("items", []):
            name = re.sub(r"\s+", " ", str(it.get("name") or "")).strip()
            if not name:
                continue
            low = norm_ascii(name)
            tags = None
            if "post" in low:
                tags = "de-post,vegetarian,vegan"
            elif "mamaliga cu branza" in low or "salata" in low:
                tags = "vegetarian"
            items.append({
                "name": name[:240],
                "sectionName": sec,
                "description": (
                    "Alege 1x Felul 1 + 1x Felul 2 (disponibil L–V la prânz în locațiile Marty și pe martydelivery.ro)"
                    if order == 0 else None
                ),
                "price": combo_price if order == 0 else None,
                "currency": "RON",
                "weightText": str(it.get("weight") or "").strip() or None,
                "category": sec,
                "tags": tags,
                "available": True,
                "sortOrder": order,
            })
            order += 1

    if not items:
        return SourceResult([], ["marty: no Fel1/Fel2 items found"], http_status=200, outcome="stale")

    restaurant = {
        "restaurantKey": "marty",
        "name": "Marty Restaurants",
        "addressLine": "Piața Muzeului / Zorilor Sigma / Platinia, Cluj-Napoca",
        "city": "Cluj-Napoca",
        "latitude": 46.7712,
        "longitude": 23.5906,
        "websiteUrl": url,
    }
    payloads: List[Dict[str, Any]] = []
    confirmed: Set[str] = set()
    for day_date in target_week_dates(target_date, single_day):
        iso = day_date.isoformat()
        confirmed.add(iso)
        payloads.append({
            "restaurant": restaurant,
            "menuKey": f"marty-meniul-zilei-{iso}",
            "menuName": "Meniul Zilei Marty",
            "menuType": "DAILY",
            "freshness": "WEEKLY_SCHEDULE",
            "servingHours": "11:30–16:00 (L–V)",
            "sourceUrl": url,
            "validFrom": iso,
            "validTo": iso,
            "replaceItems": True,
            "items": items,
        })
    return SourceResult(
        payloads,
        [f"marty: parsed {len(items)} lunch options (Fel1+Fel2) for {len(payloads)} days"],
        http_status=200,
        outcome="parsed",
        confirmed_dates=confirmed,
    )


# ------------------------------------------------------------------ Source 11: Bruto Record Park (live JSON /data/menu.php)

_MEAT_HINTS = (
    "pui", "porc", "vita", "curcan", "ciolan", "carne", "carnat", "sunca", "bacon",
    "kofta", "pulled", "gulas", "somon", "peste", "ton", "salau", "cod", "ficat",
    "burta", "mititei", "mici", "piept", "pulpe", "coaste", "rata", "miel", "vitel",
    "snitel", "chiftele", "friptura", "tocana", "costita", "pasare", "creveti",
)


def _looks_meat_free_lunch(text: str) -> bool:
    low = norm_ascii(text)
    if not low:
        return False
    tokens = set(re.findall(r"[a-z]+", low))
    for kw in _MEAT_HINTS:
        if kw in tokens or (len(kw) >= 5 and kw in low):
            return False
    veg_cues = (
        "legume", "conopida", "falafel", "fasole", "cartofi", "mazare", "ciuperci",
        "dovlecel", "vinete", "humus", "hummus", "branza", "cascaval", "spanac",
        "linte", "naut", "telina", "post", "vegan", "vegetarian", "cous", "cuscus",
        "paste", "tagliatelle", "spaghete", "orez", "salata", "sfecla", "varza", "mamaliga",
    )
    return any(c in low for c in veg_cues)


def _ro_sentence_case(raw: str) -> str:
    s = re.sub(r"\s+", " ", (raw or "")).strip(" -–—.,;:")
    if not s:
        return ""
    letters = [c for c in s if c.isalpha()]
    if letters and sum(1 for c in letters if c.isupper()) / len(letters) > 0.72:
        s = s[0].upper() + s[1:].lower()
    elif s[0].islower():
        s = s[0].upper() + s[1:]
    return s


def fetch_bruto(target_date: dt.date, single_day: bool, src_state: Dict[str, Any], use_cache: bool = True) -> SourceResult:
    url = "https://brutofood.ro/data/menu.php"
    cache = src_state.get("httpCache", {}).get(url) if use_cache else None
    status, headers, body = fetch_url(url, cache_entry=cache)
    if status == 304:
        return SourceResult([], ["bruto: HTTP 304 Not Modified"], http_status=304, outcome="not_modified")
    if status != 200:
        return SourceResult([], [f"bruto: HTTP {status}"], http_status=status, outcome="error")
    update_http_cache(src_state, url, headers)
    try:
        data = json.loads(body.decode("utf-8", errors="replace"))
    except Exception as exc:
        return SourceResult([], [f"bruto: JSON parse error {exc}"], http_status=200, outcome="error")

    content_rows: List[Dict[str, Any]] = []
    for top in data if isinstance(data, list) else []:
        for sc in top.get("subcategories") or []:
            if "pranz" not in norm_ascii(sc.get("title") or ""):
                continue
            for ss in sc.get("subsubcategories") or []:
                if "menu of the day" in norm_ascii(ss.get("title") or "") or "meniul zilei" in norm_ascii(ss.get("title") or ""):
                    content_rows = ss.get("content") or []
                    break

    if not content_rows:
        return SourceResult([], ["bruto: Menu of the Day section not found"], http_status=200, outcome="stale")

    serving_hours = "11:00–15:00 (L–V)"
    by_weekday: Dict[int, List[Dict[str, Any]]] = {}
    cur_wd: Optional[int] = None
    for row in content_rows:
        rtype = (row.get("type") or "").strip().lower()
        title = re.sub(r"\s+", " ", str(row.get("title") or "")).strip()
        if rtype == "superhead" and title:
            hm = re.search(r"(\d{1,2}:\d{2})\s*[-–]\s*(\d{1,2}:\d{2})", title)
            if hm:
                serving_hours = f"{hm.group(1)}–{hm.group(2)} (L–V)"
            continue
        if rtype == "head":
            wd_norm = norm_ascii(title)
            cur_wd = WEEKDAY_NAMES_RO.get(wd_norm)
            continue
        if rtype == "item" and cur_wd is not None and title:
            price_val: Optional[float] = None
            raw_p = str(row.get("price") or "").strip()
            pm = re.search(r"\d+(?:[.,]\d{1,2})?", raw_p)
            if pm:
                price_val = round(float(pm.group(0).replace(",", ".")), 2)
            clean_title = re.sub(r"\s*/\s*", " + ", title)
            tags_list: List[str] = []
            if row.get("isVegan"):
                tags_list.extend(["vegan", "vegetarian", "de-post"])
            elif _looks_meat_free_lunch(clean_title):
                tags_list.append("vegetarian")
            if row.get("isGlutenFree"):
                tags_list.append("fara-gluten")
            details = re.sub(r"\s+", " ", str(row.get("details") or "")).strip() or None
            alergens = [str(a).strip() for a in (row.get("alergens") or []) if str(a).strip()]
            ing_list = make_ingredients(re.split(r"[,;/+]+", details or clean_title),
                                        [(a, infer_allergen_code(a) or norm_ascii(a)) for a in alergens] if alergens else None)
            by_weekday.setdefault(cur_wd, []).append({
                "name": clean_title[:240],
                "sectionName": "Meniul zilei (complet)",
                "description": details,
                "price": price_val,
                "currency": "RON",
                "weightText": str(row.get("quantity") or "").strip() or None,
                "category": "Meniul zilei",
                "tags": ",".join(dict.fromkeys(tags_list)) if tags_list else None,
                "available": True,
                "sortOrder": len(by_weekday.get(cur_wd, [])),
                "ingredients": ing_list if ing_list else None,
            })

    restaurant = {
        "restaurantKey": "bruto",
        "name": "Bruto",
        "addressLine": "Str. Onisifor Ghibu nr. 20A (Record Park), Mărăști, Cluj-Napoca",
        "city": "Cluj-Napoca",
        "latitude": 46.77718,
        "longitude": 23.60178,
        "websiteUrl": "https://brutofood.ro/",
    }
    payloads: List[Dict[str, Any]] = []
    confirmed: Set[str] = set()
    for day_date in target_week_dates(target_date, single_day):
        day_items = by_weekday.get(day_date.weekday())
        if not day_items:
            continue
        iso = day_date.isoformat()
        confirmed.add(iso)
        prices = [it["price"] for it in day_items if isinstance(it.get("price"), (int, float))]
        price_hint = f" ({int(min(prices))}–{int(max(prices))} lei)" if prices and min(prices) != max(prices) else (f" ({int(prices[0])} lei)" if prices else "")
        payloads.append({
            "restaurant": restaurant,
            "menuKey": f"bruto-meniul-zilei-{iso}",
            "menuName": f"Meniul zilei{price_hint}",
            "menuType": "DAILY",
            "freshness": "WEEKLY_SCHEDULE",
            "servingHours": serving_hours,
            "sourceUrl": "https://brutofood.ro/#food-and-drinks",
            "validFrom": iso,
            "validTo": iso,
            "replaceItems": True,
            "items": day_items,
        })

    if not payloads:
        return SourceResult([], [f"bruto: no lunch options published for {target_date.isoformat()}"], http_status=200, outcome="stale")
    return SourceResult(
        payloads,
        [f"bruto: parsed {len(payloads)} weekday lunch menus (Record Park, 37–39 lei)"],
        http_status=200,
        outcome="parsed",
        confirmed_dates=confirmed,
    )


# ------------------------------------------------------------------ Source 12: K' la Cluj (strictly dated daily WooCommerce pages)

def _parse_ro_dated_heading(text: str) -> Optional[dt.date]:
    m = re.search(r"(\d{1,2})\s+([a-zA-ZăâîșțĂÂÎȘȚ]+)\s+(202\d)", text or "")
    if not m:
        return None
    day = int(m.group(1))
    month = ROMANIAN_MONTHS.get(norm_ascii(m.group(2)))
    year = int(m.group(3))
    if not month:
        return None
    try:
        return dt.date(year, month, day)
    except ValueError:
        return None


def fetch_k_la_cluj(target_date: dt.date, single_day: bool, src_state: Dict[str, Any], use_cache: bool = True) -> SourceResult:
    slugs_by_wd = {0: "luni", 1: "marti", 2: "miercuri", 3: "joi", 4: "vineri"}
    restaurant = {
        "restaurantKey": "k-la-cluj",
        "name": "K' la Cluj",
        "addressLine": "Str. Orăștiei nr. 10 (Parc Logistic Transilvania · livrare Cluj), Cluj-Napoca",
        "city": "Cluj-Napoca",
        "latitude": 46.77928,
        "longitude": 23.65627,
        "websiteUrl": "https://cateringcluj.ro/meniul-zilei/",
    }
    payloads: List[Dict[str, Any]] = []
    confirmed: Set[str] = set()
    notes: List[str] = []
    last_status = 200
    saw_not_modified = False

    for day_date in target_week_dates(target_date, single_day):
        slug = slugs_by_wd.get(day_date.weekday())
        if not slug:
            continue
        url = f"https://cateringcluj.ro/product/{slug}/"
        cache = src_state.get("httpCache", {}).get(url) if use_cache else None
        status, headers, body = fetch_url(url, cache_entry=cache)
        last_status = status
        if status == 304:
            saw_not_modified = True
            continue
        if status != 200:
            notes.append(f"k-la-cluj ({slug}): HTTP {status}")
            continue
        update_http_cache(src_state, url, headers)
        raw = body.decode("utf-8", errors="replace")

        head_m = re.search(r'<h2[^>]*class="[^"]*mz-menu-head[^"]*"[^>]*>(.*?)</h2>', raw, re.S | re.I)
        if not head_m:
            head_m = re.search(r"<h1[^>]*>(.*?)</h1>", raw, re.S | re.I)
        head_txt = hmod.unescape(re.sub(r"<[^>]+>", " ", head_m.group(1))) if head_m else ""
        page_date = _parse_ro_dated_heading(head_txt)
        if page_date != day_date:
            continue

        wrap_m = re.search(r'<div[^>]*class="[^"]*mz-menu-wrap[^"]*"[^>]*>(.*?)(?:<style|</form>)', raw, re.S | re.I)
        scope = wrap_m.group(1) if wrap_m else raw

        items: List[Dict[str, Any]] = []
        order = 0
        for grp_m in re.finditer(r'<section[^>]*class="[^"]*mz-group[^"]*"[^>]*>(.*?)</section>', scope, re.S | re.I):
            grp_html = grp_m.group(1)
            gt_m = re.search(r'<div[^>]*class="[^"]*mz-group-title[^"]*"[^>]*>(.*?)</div>', grp_html, re.S | re.I)
            raw_sec = hmod.unescape(re.sub(r"<[^>]+>", " ", gt_m.group(1))).strip() if gt_m else "Meniul zilei"
            sec_norm = norm_ascii(raw_sec)
            if "supe" in sec_norm or "ciorb" in sec_norm:
                sec_name = "Supe și ciorbe"
            elif "veg" in sec_norm:
                sec_name = "Opțiuni vegetariene / de post"
            elif "fel" in sec_norm:
                sec_name = "Feluri principale"
            elif "desert" in sec_norm:
                sec_name = "Desert"
            elif "salat" in sec_norm:
                sec_name = "Salate"
            else:
                sec_name = raw_sec

            for art_m in re.finditer(r'<article[^>]*class="[^"]*mz-item[^"]*"[^>]*>(.*?)</article>', grp_html, re.S | re.I):
                art = art_m.group(1)
                t_m = re.search(r'<div[^>]*class="[^"]*mz-title[^"]*"[^>]*>(.*?)</div>', art, re.S | re.I)
                p_m = re.search(r'<div[^>]*class="[^"]*mz-price[^"]*"[^>]*>(.*?)</div>', art, re.S | re.I)
                if not t_m:
                    continue
                full_title = hmod.unescape(re.sub(r"<[^>]+>", " ", t_m.group(1)))
                full_title = re.sub(r"\s+", " ", full_title).strip()
                price_val: Optional[float] = None
                if p_m:
                    pt = hmod.unescape(re.sub(r"<[^>]+>", " ", p_m.group(1)))
                    pm = re.search(r"(\d+(?:[.,]\d{1,2})?)", pt)
                    if pm:
                        price_val = round(float(pm.group(1).replace(",", ".")), 2)

                # Strip leading slot code (C1 -, F2 -, V1 -, D1 -, S0 -)
                code_m = re.match(r"^([A-Z]\d)\s*[-–—]\s*(.+)$", full_title)
                slot_code = code_m.group(1) if code_m else ""
                body_txt = code_m.group(2).strip() if code_m else full_title

                # Extract trailing weight (- 350 gr. / - 400ml.)
                weight_txt: Optional[str] = None
                wm = re.search(r"[-–—]\s*(\d+(?:/\d+)?)\s*(gr?\.?|ml\.?)\s*\.?$", body_txt, re.I)
                if wm:
                    unit = "ml" if wm.group(2).lower().startswith("m") else "g"
                    weight_txt = f"{wm.group(1)} {unit}"
                    body_txt = body_txt[:wm.start()].strip()

                # Extract parenthesized ingredients list
                ing_raw: Optional[str] = None
                im = re.search(r"\(([^()]{6,})\)\s*$", body_txt)
                if im:
                    ing_raw = im.group(1).strip()
                    body_txt = body_txt[:im.start()].strip()

                dish_name = _ro_sentence_case(body_txt)
                if not dish_name:
                    continue

                low_title = norm_ascii(full_title)
                tags_list: List[str] = []
                if "de post" in low_title or "vegan" in low_title:
                    tags_list.extend(["de-post", "vegetarian", "vegan"])
                elif slot_code.startswith("V") or "veg" in sec_norm or (sec_name == "Supe și ciorbe" and _looks_meat_free_lunch(dish_name + " " + (ing_raw or ""))):
                    tags_list.append("vegetarian")

                ing_list = make_ingredients(re.split(r"[,;]+", ing_raw)) if ing_raw else []
                items.append({
                    "name": dish_name[:240],
                    "sectionName": sec_name,
                    "description": f"Ingrediente: {ing_raw}" if ing_raw else None,
                    "price": price_val,
                    "currency": "RON",
                    "weightText": weight_txt,
                    "category": sec_name,
                    "tags": ",".join(dict.fromkeys(tags_list)) if tags_list else None,
                    "available": True,
                    "sortOrder": order,
                    "ingredients": ing_list if ing_list else None,
                })
                order += 1

        if items:
            iso = day_date.isoformat()
            confirmed.add(iso)
            payloads.append({
                "restaurant": restaurant,
                "menuKey": f"k-la-cluj-meniul-zilei-{iso}",
                "menuName": "Meniul zilei (supe 13–14,5 lei · feluri 23,5–39,5 lei)",
                "menuType": "DAILY",
                "freshness": "VERIFIED_TODAY",
                "servingHours": "09:00–14:00 (L–V · comandă până la 12:00)",
                "sourceUrl": url,
                "validFrom": iso,
                "validTo": iso,
                "replaceItems": True,
                "items": items,
            })

    if not payloads and saw_not_modified:
        return SourceResult([], ["k-la-cluj: HTTP 304 Not Modified"], http_status=304, outcome="not_modified")
    if not payloads:
        return SourceResult([], notes or [f"k-la-cluj: no dated menu matched {target_date.isoformat()}"], http_status=last_status, outcome="stale")
    return SourceResult(
        payloads,
        [f"k-la-cluj: parsed {len(payloads)} verified daily menus with full ingredients"],
        http_status=200,
        outcome="parsed",
        confirmed_dates=confirmed,
    )


# ------------------------------------------------------------------ Source 13: Zebra Catering Cluj (strictly dated weekly 5-col PDF)

def _parse_zebra_pdf_date_range(lines: List[Tuple[float, float, float, str]]) -> Optional[Tuple[dt.date, dt.date]]:
    top_text = " ".join(t for _, y, _, t in lines if y < 270)
    m = re.search(r"(\d{1,2})\s*[-–]\s*(\d{1,2})\D+(\d{1,2})\s*/\s*(202\d)", top_text)
    if not m:
        return None
    d1, d2, month, year = int(m.group(1)), int(m.group(2)), int(m.group(3)), int(m.group(4))
    try:
        if d2 >= d1:
            return dt.date(year, month, d1), dt.date(year, month, d2)
        # Cross-month week (e.g. 29-02 / 01/2027 or 30-04 / 12/2026)
        end = dt.date(year, month, d2)
        prev_month = month - 1 if month > 1 else 12
        prev_year = year if month > 1 else year - 1
        start = dt.date(prev_year, prev_month, d1)
        return start, end
    except ValueError:
        return None


def _extract_pdf_bbox_lines(pdf_bytes: bytes) -> List[Tuple[float, float, float, str]]:
    with tempfile.NamedTemporaryFile(suffix=".pdf", delete=False) as tf:
        tf.write(pdf_bytes)
        pdf_path = tf.name
    try:
        res = subprocess.run(["pdftotext", "-bbox-layout", pdf_path, "-"], capture_output=True, text=True, check=False)
        bbox = res.stdout or ""
    finally:
        try:
            os.unlink(pdf_path)
        except OSError:
            pass
    out: List[Tuple[float, float, float, str]] = []
    for m in re.finditer(r'<line xMin="([^"]+)" yMin="([^"]+)" xMax="([^"]+)" yMax="([^"]+)">(.*?)</line>', bbox, re.S):
        words = [hmod.unescape(w) for w in re.findall(r"<word[^>]*>([^<]+)</word>", m.group(5))]
        txt = re.sub(r"\s+", " ", " ".join(words)).strip()
        if txt:
            out.append((float(m.group(1)), float(m.group(2)), float(m.group(3)), txt))
    return out


def fetch_zebra_catering(target_date: dt.date, single_day: bool, src_state: Dict[str, Any], use_cache: bool = True) -> SourceResult:
    page_url = "https://www.zebracateringcluj.ro/meniul-saptamanii/"
    cache = src_state.get("httpCache", {}).get(page_url) if use_cache else None
    status, headers, body = fetch_url(page_url, cache_entry=cache)
    if status == 304:
        return SourceResult([], ["zebra-catering: HTTP 304 Not Modified"], http_status=304, outcome="not_modified")
    if status != 200:
        return SourceResult([], [f"zebra-catering: HTTP {status}"], http_status=status, outcome="error")
    update_http_cache(src_state, page_url, headers)
    page_html = body.decode("utf-8", errors="replace")

    pdf_candidates = [
        u for u in re.findall(r'https?://[^\s"\'<>]+?\.pdf', page_html, re.I)
        if "alergeni" not in u.lower()
    ]
    if not pdf_candidates:
        return SourceResult([], ["zebra-catering: weekly PDF link not found"], http_status=200, outcome="error")
    pdf_url = next((u for u in pdf_candidates if "meniu" in u.lower() or "sapt" in u.lower()), pdf_candidates[0])

    p_status, _, pdf_bytes = fetch_url(pdf_url, timeout=25)
    if p_status != 200 or not pdf_bytes.startswith(b"%PDF"):
        return SourceResult([], [f"zebra-catering: PDF HTTP {p_status}"], http_status=p_status, outcome="error")

    lines = _extract_pdf_bbox_lines(pdf_bytes)
    date_range = _parse_zebra_pdf_date_range(lines)
    if not date_range:
        return SourceResult([], ["zebra-catering: could not parse week date range from PDF"], http_status=200, outcome="stale")
    wk_start, wk_end = date_range

    col_bands = [(0.0, 232.0), (232.0, 405.0), (405.0, 588.0), (588.0, 768.0), (768.0, 1100.0)]
    price_only_re = re.compile(r"^(\d{1,3}[.,]\d{2})$")
    inline_price_re = re.compile(r"^(.+?)\s+(\d{1,3}[.,]\d{2})$")

    def parse_column(lo: float, hi: float) -> List[Dict[str, Any]]:
        col = sorted([(y, x1, txt) for x1, y, _, txt in lines if lo <= x1 < hi and 325.0 <= y <= 670.0])
        items: List[Dict[str, Any]] = []
        order = 0

        # 1) Top combo box (y < 430): complete Meniul Zilei
        combo_parts: List[str] = []
        combo_price: Optional[float] = None
        for y, _, txt in col:
            if y >= 430.0:
                continue
            pm = price_only_re.match(txt)
            if pm:
                combo_price = round(float(pm.group(1).replace(",", ".")), 2)
            else:
                im = inline_price_re.match(txt)
                if im:
                    combo_parts.append(im.group(1).strip())
                    combo_price = round(float(im.group(2).replace(",", ".")), 2)
                else:
                    combo_parts.append(txt)
        if combo_parts:
            combo_name = " + ".join(p for p in combo_parts if "chifla" not in norm_ascii(p))
            if not combo_name:
                combo_name = " + ".join(combo_parts)
            items.append({
                "name": combo_name[:240],
                "sectionName": "Meniul zilei (complet)",
                "description": "Include: " + ", ".join(combo_parts),
                "price": combo_price,
                "currency": "RON",
                "weightText": None,
                "category": "Meniul zilei",
                "tags": "vegetarian" if _looks_meat_free_lunch(combo_name) else None,
                "available": True,
                "sortOrder": order,
                "ingredients": make_ingredients(re.split(r"[,;+]+", combo_name)) or None,
            })
            order += 1

        # 2) Individual daily items (430 <= y <= 670)
        text_rows: List[Tuple[float, str, Optional[float]]] = []
        price_rows: List[Tuple[float, float]] = []
        for y, _, txt in col:
            if y < 430.0:
                continue
            pm = price_only_re.match(txt)
            if pm:
                price_rows.append((y, round(float(pm.group(1).replace(",", ".")), 2)))
                continue
            im = inline_price_re.match(txt)
            if im:
                text_rows.append((y, im.group(1).strip(), round(float(im.group(2).replace(",", ".")), 2)))
            else:
                text_rows.append((y, txt, None))

        # Merge wrapped continuation lines (no own price, closely below previous line, starts lowercase or weight-only)
        merged: List[Tuple[float, str, Optional[float]]] = []
        for y, txt, pr in text_rows:
            is_cont = (
                merged
                and pr is None
                and (y - merged[-1][0]) <= 17.5
                and (txt[0].islower() or re.match(r"^\d+\s*(?:ml|g|gr)\b", txt, re.I))
            )
            if is_cont:
                py, ptxt, ppr = merged[-1]
                merged[-1] = (py, f"{ptxt} {txt}", ppr)
            else:
                merged.append((y, txt, pr))

        used_prices: Set[int] = set()
        for y, txt, pr in merged:
            if pr is None:
                best_idx = None
                best_dist = 13.0
                for idx, (py, pval) in enumerate(price_rows):
                    if idx in used_prices:
                        continue
                    d = abs(py - y)
                    if d < best_dist:
                        best_dist = d
                        best_idx = idx
                if best_idx is not None:
                    used_prices.add(best_idx)
                    pr = price_rows[best_idx][1]
            if y < 504.0:
                sec = "Supe și ciorbe"
            elif y < 572.0:
                sec = "Feluri principale"
            else:
                sec = "Garnituri"
            wm = re.search(r"\b(\d+(?:/\d+)?\s*(?:ml|g|gr))\b", txt, re.I)
            weight_txt = wm.group(1) if wm else None
            clean_name = re.sub(r"\s+\d+(?:/\d+)?\s*(?:ml|g|gr)\s*$", "", txt, flags=re.I).strip() or txt
            items.append({
                "name": clean_name[:240],
                "sectionName": sec,
                "description": None,
                "price": pr,
                "currency": "RON",
                "weightText": weight_txt,
                "category": sec,
                "tags": "vegetarian" if _looks_meat_free_lunch(clean_name) else None,
                "available": True,
                "sortOrder": order,
                "ingredients": make_ingredients([clean_name]) or None,
            })
            order += 1

        return items

    restaurant = {
        "restaurantKey": "zebra-catering",
        "name": "Zebra Catering Cluj",
        "addressLine": "Calea Baciului nr. 1–3 (Incinta Roxer · livrare Cluj), Cluj-Napoca",
        "city": "Cluj-Napoca",
        "latitude": 46.78397,
        "longitude": 23.53937,
        "websiteUrl": page_url,
    }
    payloads: List[Dict[str, Any]] = []
    confirmed: Set[str] = set()
    for day_date in target_week_dates(target_date, single_day):
        if not (wk_start <= day_date <= wk_end):
            continue
        wd = day_date.weekday()
        if wd >= 5:
            continue
        lo, hi = col_bands[wd]
        day_items = parse_column(lo, hi)
        if not day_items:
            continue
        iso = day_date.isoformat()
        confirmed.add(iso)
        payloads.append({
            "restaurant": restaurant,
            "menuKey": f"zebra-catering-meniul-zilei-{iso}",
            "menuName": "Meniul zilei (39 lei complet · preparate de la 12 lei)",
            "menuType": "DAILY",
            "freshness": "VERIFIED_TODAY",
            "servingHours": "08:00–16:00 (L–V)",
            "sourceUrl": pdf_url,
            "validFrom": iso,
            "validTo": iso,
            "replaceItems": True,
            "items": day_items,
        })

    if not payloads:
        return SourceResult([], [f"zebra-catering: PDF range {wk_start}..{wk_end} does not cover {target_date.isoformat()}"], http_status=200, outcome="stale")
    return SourceResult(
        payloads,
        [f"zebra-catering: parsed {len(payloads)} verified daily menus ({wk_start}..{wk_end}, 39 lei complet)"],
        http_status=200,
        outcome="parsed",
        confirmed_dates=confirmed,
    )


# ------------------------------------------------------------------ Source 14: Nobori + Casa Dacilor cleanup

def build_nobori_metadata() -> SourceResult:
    payload = {
        "restaurant": {
            "restaurantKey": "nobori",
            "name": "Nobori",
            "addressLine": "Strada Plopilor nr. 62, Cluj-Napoca",
            "city": "Cluj-Napoca",
            "latitude": 46.762604,
            "longitude": 23.556776,
            "websiteUrl": "https://nobori.ro/",
        },
        "menuKey": "nobori-business-lunch",
        "menuName": "Business Lunch",
        "menuType": "PERMANENT",
        "freshness": "FIXED_LUNCH",
        "servingHours": "12:00–15:00 (Zilnic)",
        "sourceUrl": "https://nobori.ro/",
        "validFrom": None,
        "validTo": None,
        "replaceItems": False,
        "items": [],
    }
    return SourceResult(
        [payload],
        ["nobori: metadata-only refresh (FIXED_LUNCH, keeps existing Bento Boxes + photos)"],
        outcome="parsed",
    )


def build_casa_dacilor_expire() -> SourceResult:
    payload = {
        "restaurant": {
            "restaurantKey": "casa-dacilor",
            "name": "Casa Dacilor",
        },
        "menuKey": "casa-dacilor-meniul-zilei",
        "menuName": "Meniul zilei",
        "menuType": "DAILY",
        "freshness": "VERIFIED_TODAY",
        "validFrom": "2026-11-27",
        "validTo": "2026-11-27",
        "replaceItems": False,
        "items": [],
    }
    return SourceResult(
        [payload],
        ["casa-dacilor: pinning stale 2026-11-27 menu so validTo hides it automatically"],
        outcome="parsed",
    )


# ------------------------------------------------------------------ API Client

def _auth_header(username: str, password: str) -> str:
    token = base64.b64encode(f"{username}:{password}".encode("utf-8")).decode("ascii")
    return f"Basic {token}"


def fetch_existing_admin_menus(api_base: str, username: str, password: str) -> List[Dict[str, Any]]:
    endpoint = api_base.rstrip("/") + "/admin/api/daily-menus"
    req = urllib.request.Request(
        endpoint,
        method="GET",
        headers={
            "Accept": "application/json",
            "Authorization": _auth_header(username, password),
            "User-Agent": USER_AGENT,
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=20) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.URLError:
        res = subprocess.run(
            ["curl", "-sS", "--max-time", "20", "-H", "Accept: application/json", "-K", "-", endpoint],
            input=f'header = "Authorization: {_auth_header(username, password)}"\n',
            capture_output=True, text=True, check=True,
        )
        return json.loads(res.stdout)


def post_daily_menu(api_base: str, username: str, password: str, payload: Dict[str, Any]) -> Dict[str, Any]:
    endpoint = api_base.rstrip("/") + "/admin/api/daily-menus"
    raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        endpoint,
        data=raw,
        method="POST",
        headers={
            "Content-Type": "application/json; charset=utf-8",
            "Accept": "application/json",
            "Authorization": _auth_header(username, password),
            "User-Agent": USER_AGENT,
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=25) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.URLError as exc:
        if isinstance(exc, urllib.error.HTTPError):
            raise
        with tempfile.NamedTemporaryFile(suffix=".json", delete=False) as tf:
            tf.write(raw)
            body_path = tf.name
        try:
            res = subprocess.run(
                [
                    "curl", "-sS", "--max-time", "25", "-X", "POST",
                    "-H", "Content-Type: application/json; charset=utf-8",
                    "-H", "Accept: application/json",
                    "-K", "-",
                    "--data-binary", f"@{body_path}",
                    "-w", "\n%{http_code}",
                    endpoint,
                ],
                input=f'header = "Authorization: {_auth_header(username, password)}"\n',
                capture_output=True, text=True, check=False,
            )
            body_txt, _, code_str = res.stdout.rpartition("\n")
            if code_str.strip() not in ("200", "201"):
                raise RuntimeError(f"HTTP {code_str.strip()} {body_txt[:300]}")
            return json.loads(body_txt)
        finally:
            try:
                os.unlink(body_path)
            except OSError:
                pass


def wait_for_api_health(api_base: str, max_wait_s: int = 120) -> bool:
    health_url = api_base.rstrip("/") + "/actuator/health"
    deadline = time.monotonic() + max_wait_s
    while time.monotonic() < deadline and not STOP_REQUESTED:
        try:
            with urllib.request.urlopen(health_url, timeout=5) as resp:
                if resp.status == 200:
                    return True
        except Exception:
            pass
        time.sleep(3)
    return False


def ensure_restaurant_preview_photo(
    api_base: str,
    username: str,
    password: str,
    restaurant_key: str,
    restaurant_name: str,
    state: Dict[str, Any],
) -> None:
    """
    Uploads a single primary preview photo for a lunch restaurant if it does not
    already have one. Tracked in state['photosUploaded'] so each venue is only
    uploaded once.
    """
    image_url = VENUE_PREVIEW_PHOTOS.get(restaurant_key)
    if not image_url:
        return
    uploaded = state.setdefault("photosUploaded", {})
    if uploaded.get(restaurant_key):
        return
    # Check public restaurant detail first so restarts never duplicate photos
    # and we don't try uploading for restaurants not yet created in DB.
    try:
        with urllib.request.urlopen(f"{api_base.rstrip('/')}/api/restaurants/{restaurant_key}", timeout=10) as r:
            detail = json.loads(r.read().decode("utf-8"))
            if detail.get("primaryPhotoThumbnailUrl"):
                uploaded[restaurant_key] = True
                return
            if detail.get("name"):
                restaurant_name = detail["name"]
    except urllib.error.HTTPError as exc:
        if exc.code == 404:
            return
    except Exception:
        return

    status, headers, img_bytes = fetch_url(image_url, timeout=15)
    if status != 200 or len(img_bytes) < 1000:
        print(f"  [photo] skipped {restaurant_key}: HTTP {status} ({len(img_bytes)}B)", flush=True)
        return
    ctype = headers.get("content-type", "image/jpeg").split(";")[0].strip().lower()
    ext = ".png" if "png" in ctype else (".webp" if "webp" in ctype else ".jpg")
    with tempfile.NamedTemporaryFile(suffix=ext, delete=False) as tf:
        tf.write(img_bytes)
        tmp_img = tf.name
    try:
        res = subprocess.run(
            [
                "curl", "-sS", "--max-time", "20",
                "-u", f"{username}:{password}",
                "-F", f"file=@{tmp_img};type={ctype}",
                "-F", f"restaurantKey={restaurant_key}",
                "-F", f"altText={restaurant_name}",
                "-F", "isPrimary=true",
                "-F", "sourceType=IMPORTED_URL",
                "-w", "\n%{http_code}",
                f"{api_base.rstrip('/')}/admin/api/photos",
            ],
            capture_output=True, text=True, check=False,
        )
        lines = res.stdout.strip().splitlines()
        code = lines[-1] if lines else "0"
        if code in ("200", "201"):
            uploaded[restaurant_key] = True
            print(f"  [photo OK] {restaurant_key} primary preview uploaded", flush=True)
        else:
            print(f"  [photo warn] {restaurant_key}: HTTP {code} {res.stdout[:180]}", flush=True)
    finally:
        try:
            os.unlink(tmp_img)
        except OSError:
            pass


# ------------------------------------------------------------------ Smart Sync Orchestrator

def parse_hhmm(raw: str, default_mins: int) -> int:
    try:
        h, m = [int(x) for x in raw.strip().split(":", 1)]
        return h * 60 + m
    except Exception:
        return default_mins


def is_confirmed_in_db(existing_menus: List[Dict[str, Any]], source_name: str, target_iso: str) -> bool:
    meta = SOURCE_META.get(source_name)
    if not meta:
        return False
    prefix = meta["menuPrefix"]
    expected_key = prefix if meta["cadence"] in ("fixed", "once") else f"{prefix}{target_iso}"
    for m in existing_menus:
        if m.get("menuKey") == expected_key and m.get("status") == "PUBLISHED":
            return True
    return False


def should_skip_source_smart(
    source_name: str,
    src_state: Dict[str, Any],
    existing_menus: List[Dict[str, Any]],
    target_date: dt.date,
    now_ro: dt.datetime,
    is_first_morning_check: bool,
) -> Optional[str]:
    target_iso = target_date.isoformat()
    meta = SOURCE_META.get(source_name, {})
    cadence = meta.get("cadence", "daily")

    # One-time cleanup (casa-dacilor-expire): skip once already archived/dated
    if cadence == "once":
        if is_confirmed_in_db(existing_menus, source_name, target_iso) or src_state.get("confirmedForDate"):
            return "already pinned"
        return None

    # Fixed lunch (Nobori): once per day is enough
    if cadence == "fixed":
        if src_state.get("confirmedForDate") == target_iso:
            return "already refreshed today"
        return None

    confirmed_in_db = is_confirmed_in_db(existing_menus, source_name, target_iso)
    expected_parser_ver = meta.get("parserVersion", 1)
    if src_state.get("parserVersion", 1) != expected_parser_ver:
        return None

    # Already confirmed in DB for target_date:
    #   - On the very first check of the morning (e.g. 08:30), allow weekly/dated sources
    #     1 conditional GET (304 if unchanged) to catch last-minute menu edits;
    #   - On all subsequent 10-min ticks, SKIP completely (0 HTTP requests!).
    if confirmed_in_db:
        if src_state.get("confirmedForDate") == target_iso and not is_first_morning_check:
            return f"confirmed for {target_iso} (0 requests)"
        if src_state.get("lastCheckedDate") == target_iso:
            src_state["confirmedForDate"] = target_iso
            return f"confirmed for {target_iso} (0 requests)"

    # Adaptive start window: if we have >= 5 consistent morning publish times,
    # avoid polling before predicted window (except safety check at >= 11:00).
    adaptive_start = src_state.get("adaptiveStartMinute")
    now_mins = now_ro.hour * 60 + now_ro.minute
    if (
        isinstance(adaptive_start, int)
        and now_ro.date() == target_date
        and now_mins < adaptive_start
        and now_mins < 11 * 60
        and not is_first_morning_check
    ):
        return f"waiting for predicted window ({src_state.get('predictedWindow')})"

    return None


def run_sync_cycle(
    *,
    target_date: dt.date,
    single_day: bool,
    publish: bool,
    smart: bool,
    api_base: str,
    username: str,
    password: str,
    selected_sources: Set[str],
    state: Dict[str, Any],
    state_file: Optional[str],
    reason: str = "manual",
) -> int:
    now_ro = dt.datetime.now(BUCHAREST_TZ)
    target_iso = target_date.isoformat()
    mode_label = "PUBLISH" if publish else "DRY-RUN"
    print(f"[sync_daily_menus] {now_ro.strftime('%Y-%m-%d %H:%M:%S %Z')} target={target_iso} mode={mode_label} smart={smart} reason={reason}", flush=True)

    existing_menus: List[Dict[str, Any]] = []
    if smart and username and password:
        try:
            existing_menus = fetch_existing_admin_menus(api_base, username, password)
        except Exception as exc:
            print(f"  [warn] could not read existing /admin/api/daily-menus: {exc}", flush=True)

    is_first_morning_check = (reason == "morning-first")
    all_payloads: List[Tuple[str, Dict[str, Any], Optional[dt.datetime]]] = []

    ordered_sources = [
        "perla",
        "vila-europa",
        "la-cina",
        "culina-nostra",
        "bistro-one",
        "chios",
        "stradale-emerson",
        "apetit-catering",
        "casa-goia",
        "marty",
        "bruto",
        "k-la-cluj",
        "zebra-catering",
        "nobori",
        "casa-dacilor-expire",
    ]

    for name in ordered_sources:
        if name not in selected_sources:
            continue
        src_state = get_source_state(state, name)

        if smart:
            skip_reason = should_skip_source_smart(
                name, src_state, existing_menus, target_date, now_ro, is_first_morning_check
            )
            if skip_reason:
                src_state["lastSkipReason"] = skip_reason
                if src_state.get("confirmedForDate") == target_iso:
                    src_state["lastOutcome"] = "confirmed"
                print(f"  - {name}: SKIP ({skip_reason})", flush=True)
                continue

        # Only use HTTP cache when checking for changes on an already-confirmed or repeated poll.
        use_cache = smart and (
            is_confirmed_in_db(existing_menus, name, target_iso)
            or src_state.get("lastCheckedDate") == target_iso
        )

        try:
            if name == "perla":
                res = fetch_perla(target_date, single_day, src_state, use_cache=use_cache)
            elif name == "vila-europa":
                res = fetch_vila_europa(target_date, single_day, src_state, use_cache=use_cache)
            elif name == "la-cina":
                res = fetch_la_cina(target_date, single_day, src_state, use_cache=use_cache)
            elif name == "culina-nostra":
                res = fetch_culina_nostra(target_date, single_day, src_state, use_cache=use_cache)
            elif name == "bistro-one":
                res = fetch_bistro_one(target_date, single_day, src_state, use_cache=use_cache)
            elif name == "chios":
                res = fetch_chios(target_date, single_day, src_state, use_cache=use_cache)
            elif name == "stradale-emerson":
                res = fetch_stradale_emerson(target_date, single_day, src_state, use_cache=use_cache)
            elif name == "apetit-catering":
                res = fetch_apetit_catering(target_date, single_day, src_state, use_cache=use_cache)
            elif name == "casa-goia":
                res = fetch_casa_goia(target_date, single_day, src_state, use_cache=use_cache)
            elif name == "marty":
                res = fetch_marty(target_date, single_day, src_state, use_cache=use_cache)
            elif name == "bruto":
                res = fetch_bruto(target_date, single_day, src_state, use_cache=use_cache)
            elif name == "k-la-cluj":
                res = fetch_k_la_cluj(target_date, single_day, src_state, use_cache=use_cache)
            elif name == "zebra-catering":
                res = fetch_zebra_catering(target_date, single_day, src_state, use_cache=use_cache)
            elif name == "nobori":
                res = build_nobori_metadata()
            elif name == "casa-dacilor-expire":
                res = build_casa_dacilor_expire()
            else:
                continue
        except Exception as exc:
            res = SourceResult([], [f"{name}: ERROR {exc}"], outcome="error")

        src_state["lastCheckedAt"] = now_ro.isoformat()
        src_state["lastCheckedDate"] = target_iso
        src_state["lastHttpStatus"] = res.http_status
        src_state["lastOutcome"] = res.outcome
        src_state["lastNote"] = "; ".join(res.notes) if res.notes else None
        src_state.pop("lastSkipReason", None)

        if res.outcome == "not_modified" and is_confirmed_in_db(existing_menus, name, target_iso):
            src_state["confirmedForDate"] = target_iso
            src_state["lastOutcome"] = "confirmed"

        for note in res.notes:
            print(f"  - {note}", flush=True)

        for payload in res.payloads:
            all_payloads.append((name, payload, res.published_at))

    print(f"[sync_daily_menus] prepared {len(all_payloads)} upsert payloads", flush=True)
    for _, p, _ in all_payloads:
        rname = p["restaurant"].get("name", p["restaurant"]["restaurantKey"])
        cnt = len(p.get("items", []))
        mode = "meta-only" if p.get("replaceItems") is False else f"{cnt} items"
        print(f"    * {p['menuKey']} | {rname} | {p.get('freshness')} | {p.get('validFrom')}..{p.get('validTo')} | {mode}", flush=True)

    failed = 0
    ok = 0
    if publish:
        if not username or not password:
            print("ERROR: FOODFINDER_ADMIN_USERNAME and FOODFINDER_ADMIN_PASSWORD must be set for --publish", file=sys.stderr)
            return 2
        published_sources: Dict[str, Set[str]] = {}
        published_at_by_source: Dict[str, Optional[dt.datetime]] = {}
        for src_name, p, pub_dt in all_payloads:
            try:
                resp = post_daily_menu(api_base, username, password, p)
                ok += 1
                vf = p.get("validFrom")
                published_sources.setdefault(src_name, set()).add(vf or target_iso)
                if pub_dt is not None:
                    published_at_by_source[src_name] = pub_dt
                print(f"  [OK] {resp.get('menuKey')} -> {resp.get('itemCount')} items ({resp.get('freshness')}, {resp.get('validFrom')}..{resp.get('validTo')})", flush=True)
            except urllib.error.HTTPError as exc:
                failed += 1
                body = exc.read().decode("utf-8", errors="replace")[:300]
                print(f"  [FAIL] {p['menuKey']}: HTTP {exc.code} {body}", file=sys.stderr, flush=True)
            except Exception as exc:
                failed += 1
                print(f"  [FAIL] {p['menuKey']}: {exc}", file=sys.stderr, flush=True)

        for src_name, dates in published_sources.items():
            src_state = get_source_state(state, src_name)
            if target_iso in dates or SOURCE_META.get(src_name, {}).get("cadence") in ("fixed", "once"):
                was_already_confirmed = (src_state.get("confirmedForDate") == target_iso)
                src_state["confirmedForDate"] = target_iso
                src_state["confirmedAt"] = now_ro.isoformat()
                src_state["parserVersion"] = SOURCE_META.get(src_name, {}).get("parserVersion", 1)
                src_state["lastOutcome"] = "confirmed"
                if not was_already_confirmed and SOURCE_META.get(src_name, {}).get("cadence") in ("daily", "weekly-dated", "weekly-pdf"):
                    record_publish_observation(src_state, target_date, published_at_by_source.get(src_name), now_ro)
        # Ensure one-time primary preview photo for every lunch restaurant that lacks one
        seen_venues: Dict[str, str] = {}
        for _, p, _ in all_payloads:
            r = p.get("restaurant", {})
            rk = r.get("restaurantKey")
            if rk:
                seen_venues[rk] = r.get("name", rk)
        for m in existing_menus:
            rk = m.get("restaurantKey")
            if rk and rk not in seen_venues:
                seen_venues[rk] = m.get("restaurantName") or rk
        for rk in VENUE_PREVIEW_PHOTOS:
            seen_venues.setdefault(rk, rk)
        for rk, rname in seen_venues.items():
            ensure_restaurant_preview_photo(api_base, username, password, rk, rname, state)
        print(f"[sync_daily_menus] done: {ok} published, {failed} failed", flush=True)

    state.setdefault("daemon", {}).update({
        "lastTickAt": now_ro.isoformat(),
        "lastTickReason": reason,
        "lastTargetDate": target_iso,
        "lastPublishedCount": ok,
        "lastFailedCount": failed,
    })
    save_state(state_file, state)
    return 0 if failed == 0 else 1


def compute_next_daemon_slot(
    now_ro: dt.datetime,
    window_start_min: int,
    window_end_min: int,
    interval_min: int,
    afternoon_preview_min: int = 17 * 60,
) -> Tuple[dt.datetime, dt.date, str]:
    """
    Returns (next_wake_datetime_ro, target_date_for_sync, reason).
      - Mon-Fri within [window_start_min, window_end_min]: next interval_min boundary for TODAY.
      - Mon-Thu before afternoon_preview_min (17:00): wake at 17:00 for NEXT weekday preview
        (catches afternoon publishers like Bistro One).
      - Otherwise: wake at window_start_min on next weekday for THAT weekday.
    """
    d = now_ro.date()
    now_min = now_ro.hour * 60 + now_ro.minute

    if d.weekday() < 5:
        if now_min < window_start_min:
            wake = dt.datetime.combine(d, dt.time(window_start_min // 60, window_start_min % 60), tzinfo=BUCHAREST_TZ)
            return wake, d, "morning-first"
        if now_min < window_end_min:
            # Next aligned interval boundary strictly after now
            next_min = ((now_min // interval_min) + 1) * interval_min
            if next_min <= window_end_min:
                wake = dt.datetime.combine(d, dt.time(next_min // 60, next_min % 60), tzinfo=BUCHAREST_TZ)
                return wake, d, "morning-poll"
        if d.weekday() < 4 and now_min < afternoon_preview_min:
            wake = dt.datetime.combine(d, dt.time(afternoon_preview_min // 60, afternoon_preview_min % 60), tzinfo=BUCHAREST_TZ)
            return wake, next_weekday(d), "afternoon-preview"

    nxt = next_weekday(d)
    wake = dt.datetime.combine(nxt, dt.time(window_start_min // 60, window_start_min % 60), tzinfo=BUCHAREST_TZ)
    return wake, nxt, "morning-first"


def run_daemon(
    *,
    api_base: str,
    username: str,
    password: str,
    selected_sources: Set[str],
    state_file: Optional[str],
    window_start_str: str,
    window_end_str: str,
    interval_min: int,
) -> int:
    signal.signal(signal.SIGTERM, _handle_signal)
    signal.signal(signal.SIGINT, _handle_signal)

    window_start_min = parse_hhmm(window_start_str, 8 * 60 + 30)
    window_end_min = parse_hhmm(window_end_str, 12 * 60 + 30)
    interval_min = max(5, min(60, interval_min))

    print(
        f"[daily-sync daemon] starting (api={api_base}, window=Mon-Fri {window_start_str}-{window_end_str} Europe/Bucharest, "
        f"interval={interval_min}m, state={state_file})",
        flush=True,
    )
    if not wait_for_api_health(api_base, max_wait_s=180):
        print("[daily-sync daemon] API healthcheck timed out, continuing anyway", file=sys.stderr, flush=True)

    state = load_state(state_file)
    state.setdefault("daemon", {}).update({
        "intervalMinutes": interval_min,
        "windowStart": window_start_str,
        "windowEnd": window_end_str,
        "afternoonPreview": "17:00 (L–J)",
    })

    # Immediate startup catch-up pass: if after 15:00 on Mon-Thu (or weekend), target next weekday;
    # otherwise target today.
    now_ro = dt.datetime.now(BUCHAREST_TZ)
    startup_target = (
        next_weekday(now_ro.date())
        if (now_ro.date().weekday() >= 5 or now_ro.hour >= 15)
        else now_ro.date()
    )
    run_sync_cycle(
        target_date=startup_target,
        single_day=False,
        publish=True,
        smart=True,
        api_base=api_base,
        username=username,
        password=password,
        selected_sources=selected_sources,
        state=state,
        state_file=state_file,
        reason="startup",
    )

    while not STOP_REQUESTED:
        now_ro = dt.datetime.now(BUCHAREST_TZ)
        wake_dt, target_date, reason = compute_next_daemon_slot(
            now_ro, window_start_min, window_end_min, interval_min
        )
        state.setdefault("daemon", {})["nextTickAt"] = wake_dt.isoformat()
        state["daemon"]["nextTickReason"] = reason
        save_state(state_file, state)

        wait_s = max(5.0, (wake_dt - now_ro).total_seconds())
        print(
            f"[daily-sync daemon] sleeping {int(wait_s)}s until {wake_dt.strftime('%Y-%m-%d %H:%M %Z')} "
            f"(target={target_date.isoformat()}, reason={reason})",
            flush=True,
        )
        # Sleep in short slices so SIGTERM exits promptly
        deadline = time.monotonic() + wait_s
        while not STOP_REQUESTED and time.monotonic() < deadline:
            time.sleep(min(2.0, max(0.2, deadline - time.monotonic())))
        if STOP_REQUESTED:
            break

        run_sync_cycle(
            target_date=target_date,
            single_day=(reason == "afternoon-preview"),
            publish=True,
            smart=True,
            api_base=api_base,
            username=username,
            password=password,
            selected_sources=selected_sources,
            state=state,
            state_file=state_file,
            reason=reason,
        )

    print("[daily-sync daemon] stopped cleanly.", flush=True)
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Smart Cluj daily lunch menu sync for FoodFinder API")
    parser.add_argument("--date", help="Target date YYYY-MM-DD (default: today Europe/Bucharest, or next weekday if weekend/after 15:00)")
    parser.add_argument("--single-day", action="store_true", help="Only sync the exact target date instead of Mon-Fri week")
    parser.add_argument("--publish", action="store_true", help="POST to /admin/api/daily-menus (default is dry-run)")
    parser.add_argument("--dry-run", action="store_true", help="Parse and print summary without POSTing")
    parser.add_argument("--smart", action="store_true", help="Skip sources already confirmed for target date + use ETag/304 cache")
    parser.add_argument("--daemon", action="store_true", help="Run continuously (Mon-Fri 08:30-12:30 every 10m + 17:00 preview)")
    parser.add_argument("--api-base", default=os.environ.get("FOODFINDER_API_BASE", "https://api.food.treloc.com"))
    parser.add_argument("--state-file", default=os.environ.get("DAILY_SYNC_STATE_FILE", ""))
    parser.add_argument("--window-start", default=os.environ.get("DAILY_SYNC_WINDOW_START", "08:30"))
    parser.add_argument("--window-end", default=os.environ.get("DAILY_SYNC_WINDOW_END", "12:30"))
    parser.add_argument("--interval-minutes", type=int, default=int(os.environ.get("DAILY_SYNC_INTERVAL_MINUTES", "10")))
    parser.add_argument("--sources", default="perla,vila-europa,la-cina,culina-nostra,bistro-one,chios,stradale-emerson,apetit-catering,casa-goia,marty,bruto,k-la-cluj,zebra-catering,nobori,casa-dacilor-expire")
    args = parser.parse_args()

    selected = {s.strip().lower() for s in args.sources.split(",") if s.strip()}
    username = os.environ.get("FOODFINDER_ADMIN_USERNAME", "") or ("admin" if os.environ.get("FOODFINDER_PWD") else "")
    password = os.environ.get("FOODFINDER_ADMIN_PASSWORD", "") or os.environ.get("FOODFINDER_PWD", "")
    state_file = args.state_file.strip() or None

    if args.daemon:
        return run_daemon(
            api_base=args.api_base,
            username=username,
            password=password,
            selected_sources=selected,
            state_file=state_file,
            window_start_str=args.window_start,
            window_end_str=args.window_end,
            interval_min=args.interval_minutes,
        )

    now_ro = dt.datetime.now(BUCHAREST_TZ)
    if args.date:
        target_date = dt.date.fromisoformat(args.date)
    else:
        today = now_ro.date()
        target_date = next_weekday(today) if (today.weekday() >= 5 or now_ro.hour >= 15) else today

    state = load_state(state_file)
    return run_sync_cycle(
        target_date=target_date,
        single_day=args.single_day,
        publish=bool(args.publish and not args.dry_run),
        smart=bool(args.smart),
        api_base=args.api_base,
        username=username,
        password=password,
        selected_sources=selected,
        state=state,
        state_file=state_file,
        reason="manual",
    )


if __name__ == "__main__":
    raise SystemExit(main())

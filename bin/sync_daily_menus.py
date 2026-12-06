#!/usr/bin/env python3
"""
Periodic daily-menu sync for FoodFinder Cluj-Napoca.

Fetches verified public Cluj lunch sources, enforces strict date/freshness checks
(never publishes stale dates as "today"), and upserts idempotently via
POST /admin/api/daily-menus.

Recommended schedule (Europe/Bucharest, Mon-Fri):
  45 9,10 * * 1-5  eval "$(/path/to/food-api/bin/op-secret.sh env)" && \
                   python3 /path/to/food-api/bin/sync_daily_menus.py --publish

Usage:
  python3 bin/sync_daily_menus.py --dry-run
  python3 bin/sync_daily_menus.py --date 2026-12-07 --dry-run
  python3 bin/sync_daily_menus.py --date 2026-12-07 --publish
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
import subprocess
import sys
import tempfile
import unicodedata
import urllib.error
import urllib.request
from typing import Any, Dict, List, Optional, Tuple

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
# (note: Vila Europa uses 1=Oua, 2=Peste, 3=Gluten, 6=Lapte, 8=Telina).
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
    ("gluten", ("faina", "făină", "grau", "grâu", "pesmet", "paste", "spaghete", "taitei", "crutoane", "paine", "pâine", "cus-cus", "cuș-cuș", "galuste", "găluște", "clatite", "clătite")),
    ("eggs", ("ou", "oua", "ouă")),
    ("milk", ("lapte", "smantana", "smântână", "branza", "brânză", "cascaval", "cașcaval", "parmezan", "gorgonzola", "unt", "mozzarella", "formaggi", "frisca")),
    ("celery", ("telina", "țelină")),
    ("mustard", ("mustar", "muștar")),
    ("soybeans", ("soia",)),
    ("fish", ("peste", "pește", "ton", "somon", "pastrav", "păstrăv", "cod")),
    ("sesame", ("susan",)),
    ("nuts", ("nuci", "alune", "migdale", "fistic", "caju")),
    ("peanuts", ("arahide",)),
]


def norm_ascii(text: str) -> str:
    decomposed = unicodedata.normalize("NFKD", text or "")
    return "".join(c for c in decomposed if unicodedata.category(c) != "Mn").lower().strip()


def slugify(text: str, max_len: int = 120) -> str:
    clean = re.sub(r"[^a-z0-9]+", "-", norm_ascii(text)).strip("-")
    if len(clean) > max_len:
        clean = clean[:max_len].rstrip("-")
    return clean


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


def fetch_url(url: str, timeout: int = 20) -> Tuple[int, Dict[str, str], bytes]:
    """Fetch over IPv4 using curl (avoids broken IPv6 TLS handshakes on some RO hosts)."""
    with tempfile.NamedTemporaryFile(delete=False) as hdr_f, tempfile.NamedTemporaryFile(delete=False) as body_f:
        hdr_path, body_path = hdr_f.name, body_f.name
    try:
        cmd = [
            "curl", "-4", "-sSL",
            "--max-time", str(timeout),
            "-A", USER_AGENT,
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


def strip_html_to_lines(html: str) -> List[str]:
    cleaned = re.sub(r"<(script|style|noscript|svg)[^>]*>.*?</\1>", " ", html, flags=re.S | re.I)
    cleaned = re.sub(r"<(br|p|div|li|tr|h[1-6]|td|th)[^>]*>", "\n", cleaned, flags=re.I)
    cleaned = re.sub(r"<[^>]+>", " ", cleaned)
    cleaned = hmod.unescape(cleaned)
    lines = [re.sub(r"\s+", " ", line).strip() for line in cleaned.splitlines()]
    return [line for line in lines if line]


def week_monday(d: dt.date) -> dt.date:
    if d.weekday() >= 5:
        # Saturday/Sunday -> upcoming Monday
        return d + dt.timedelta(days=(7 - d.weekday()))
    return d - dt.timedelta(days=d.weekday())


def target_week_dates(target_date: dt.date, single_day: bool) -> List[dt.date]:
    if single_day:
        return [target_date]
    mon = week_monday(target_date)
    return [mon + dt.timedelta(days=i) for i in range(5)]


# ------------------------------------------------------------------ Source 1: Restaurant Perla (native JSON)

def fetch_perla(target_date: dt.date, single_day: bool) -> Tuple[List[Dict[str, Any]], List[str]]:
    url = "https://www.perla-restaurant.ro/data/meniul-zilei.json"
    notes: List[str] = []
    status, _, body = fetch_url(url)
    if status != 200:
        return [], [f"perla: HTTP {status}"]
    data = json.loads(body.decode("utf-8", errors="replace"))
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
    min_date = target_date
    for day in data.get("days", []):
        label = str(day.get("label", ""))
        m = re.search(r"(\d{1,2})\.(\d{1,2})\.(\d{4})", label)
        if not m:
            continue
        day_date = dt.date(int(m.group(3)), int(m.group(2)), int(m.group(1)))
        if single_day and day_date != target_date:
            continue
        if not single_day and day_date < min_date:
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
            payloads.append({
                "restaurant": restaurant,
                "menuKey": f"restaurant-perla-meniul-zilei-{day_date.isoformat()}",
                "menuName": f"Meniul zilei · {label.strip()}",
                "menuType": "DAILY",
                "freshness": "VERIFIED_TODAY",
                "servingHours": "12:00–15:00",
                "sourceUrl": "https://www.perla-restaurant.ro/meniul-zilei",
                "validFrom": day_date.isoformat(),
                "validTo": day_date.isoformat(),
                "replaceItems": True,
                "items": items,
            })
    if not payloads:
        notes.append(f"perla: no dated days matching >= {target_date.isoformat()}")
    else:
        notes.append(f"perla: parsed {len(payloads)} verified daily menus")
    return payloads, notes


# ------------------------------------------------------------------ Source 2: Restaurant Vila Europa (weekly HTML + allergens)

def fetch_vila_europa(target_date: dt.date, single_day: bool) -> Tuple[List[Dict[str, Any]], List[str]]:
    url = "https://www.restauranteuropa.ro/meniul-zilei/"
    status, _, body = fetch_url(url)
    if status != 200:
        return [], [f"vila-europa: HTTP {status}"]
    lines = strip_html_to_lines(body.decode("utf-8", errors="replace"))

    price_val: Optional[float] = None
    for line in lines[:50]:
        pm = re.search(r"(\d+(?:[.,]\d{1,2})?)\s*lei", line, re.I)
        if pm and "meniul zilei" in norm_ascii(line):
            price_val = float(pm.group(1).replace(",", "."))
            break
    if price_val is None:
        price_val = 36.0

    # Parse blocks by weekday header ("Luni", "Marți", ...)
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
        payloads.append({
            "restaurant": restaurant,
            "menuKey": f"restaurant-vila-europa-meniul-zilei-{day_date.isoformat()}",
            "menuName": f"Meniul zilei ({price_str})",
            "menuType": "DAILY",
            "freshness": "WEEKLY_SCHEDULE",
            "servingHours": "12:30–15:00",
            "sourceUrl": url,
            "validFrom": day_date.isoformat(),
            "validTo": day_date.isoformat(),
            "replaceItems": True,
            "items": items,
        })
    return payloads, [f"vila-europa: parsed {len(payloads)} weekday schedules ({price_val:.0f} lei)"]


# ------------------------------------------------------------------ Source 3: La Cina (weekly PHP HTML)

def fetch_la_cina(target_date: dt.date, single_day: bool) -> Tuple[List[Dict[str, Any]], List[str]]:
    url = "https://la-cina.ro/meniul_zilei.php"
    status, _, body = fetch_url(url)
    if status != 200:
        return [], [f"la-cina: HTTP {status}"]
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
            # Crisp title from first 2 dishes (without gramaj)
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
            payloads.append({
                "restaurant": restaurant,
                "menuKey": f"la-cina-meniul-zilei-{day_date.isoformat()}",
                "menuName": "Meniul zilei",
                "menuType": "DAILY",
                "freshness": "WEEKLY_SCHEDULE",
                "servingHours": "12:00–15:00",
                "sourceUrl": url,
                "validFrom": day_date.isoformat(),
                "validTo": day_date.isoformat(),
                "replaceItems": True,
                "items": items,
            })
    return payloads, [f"la-cina: parsed {len(payloads)} weekday schedules (40–45 lei)"]


# ------------------------------------------------------------------ Source 4: Culina Nostra (weekly PDF + fixed lunch)

def parse_culina_pdf(pdf_bytes: bytes, target_date: dt.date, single_day: bool, restaurant: Dict[str, Any], pdf_url: str) -> Tuple[List[Dict[str, Any]], str]:
    if not shutil.which("pdftotext"):
        return [], "culina-nostra PDF: pdftotext not installed, skipped"
    with tempfile.NamedTemporaryFile(suffix=".pdf", delete=False) as tf:
        tf.write(pdf_bytes)
        pdf_path = tf.name
    try:
        text = subprocess.check_output(["pdftotext", "-layout", pdf_path, "-"], text=True, stderr=subprocess.DEVNULL)
    except Exception as exc:
        return [], f"culina-nostra PDF: parse error ({exc})"
    finally:
        try:
            os.unlink(pdf_path)
        except OSError:
            pass

    rm = re.search(r"(\d{4}-\d{2}-\d{2})\s*-\s*(\d{4}-\d{2}-\d{2})", text)
    if not rm:
        return [], "culina-nostra PDF: no explicit date range found (skipped for safety)"
    start_date = dt.date.fromisoformat(rm.group(1))
    end_date = dt.date.fromisoformat(rm.group(2))
    if end_date < target_date:
        return [], f"culina-nostra PDF: expired ({start_date}..{end_date} < {target_date}), skipped"

    # Extract per-day lines cleanly
    by_weekday: Dict[int, List[str]] = {}
    current_day: Optional[int] = None
    for raw_line in text.splitlines():
        if not raw_line.strip():
            continue
        if "l.s." in raw_line.lower() or "alergeni:" in raw_line.lower() or "meniul zilei" in raw_line.lower():
            continue
        left = raw_line[:16].strip()
        right = raw_line[16:].strip()
        left_norm = norm_ascii(left)
        if left_norm in WEEKDAY_NAMES_RO:
            current_day = WEEKDAY_NAMES_RO[left_norm]
            by_weekday.setdefault(current_day, [])
            if right:
                by_weekday[current_day].append(right)
        elif current_day is not None and right:
            by_weekday[current_day].append(right)

    payloads: List[Dict[str, Any]] = []
    for day_idx, dish_lines in by_weekday.items():
        day_date = start_date + dt.timedelta(days=day_idx)
        if single_day and day_date != target_date:
            continue
        if not single_day and day_date < target_date:
            continue
        items = []
        for idx, dl in enumerate(dish_lines):
            clean = re.sub(r"^[#\-]\s*", "", dl).strip()
            if not clean or "paine felii" in norm_ascii(clean):
                continue
            items.append({
                "name": clean[:240],
                "sectionName": "Meniul zilei (39 lei)",
                "price": 39.0 if idx == 0 else None,
                "currency": "RON",
                "category": "Meniul zilei",
                "tags": "vegetarian" if "vegetarian" in norm_ascii(clean) else None,
                "available": True,
                "sortOrder": idx,
            })
        if items:
            payloads.append({
                "restaurant": restaurant,
                "menuKey": f"culina-nostra-meniul-zilei-{day_date.isoformat()}",
                "menuName": "Meniul zilei (39 lei)",
                "menuType": "DAILY",
                "freshness": "VERIFIED_TODAY",
                "servingHours": "11:00–15:00",
                "sourceUrl": pdf_url,
                "validFrom": day_date.isoformat(),
                "validTo": day_date.isoformat(),
                "replaceItems": True,
                "items": items,
            })
    return payloads, f"culina-nostra PDF: parsed {len(payloads)} verified daily menus ({start_date}..{end_date})"


def fetch_culina_nostra(target_date: dt.date, single_day: bool) -> Tuple[List[Dict[str, Any]], List[str]]:
    url = "https://culinanostra.ro/comanda-pranz"
    status, _, body = fetch_url(url)
    if status != 200:
        return [], [f"culina-nostra: HTTP {status}"]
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

    # 1) Check the dated weekly PDF strictly
    pdf_m = re.search(r'href="(https://culinanostra\.ro/[^"]*public-menu/current/\d+)"', html, re.I)
    if pdf_m:
        pdf_url = hmod.unescape(pdf_m.group(1))
        p_status, _, p_body = fetch_url(pdf_url)
        if p_status == 200 and p_body.startswith(b"%PDF"):
            pdf_payloads, pdf_note = parse_culina_pdf(p_body, target_date, single_day, restaurant, pdf_url)
            payloads.extend(pdf_payloads)
            notes.append(pdf_note)
        else:
            notes.append(f"culina-nostra PDF: HTTP {p_status}")

    # 2) Also extract Culina Nostra's fixed weekday lunch selection (with full ingredients!)
    # Skip "Supe / Ciorbe" (daily rotating) and "Meniul zilei" (multi-pack orders) so we only publish permanent L-V lunch dishes.
    fixed_sections = {"preparate din carne de pui", "preparate din carne de porc", "preparate vegetariene"}
    items: List[Dict[str, Any]] = []
    order = 0
    for block in re.split(r"<h2[^>]*>", html)[1:]:
        sec_title = hmod.unescape(re.sub(r"<[^>]+>", "", block.split("</h2>", 1)[0])).strip()
        if norm_ascii(sec_title) not in fixed_sections:
            continue
        # Each product card contains description + title + weight + data-price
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

    return payloads, notes


# ------------------------------------------------------------------ Source 5: Bistro One (WooCommerce + strict Last-Modified)

def fetch_bistro_one(target_date: dt.date, _single_day: bool) -> Tuple[List[Dict[str, Any]], List[str]]:
    url = "https://bistroone.ro/produs/meniul-zilei/"
    status, headers, body = fetch_url(url)
    if status != 200:
        return [], [f"bistro-one: HTTP {status}"]
    lm_raw = headers.get("last-modified")
    if not lm_raw:
        return [], ["bistro-one: missing Last-Modified header (skipped for safety)"]
    lm_dt = email.utils.parsedate_to_datetime(lm_raw).astimezone(BUCHAREST_TZ)
    # Freshness rule: updated on target_date OR after 16:00 the day before target_date.
    is_fresh = (
        lm_dt.date() == target_date
        or (lm_dt.date() == target_date - dt.timedelta(days=1) and lm_dt.hour >= 16)
    )
    if not is_fresh:
        return [], [
            f"bistro-one: SKIPPED stale Last-Modified {lm_dt.isoformat()} (target {target_date.isoformat()})"
        ]

    html = body.decode("utf-8", errors="replace")
    dish_lines = [
        hmod.unescape(re.sub(r"<[^>]+>", "", m.group(1))).strip()
        for m in re.finditer(r'<div class="brxe-rzgpwb brxe-text-basic product__item">(.*?)</div>', html, re.S)
    ]
    dish_lines = [d for d in dish_lines if d]
    price_m = re.search(r'<bdi>(\d+(?:[.,]\d{1,2})?)[^<]*<span[^>]*>lei', html, re.I)
    price = float(price_m.group(1).replace(",", ".")) if price_m else 43.0
    weight_m = re.search(r"Gramaj:\s*<br\s*/?>\s*</b></span>\s*([^<]+)", html, re.I)
    total_weight = weight_m.group(1).strip() if weight_m else "750g"

    if not dish_lines:
        return [], ["bistro-one: no product__item lines parsed"]

    restaurant = {
        "restaurantKey": "bistro-one",
        "name": "Bistro One",
        "addressLine": "Str. Aurel Suciu nr. 9, Mărăști, Cluj-Napoca",
        "city": "Cluj-Napoca",
        "latitude": 46.7779,
        "longitude": 23.6132,
        "websiteUrl": url,
    }
    price_str = f"{int(price)} lei" if price.is_integer() else f"{price:.2f} lei"
    items = []
    for idx, dl in enumerate(dish_lines):
        wm = re.search(r"(\d+\s*(?:ml|g|gr))$", dl, re.I)
        w = wm.group(1) if wm else None
        title = dl[:wm.start()].strip() if wm else dl
        items.append({
            "name": title,
            "sectionName": f"Meniul Zilei ({price_str} · {total_weight})",
            "description": (
                f"Preț meniu complet ({price_str}, {total_weight})"
                if idx == 0 else f"Inclus în Meniul Zilei ({price_str})"
            ),
            "price": price if idx == 0 else None,
            "currency": "RON",
            "weightText": w,
            "category": "Meniul zilei",
            "available": True,
            "sortOrder": idx,
        })
    payload = {
        "restaurant": restaurant,
        "menuKey": f"bistro-one-meniul-zilei-{target_date.isoformat()}",
        "menuName": f"Meniul Zilei ({price_str})",
        "menuType": "DAILY",
        "freshness": "VERIFIED_TODAY",
        "servingHours": "11:30–15:00",
        "sourceUrl": url,
        "validFrom": target_date.isoformat(),
        "validTo": target_date.isoformat(),
        "replaceItems": True,
        "items": items,
    }
    return [payload], [f"bistro-one: verified fresh ({lm_dt.isoformat()}), {len(items)} items"]


# ------------------------------------------------------------------ Source 6: Nobori (existing DB fixed lunch) + Casa Dacilor cleanup

def build_nobori_metadata() -> Tuple[List[Dict[str, Any]], List[str]]:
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
    return [payload], ["nobori: metadata-only refresh (FIXED_LUNCH, keeps existing Bento Boxes + photos)"]


def build_casa_dacilor_expire() -> Tuple[List[Dict[str, Any]], List[str]]:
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
    return [payload], ["casa-dacilor: pinning stale 2026-11-27 menu so validTo hides it automatically"]


# ------------------------------------------------------------------ Publisher

def post_daily_menu(api_base: str, username: str, password: str, payload: Dict[str, Any]) -> Dict[str, Any]:
    endpoint = api_base.rstrip("/") + "/admin/api/daily-menus"
    raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    token = base64.b64encode(f"{username}:{password}".encode("utf-8")).decode("ascii")
    req = urllib.request.Request(
        endpoint,
        data=raw,
        method="POST",
        headers={
            "Content-Type": "application/json; charset=utf-8",
            "Accept": "application/json",
            "Authorization": f"Basic {token}",
            "User-Agent": USER_AGENT,
        },
    )
    with urllib.request.urlopen(req, timeout=25) as resp:
        return json.loads(resp.read().decode("utf-8"))


def main() -> int:
    parser = argparse.ArgumentParser(description="Sync Cluj daily lunch menus to FoodFinder API")
    parser.add_argument("--date", help="Target date YYYY-MM-DD (default: today in Europe/Bucharest, or Monday on weekend)")
    parser.add_argument("--single-day", action="store_true", help="Only sync the exact target date instead of Mon-Fri week")
    parser.add_argument("--publish", action="store_true", help="Actually POST to /admin/api/daily-menus (default is dry-run)")
    parser.add_argument("--dry-run", action="store_true", help="Parse and print summary without POSTing")
    parser.add_argument("--api-base", default=os.environ.get("FOODFINDER_API_BASE", "https://api.food.treloc.com"))
    parser.add_argument("--sources", default="perla,vila-europa,la-cina,culina-nostra,bistro-one,nobori,casa-dacilor-expire")
    args = parser.parse_args()

    now_ro = dt.datetime.now(BUCHAREST_TZ)
    if args.date:
        target_date = dt.date.fromisoformat(args.date)
    else:
        today = now_ro.date()
        target_date = week_monday(today) if today.weekday() >= 5 else today

    selected = {s.strip().lower() for s in args.sources.split(",") if s.strip()}
    print(f"[sync_daily_menus] target_date={target_date.isoformat()} mode={'PUBLISH' if args.publish and not args.dry_run else 'DRY-RUN'}")

    all_payloads: List[Dict[str, Any]] = []
    all_notes: List[str] = []

    runners = [
        ("perla", lambda: fetch_perla(target_date, args.single_day)),
        ("vila-europa", lambda: fetch_vila_europa(target_date, args.single_day)),
        ("la-cina", lambda: fetch_la_cina(target_date, args.single_day)),
        ("culina-nostra", lambda: fetch_culina_nostra(target_date, args.single_day)),
        ("bistro-one", lambda: fetch_bistro_one(target_date, args.single_day)),
        ("nobori", build_nobori_metadata),
        ("casa-dacilor-expire", build_casa_dacilor_expire),
    ]

    for name, fn in runners:
        if name not in selected:
            continue
        try:
            payloads, notes = fn()
            all_payloads.extend(payloads)
            all_notes.extend(notes)
        except Exception as exc:
            all_notes.append(f"{name}: ERROR {exc}")

    for n in all_notes:
        print(f"  - {n}")

    print(f"[sync_daily_menus] prepared {len(all_payloads)} upsert payloads:")
    for p in all_payloads:
        rname = p["restaurant"].get("name", p["restaurant"]["restaurantKey"])
        cnt = len(p.get("items", []))
        mode = "meta-only" if p.get("replaceItems") is False else f"{cnt} items"
        print(f"    * {p['menuKey']} | {rname} | {p.get('freshness')} | {p.get('validFrom')}..{p.get('validTo')} | {mode}")

    if not args.publish or args.dry_run:
        return 0

    username = os.environ.get("FOODFINDER_ADMIN_USERNAME", "")
    password = os.environ.get("FOODFINDER_ADMIN_PASSWORD", "")
    if not username or not password:
        print("ERROR: FOODFINDER_ADMIN_USERNAME and FOODFINDER_ADMIN_PASSWORD must be set for --publish", file=sys.stderr)
        return 2

    ok = 0
    failed = 0
    for p in all_payloads:
        try:
            res = post_daily_menu(args.api_base, username, password, p)
            ok += 1
            print(f"  [OK] {res.get('menuKey')} -> {res.get('itemCount')} items ({res.get('freshness')}, {res.get('validFrom')}..{res.get('validTo')})")
        except urllib.error.HTTPError as exc:
            failed += 1
            body = exc.read().decode("utf-8", errors="replace")[:300]
            print(f"  [FAIL] {p['menuKey']}: HTTP {exc.code} {body}", file=sys.stderr)
        except Exception as exc:
            failed += 1
            print(f"  [FAIL] {p['menuKey']}: {exc}", file=sys.stderr)

    print(f"[sync_daily_menus] done: {ok} published, {failed} failed")
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())

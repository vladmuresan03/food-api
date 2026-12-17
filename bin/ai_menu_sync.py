#!/usr/bin/env python3
"""
AI-assisted permanent menu extractor, change detector, diff engine, and
idempotent food-api catalog importer for FoodFinder Cluj-Napoca.

Supports 7 source adapters (configured in bin/menu_sources.json):
  1. woocommerce_store    - Deterministic WooCommerce Store API JSON
  2. smart_menu           - Deterministic smart-menu.ro public RTDB JSON
  3. jsonld_menu          - Deterministic schema.org/Menu JSON-LD (e.g. linkuit.ro)
  4. dflip_pdf_ai         - Auto-discover WordPress dFlip PDF -> pdftotext -> MiniMax-M2.7 + verbatim validator
  5. pdf_ai               - Direct PDF URL -> pdftotext -> MiniMax-M2.7 + verbatim validator
  6. html_ai              - Public HTML menu page(s) -> cleaned text -> MiniMax-M2.7 + verbatim validator
  7. image_gallery_ocr_ai - Official JPEG/PNG menu pages -> macOS Vision OCR -> MiniMax-M2.7 + verbatim validator

Key design principles:
  - ZERO tokens when unchanged: computes SHA-256 contentHash of normalized source
    before invoking MiniMax. Use --force to re-extract unchanged sources.
  - Anti-hallucination verbatim validator: every AI-extracted dish name and price
    is mathematically verified against the raw text of the chunk/page it came from.
  - Safe additive sync: posts menus/products/menu-items/ingredients CSVs with
    dryRun=true validation before live upsert; never touches existing DAILY/WEEKLY
    lunch menus, restaurant GPS coordinates, or cover photos.
  - Zero hardcoded secrets: reads MINIMAX_API_KEY and FOODFINDER_ADMIN_* from env
    or local ignored dotenv files.

Usage:
  python3 bin/ai_menu_sync.py --check
  python3 bin/ai_menu_sync.py --sources bistro-one,chios --dry-run
  python3 bin/ai_menu_sync.py --sources marty --dry-run --model MiniMax-M2.7
  python3 bin/ai_menu_sync.py --sources bistro-one,chios,marty,la-cina --apply
"""

from __future__ import annotations

import argparse
import csv
import datetime as dt
import hashlib
import html as hmod
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import unicodedata
import urllib.parse
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

USER_AGENT = "FoodFinderCluj/1.0 (+https://food.treloc.com)"
DEFAULT_API_BASE = "https://api.food.treloc.com"
DEFAULT_MINIMAX_URL = "https://api.minimax.io/v1/chat/completions"
DEFAULT_MINIMAX_MODEL = "MiniMax-M2.7"
DEFAULT_SOURCES_FILE = Path(__file__).resolve().parent / "menu_sources.json"
DEFAULT_STATE_FILE = Path.home() / ".cache" / "foodfinder" / "ai_menu_state.json"

SMART_MENU_RTDB = "https://smart-menu-b68f1-default-rtdb.europe-west1.firebasedatabase.app"

PRODUCT_KEY_MAX = 60
MENU_KEY_MAX = 60
SECTION_NAME_MAX = 60
CATEGORY_MAX = 60
NAME_MAX = 250
TAGS_MAX = 250

SLUG_RE = re.compile(r"[^a-z0-9]+")
LEADING_THINK_RE = re.compile(r"(?is)^\s*<think>.*?</think>\s*")
EMOJI_RE = re.compile(
    "[\U0001F300-\U0001FAFF\U00002600-\U000027BF\U0000FE00-\U0000FE0F\U0001F1E6-\U0001F1FF\u200b-\u200f\ufeff]+"
)

ALLERGEN_KEYWORDS: Dict[str, List[str]] = {
    "gluten": ["grau", "wheat", "faina", "flour", "orz", "ovaz", "secara", "paste ", "paine", "bread", "gluten", "panko", "pesmet", "crutoane", "spaghetti", "penne", "tagliatelle", "gnocchi", "ravioli", "focaccia", "pizza", "briosa", "chifla"],
    "crustaceans": ["creveti", "shrimp", "prawn", "crab", "homar", "langusta", "crustacee"],
    "eggs": ["oua", "ou", "egg", "maioneza", "galbenus", "albus"],
    "fish": ["peste", "ton", "somon", "cod", "sardine", "macrou", "pastrav", "dorada", "biban", "salau", "crap", "ansoa", "anxoa"],
    "peanuts": ["arahide", "peanut"],
    "soybeans": ["soia", "soy", "edamame", "tofu"],
    "milk": ["lapte", "lactoza", "lactate", "branza", "cheese", "cheddar", "mozzarella", "smantana", "parmezan", "parmesan", "feta", "brie", "cascaval", "iaurt", "unt", "butter", "ricotta", "pecorino", "gorgonzola", "grana", "bechamel", "mascarpone", "frisca", "halloumi", "burrata"],
    "nuts": ["nuci", "nuca", "migdale", "fistic", "caju", "alune de padure", "alune", "pecan", "macadamia", "fructe cu coaja"],
    "celery": ["telina", "celery"],
    "mustard": ["mustar", "mustard"],
    "sesame": ["susan", "sesame", "tahini"],
    "sulphites": ["sulfiti", "sulfite", "metabisulfit"],
    "lupin": ["lupin"],
    "molluscs": ["scoici", "calmar", "calamari", "caracatita", "midii", "moluste", "stridii"],
}

# ------------------------------------------------------------------ Helpers


def norm_ascii(text: str) -> str:
    s = unicodedata.normalize("NFKD", text or "")
    s = "".join(ch for ch in s if not unicodedata.combining(ch))
    return re.sub(r"\s+", " ", s).strip().lower()


def slugify(text: str) -> str:
    s = norm_ascii(text)
    s = SLUG_RE.sub("-", s).strip("-")
    return s


def strip_emojis(text: str) -> str:
    return re.sub(r"\s+", " ", EMOJI_RE.sub(" ", text or "")).strip()


def clean_html_text(raw: str) -> str:
    if not raw:
        return ""
    s = re.sub(r"<script[^>]*>.*?</script>|<style[^>]*>.*?</style>", " ", raw, flags=re.S | re.I)
    s = re.sub(r"<br\s*/?>|</p>|</div>|</li>|</tr>|</h[1-6]>", "\n", s, flags=re.I)
    s = re.sub(r"<[^>]+>", " ", s)
    s = hmod.unescape(s)
    lines = [re.sub(r"[ \t]+", " ", l).strip() for l in s.splitlines()]
    return "\n".join(l for l in lines if l)


def parse_weight_grams(weight_text: Optional[str]) -> Optional[int]:
    if not weight_text:
        return None
    s = norm_ascii(weight_text)
    # Match first mass value like "300 g", "300gr.", "0.5 kg", "150/100g" (sums slash parts)
    m_kg = re.search(r"(\d+(?:[.,]\d+)?)\s*kg\b", s)
    if m_kg:
        return int(round(float(m_kg.group(1).replace(",", ".")) * 1000))
    m_slash = re.match(r"^(\d+(?:\s*/\s*\d+)+)\s*(?:g|gr\.?)\b", s)
    if m_slash:
        parts = [int(x.strip()) for x in m_slash.group(1).split("/") if x.strip().isdigit()]
        return sum(parts) if parts else None
    m_g = re.search(r"(\d+(?:[.,]\d+)?)\s*(?:g|gr\.?)\b", s)
    if m_g:
        val = int(round(float(m_g.group(1).replace(",", "."))))
        if 5 <= val <= 15000:
            return val
    return None


def detect_allergens(text: str) -> List[str]:
    low = norm_ascii(text)
    if not low:
        return []
    words = set(re.findall(r"\b[a-z]+\b", low))
    found: List[str] = []
    for code, kws in ALLERGEN_KEYWORDS.items():
        for kw in kws:
            if len(kw) <= 4:
                if kw in words:
                    found.append(code)
                    break
            else:
                if kw in low:
                    found.append(code)
                    break
    return found


def detect_dietary_tags(name: str, desc: str, extra: Optional[List[str]] = None) -> List[str]:
    tags: List[str] = []
    seen: Set[str] = set()
    for t in (extra or []):
        sl = slugify(t)
        if sl and sl not in seen:
            seen.add(sl)
            tags.append(sl)
    blob = norm_ascii(f"{name} {desc}")
    if any(k in blob for k in ("de post", "vegan", "plant based", "plant-based")):
        for t in ("de-post", "vegan", "vegetarian"):
            if t not in seen:
                seen.add(t)
                tags.append(t)
    elif "vegetarian" in blob or "veggie" in blob:
        if "vegetarian" not in seen:
            seen.add("vegetarian")
            tags.append("vegetarian")
    if any(k in blob for k in ("picant", "spicy", "jalapeno", "chili", "habanero", "diavola")):
        if "picant" not in seen:
            seen.add("picant")
            tags.append("picant")
    return tags


def parse_dotenv(path: Path) -> Dict[str, str]:
    out: Dict[str, str] = {}
    if not path.is_file():
        return out
    for line in path.read_text(encoding="utf-8", errors="ignore").splitlines():
        s = line.strip()
        if not s or s.startswith("#") or "=" not in s:
            continue
        k, v = s.split("=", 1)
        out[k.strip()] = v.strip().strip('"').strip("'")
    return out


def resolve_minimax_config(args: argparse.Namespace) -> Tuple[str, str, str, float]:
    env_candidates = [
        Path.home() / ".config" / "foodfinder" / "minimax.env",
        Path("/Users/vladm/dev/projects/news/lr-faza0/scripts/.env"),
    ]
    file_env: Dict[str, str] = {}
    for p in env_candidates:
        if p.is_file():
            file_env.update(parse_dotenv(p))
            if file_env.get("MINIMAX_API_KEY"):
                break

    api_key = (
        os.environ.get("MINIMAX_API_KEY")
        or os.environ.get("FOODFINDER_LLM_API_KEY")
        or file_env.get("MINIMAX_API_KEY")
        or ""
    ).strip()

    raw_url = (
        args.minimax_url
        or os.environ.get("MINIMAX_API_URL")
        or file_env.get("MINIMAX_API_URL")
        or file_env.get("MINIMAX_URL")
        or DEFAULT_MINIMAX_URL
    ).strip()
    if raw_url.endswith("/v1") or raw_url.endswith("/v1/"):
        raw_url = raw_url.rstrip("/") + "/chat/completions"

    model = (
        args.model
        or os.environ.get("MINIMAX_MODEL")
        or file_env.get("MINIMAX_MODEL")
        or DEFAULT_MINIMAX_MODEL
    ).strip()

    rate_per_sec = float(os.environ.get("MINIMAX_RATE_PER_SEC") or file_env.get("MINIMAX_RATE_PER_SEC") or "2")
    min_interval = max(0.35, 1.0 / max(0.2, rate_per_sec))
    return api_key, raw_url, model, min_interval


def resolve_admin_creds(args: argparse.Namespace) -> Tuple[str, str]:
    file_env = parse_dotenv(Path(args.admin_env)) if args.admin_env else {}
    cfg_env = parse_dotenv(Path.home() / ".config" / "foodfinder" / "admin.env")
    user = (
        os.environ.get("FOODFINDER_ADMIN_USERNAME")
        or file_env.get("FOODFINDER_ADMIN_USERNAME")
        or cfg_env.get("FOODFINDER_ADMIN_USERNAME")
        or ""
    ).strip()
    pwd = (
        os.environ.get("FOODFINDER_ADMIN_PASSWORD")
        or file_env.get("FOODFINDER_ADMIN_PASSWORD")
        or cfg_env.get("FOODFINDER_ADMIN_PASSWORD")
        or ""
    ).strip()
    return user, pwd


def curl_get(url: str, timeout: int = 30, accept: Optional[str] = None) -> Tuple[int, bytes]:
    cmd = ["curl", "-4", "-sSL", "--max-time", str(timeout), "-A", USER_AGENT]
    if accept:
        cmd += ["-H", f"Accept: {accept}"]
    with tempfile.NamedTemporaryFile(delete=False) as tf:
        out_path = tf.name
    try:
        cmd += ["-o", out_path, "-w", "%{http_code}", url]
        res = subprocess.run(cmd, capture_output=True, text=True, check=False)
        code = int(res.stdout.strip()) if res.stdout.strip().isdigit() else 0
        data = Path(out_path).read_bytes() if Path(out_path).exists() else b""
        return code, data
    finally:
        try:
            os.unlink(out_path)
        except OSError:
            pass


def sha256_text(text: str) -> str:
    norm = re.sub(r"\s+", " ", text or "").strip()
    return hashlib.sha256(norm.encode("utf-8")).hexdigest()


# ------------------------------------------------------------------ MiniMax-M2.7 Client

_LAST_LLM_CALL_AT = 0.0

AI_SYSTEM_PROMPT = """Ești un sistem strict de extragere de meniuri de restaurante din Cluj-Napoca.
Reguli obligatorii, FĂRĂ EXCEPȚIE:
1. NU INVENTA NICIODATĂ preparate, prețuri, gramaje sau ingrediente care nu apar explicit în textul sursă.
2. Dacă un preparat nu are preț vizibil în textul sursă, pune price: null (nu ghici!).
3. Extrage numele preparatului curat (în română dacă există dublură RO/EN, sau exact cum apare în meniu), cu diacritice corecte.
4. Păstrează secțiunea/categoria din meniu (ex: "Supe și ciorbe", "Burgeri", "Pizza", "Paste", "Salate", "Desert", "Cafea", "Cocktailuri").
5. Include doar preparate și băuturi reale comandabile — ignoră texte introductive, povești de brand, note GDPR, date de contact, pagini de evenimente/nunți sau antete goale.
6. Dacă pagina/fragmentul nu conține niciun preparat sau băutură cu preț/nume din meniu, returnează {"items": []}.
7. Returnează STRICT JSON valid, fără Markdown, fără explicații, fără blocuri ```json."""

AI_USER_TEMPLATE = """Extrage toate preparatele și băuturile reale din fragmentul de meniu de mai jos ({restaurant_name}, {chunk_label}).

Schema JSON obligatorie:
{{
  "sectionHint": "<secțiunea curentă dacă apare, altfel null>",
  "items": [
    {{
      "name": "<nume preparat exact din text>",
      "section": "<categoria/secțiunea din meniu, ex. Pizza, Salate, Ciorbe, Desert, Cocktailuri>",
      "price": <număr float în RON sau null dacă lipsește>,
      "currency": "RON",
      "weightText": "<ex. 350 g, 250 ml, 300/150 g sau null>",
      "description": "<ingrediente / descriere din text sau null>",
      "allergens": ["<doar dacă sunt menționați în text>"],
      "tags": ["<doar dacă textul indică explicit: vegetarian, vegan, de-post, picant>"]
    }}
  ]
}}

TEXT SURSĂ ({chunk_label}):
---
{chunk_text}
---

Returnează STRICT obiectul JSON de mai sus."""


def _extract_json_object(raw_text: str) -> Dict[str, Any]:
    s = LEADING_THINK_RE.sub("", (raw_text or "").strip()).strip()
    # Strip markdown fences if model emitted them despite instruction
    if s.startswith("```"):
        s = re.sub(r"^```(?:json)?\s*", "", s, flags=re.I)
        s = re.sub(r"\s*```$", "", s)
    s = s.strip()
    try:
        obj = json.loads(s)
        if isinstance(obj, dict):
            return obj
    except json.JSONDecodeError:
        pass
    # Fallback: find first balanced {...}
    start = s.find("{")
    end = s.rfind("}")
    if start >= 0 and end > start:
        obj = json.loads(s[start : end + 1])
        if isinstance(obj, dict):
            return obj
    raise ValueError(f"Could not parse JSON from MiniMax output: {s[:200]}")


def call_minimax(
    api_key: str,
    api_url: str,
    model: str,
    min_interval_s: float,
    restaurant_name: str,
    chunk_label: str,
    chunk_text: str,
    max_retries: int = 3,
) -> Tuple[Dict[str, Any], Dict[str, int]]:
    global _LAST_LLM_CALL_AT
    if not api_key:
        raise RuntimeError(
            "MINIMAX_API_KEY not found. Set MINIMAX_API_KEY env var or ~/.config/foodfinder/minimax.env"
        )

    payload = {
        "model": model,
        "temperature": 0.1,
        "stream": False,
        "max_completion_tokens": 16384,
        "reasoning_split": True,
        "messages": [
            {"role": "system", "content": AI_SYSTEM_PROMPT},
            {
                "role": "user",
                "content": AI_USER_TEMPLATE.format(
                    restaurant_name=restaurant_name,
                    chunk_label=chunk_label,
                    chunk_text=chunk_text,
                ),
            },
        ],
    }

    last_err: Optional[Exception] = None
    for attempt in range(1, max_retries + 1):
        now = time.monotonic()
        wait = min_interval_s - (now - _LAST_LLM_CALL_AT)
        if wait > 0:
            time.sleep(wait)
        _LAST_LLM_CALL_AT = time.monotonic()

        with tempfile.NamedTemporaryFile(mode="w", suffix=".json", encoding="utf-8", delete=False) as tf:
            json.dump(payload, tf, ensure_ascii=False)
            req_path = tf.name
        try:
            res = subprocess.run(
                [
                    "curl", "-4", "-sS", "--max-time", "180",
                    "-w", "\nHTTP_STATUS:%{http_code}",
                    "-X", "POST", api_url,
                    "-H", f"Authorization: Bearer {api_key}",
                    "-H", "Content-Type: application/json",
                    "-H", "Accept: application/json",
                    "--data-binary", f"@{req_path}",
                ],
                capture_output=True, text=True, check=False,
            )
        finally:
            try:
                os.unlink(req_path)
            except OSError:
                pass

        out = res.stdout
        status_str = out.rsplit("HTTP_STATUS:", 1)[-1].strip() if "HTTP_STATUS:" in out else "0"
        body = out.rsplit("HTTP_STATUS:", 1)[0].strip() if "HTTP_STATUS:" in out else out
        status = int(status_str) if status_str.isdigit() else 0

        if status == 200:
            try:
                resp = json.loads(body)
                base_resp = resp.get("base_resp") or {}
                if base_resp.get("status_code") not in (None, 0):
                    raise RuntimeError(f"MiniMax API error: {base_resp}")
                choices = resp.get("choices") or []
                if not choices:
                    raise RuntimeError(f"MiniMax returned empty choices: {body[:200]}")
                content = (choices[0].get("message") or {}).get("content") or ""
                parsed = _extract_json_object(content)
                usage = resp.get("usage") or {}
                return parsed, {
                    "prompt_tokens": int(usage.get("prompt_tokens") or 0),
                    "completion_tokens": int(usage.get("completion_tokens") or 0),
                    "total_tokens": int(usage.get("total_tokens") or 0),
                }
            except Exception as exc:
                last_err = exc
                if attempt < max_retries:
                    time.sleep(2.0 * attempt)
                    continue
                raise
        elif status in (429, 500, 502, 503, 504):
            last_err = RuntimeError(f"MiniMax HTTP {status}: {body[:200]}")
            time.sleep(3.0 * attempt)
            continue
        else:
            raise RuntimeError(f"MiniMax HTTP {status}: {body[:300]}")

    raise RuntimeError(f"MiniMax failed after {max_retries} attempts: {last_err}")


# ------------------------------------------------------------------ Verbatim Anti-Hallucination Validator


def _extract_source_numbers(raw_text: str) -> Set[str]:
    """Return canonical numeric strings (both integer and 1-2 decimal forms) found verbatim in source."""
    nums: Set[str] = set()
    for m in re.finditer(r"(?<!\d)(\d{1,4}(?:[.,]\d{1,2})?)(?=\s*(?:lei|ron)\b|\b)", raw_text or "", re.I):
        raw = m.group(1).replace(",", ".")
        try:
            val = float(raw)
        except ValueError:
            continue
        nums.add(f"{val:.2f}")
        if val == int(val):
            nums.add(str(int(val)))
    return nums


def _name_is_grounded(name: str, source_norm: str, source_tokens: Set[str]) -> bool:
    nm = norm_ascii(name)
    if not nm or len(nm) < 2:
        return False
    if nm in source_norm:
        return True
    # Token overlap check for words >= 3 chars (handles minor line-wrap splits or capitalization)
    tokens = [t for t in re.findall(r"[a-z0-9]{3,}", nm) if t not in ("din", "sau", "pentru", "este", "sunt", "cu")]
    if not tokens:
        # Short dish name like "Apa" or "Ceai" -> check exact word
        short_tokens = re.findall(r"[a-z0-9]{2,}", nm)
        return any(t in source_tokens for t in short_tokens)
    hits = 0
    for t in tokens:
        if t in source_tokens or t in source_norm:
            hits += 1
        elif len(t) >= 5 and t[:4] in source_norm:
            hits += 1
    return (hits / len(tokens)) >= 0.5


SECTION_OCR_FIXES = {
    "cafea": "Cafea",
    "fresh &umonade": "Fresh & Limonade",
    "fresh & limonade": "Fresh & Limonade",
    "meniu traditional": "Meniu tradițional",
    "bere fara alcool": "Bere fără alcool",
    "traditionale": "Tradiționale",
    "vinuri": "Vinuri",
}


def normalize_section_name(
    raw: str,
    fallback: str = "Meniu",
    aliases: Optional[Dict[str, str]] = None,
) -> str:
    s = re.sub(r"\s+", " ", strip_emojis(raw or "")).strip(" -•*:")
    if not s:
        return fallback
    low = norm_ascii(s)
    if aliases:
        for k, v in aliases.items():
            if norm_ascii(k) == low:
                return v[:SECTION_NAME_MAX]
    if low in SECTION_OCR_FIXES:
        return SECTION_OCR_FIXES[low]
    if s.isupper() and len(s) > 3:
        s = s[0].upper() + s[1:].lower()
    elif s and s[0].islower():
        s = s[0].upper() + s[1:]
    return s[:SECTION_NAME_MAX]


def normalize_item_name(raw: str) -> str:
    s = re.sub(r"\s+", " ", strip_emojis(raw or "")).strip(" -•*:")
    if len(s) > 4 and s.isupper():
        s = s[0].upper() + s[1:].lower()
    elif s and s[0].islower():
        s = s[0].upper() + s[1:]
    return s[:NAME_MAX]


def validate_ai_chunk_items(
    raw_items: List[Dict[str, Any]],
    chunk_text: str,
    default_section: str = "Meniu",
    require_price: bool = False,
) -> Tuple[List[Dict[str, Any]], Dict[str, int]]:
    source_norm = norm_ascii(chunk_text)
    source_tokens = set(re.findall(r"[a-z0-9]{2,}", source_norm))
    source_nums = _extract_source_numbers(chunk_text)

    stats = {
        "raw": len(raw_items),
        "kept": 0,
        "rejected_ungrounded_name": 0,
        "rejected_ungrounded_price": 0,
        "price_verified": 0,
    }
    kept: List[Dict[str, Any]] = []

    for it in raw_items:
        if not isinstance(it, dict):
            continue
        name = re.sub(r"\s+", " ", strip_emojis(str(it.get("name") or ""))).strip(" -•*:")
        if not name or len(name) < 2:
            continue
        if not _name_is_grounded(name, source_norm, source_tokens):
            stats["rejected_ungrounded_name"] += 1
            continue

        price_val: Optional[float] = None
        raw_price = it.get("price")
        if raw_price is not None and raw_price != "":
            try:
                p = float(str(raw_price).replace(",", ".").strip())
                if 2.0 <= p <= 2500.0:
                    price_val = round(p, 2)
            except ValueError:
                price_val = None

        if price_val is not None:
            p_key = f"{price_val:.2f}"
            p_int = str(int(price_val)) if price_val == int(price_val) else None
            if p_key in source_nums or (p_int and p_int in source_nums):
                stats["price_verified"] += 1
            else:
                stats["rejected_ungrounded_price"] += 1
                continue
        elif require_price:
            stats["rejected_missing_price"] = stats.get("rejected_missing_price", 0) + 1
            continue

        section = normalize_section_name(str(it.get("section") or default_section), default_section)
        desc = re.sub(r"\s+", " ", str(it.get("description") or "")).strip() or None
        weight_text = re.sub(r"\s+", " ", str(it.get("weightText") or "")).strip() or None
        allergens = [str(a).strip() for a in (it.get("allergens") or []) if str(a).strip()]
        extra_tags = [str(t).strip() for t in (it.get("tags") or []) if str(t).strip()]

        if allergens and desc and "alergeni" not in norm_ascii(desc):
            desc = f"{desc} | Alergeni: {', '.join(allergens)}"
        elif allergens and not desc:
            desc = f"Alergeni: {', '.join(allergens)}"

        kept.append({
            "name": normalize_item_name(name),
            "section": section[:SECTION_NAME_MAX],
            "price": price_val,
            "currency": "RON",
            "weightText": weight_text[:100] if weight_text else None,
            "description": desc[:1000] if desc else None,
            "tags": detect_dietary_tags(name, desc or "", extra_tags),
            "allergens": detect_allergens(f"{name} {desc or ''} {' '.join(allergens)}"),
        })
        stats["kept"] += 1

    return kept, stats


# ------------------------------------------------------------------ macOS Vision OCR helper

SWIFT_OCR_SOURCE = r"""
import Foundation
import Vision
import AppKit

guard CommandLine.arguments.count >= 2 else {
    fputs("usage: ocr <image_path>...\n", stderr)
    exit(2)
}
for path in CommandLine.arguments.dropFirst() {
    let url = URL(fileURLWithPath: path)
    guard let img = NSImage(contentsOf: url),
          let cg = img.cgImage(forProposedRect: nil, context: nil, hints: nil) else {
        fputs("WARN: could not load \(path)\n", stderr)
        continue
    }
    let req = VNRecognizeTextRequest()
    req.recognitionLevel = .accurate
    req.recognitionLanguages = ["ro-RO", "en-US"]
    req.usesLanguageCorrection = true
    let handler = VNImageRequestHandler(cgImage: cg, options: [:])
    do {
        try handler.perform([req])
        print("=== PAGE: \(url.lastPathComponent) ===")
        let sorted = (req.results ?? []).sorted { a, b in
            let ay = a.boundingBox.origin.y
            let by = b.boundingBox.origin.y
            if abs(ay - by) > 0.015 { return ay > by }
            return a.boundingBox.origin.x < b.boundingBox.origin.x
        }
        for obs in sorted {
            if let top = obs.topCandidates(1).first {
                print(top.string)
            }
        }
    } catch {
        fputs("WARN: OCR failed for \(path): \(error)\n", stderr)
    }
}
"""


def ensure_vision_ocr_binary() -> Path:
    bin_path = Path(tempfile.gettempdir()) / "foodfinder_vision_ocr_v1"
    if bin_path.is_file() and os.access(bin_path, os.X_OK):
        return bin_path
    src_path = Path(tempfile.gettempdir()) / "foodfinder_vision_ocr_v1.swift"
    src_path.write_text(SWIFT_OCR_SOURCE, encoding="utf-8")
    res = subprocess.run(
        ["swiftc", "-O", str(src_path), "-o", str(bin_path)],
        capture_output=True, text=True, check=False,
    )
    if res.returncode != 0:
        raise RuntimeError(f"Failed to compile macOS Vision OCR helper: {res.stderr[:400]}")
    return bin_path


# ------------------------------------------------------------------ Source Adapters


def extract_woocommerce_store(src: Dict[str, Any]) -> Tuple[str, List[Dict[str, Any]], Dict[str, Any]]:
    base_url = src["url"].rstrip("/")
    exclude_cats = {norm_ascii(c) for c in (src.get("excludeCategories") or [])}
    include_cats = {norm_ascii(c) for c in (src.get("includeCategories") or [])}
    all_products: List[Dict[str, Any]] = []
    page = 1
    while page <= 20:
        sep = "&" if "?" in base_url else "?"
        code, raw = curl_get(f"{base_url}{sep}per_page=100&page={page}", timeout=25)
        if code != 200:
            if page == 1:
                raise RuntimeError(f"WooCommerce HTTP {code} for {base_url}")
            break
        batch = json.loads(raw.decode("utf-8"))
        if not isinstance(batch, list) or not batch:
            break
        all_products.extend(batch)
        if len(batch) < 100:
            break
        page += 1

    # Hash canonical raw items for change detection
    canonical_for_hash = json.dumps(
        [
            (p.get("id"), p.get("name"), (p.get("prices") or {}).get("price"), p.get("short_description"), p.get("description"))
            for p in all_products
        ],
        ensure_ascii=False, sort_keys=True,
    )
    content_hash = sha256_text(canonical_for_hash)

    items: List[Dict[str, Any]] = []
    for p in all_products:
        cats = [hmod.unescape(str(c.get("name") or "")).strip() for c in (p.get("categories") or []) if c.get("name")]
        if any(norm_ascii(c) in exclude_cats for c in cats):
            continue
        if include_cats and not any(norm_ascii(c) in include_cats for c in cats):
            continue
        if p.get("is_purchasable") is False and not (p.get("prices") or {}).get("price"):
            continue
        name = hmod.unescape(str(p.get("name") or "")).strip()
        if not name:
            continue
        prices = p.get("prices") or {}
        minor_unit = int(prices.get("currency_minor_unit") or 2)
        raw_p = prices.get("price") or prices.get("regular_price")
        price_val = round(int(raw_p) / (10 ** minor_unit), 2) if raw_p and str(raw_p).isdigit() and int(raw_p) > 0 else None
        if src.get("requirePrice") and price_val is None:
            continue
        short_desc = clean_html_text(p.get("short_description") or "")
        long_desc = clean_html_text(p.get("description") or "")
        desc = short_desc or long_desc or None
        if short_desc and long_desc and long_desc not in short_desc and len(short_desc) < 120:
            desc = f"{short_desc} — {long_desc}"[:1000]
        # Pull weight from name or description if present
        wm = re.search(r"\b(\d+(?:/\d+)?\s*(?:g|gr\.?|ml|kg|l))\b", f"{name} {desc or ''}", re.I)
        weight_text = wm.group(1) if wm else None
        section = next((c for c in cats if norm_ascii(c) in include_cats), cats[0]) if cats else "Preparate"
        imgs = p.get("images") or []
        image_url = imgs[0].get("src") if imgs and isinstance(imgs[0], dict) else None
        items.append({
            "name": name[:NAME_MAX],
            "section": section[:SECTION_NAME_MAX],
            "price": price_val,
            "currency": (prices.get("currency_code") or "RON").upper(),
            "weightText": weight_text[:100] if weight_text else None,
            "description": desc[:1000] if desc else None,
            "imageUrl": image_url,
            "tags": detect_dietary_tags(name, desc or "", src.get("defaultTags")),
            "allergens": detect_allergens(f"{name} {desc or ''}"),
        })

    section_order = [norm_ascii(s) for s in (src.get("sectionOrder") or [])]
    if section_order:
        def _sec_rank(it: Dict[str, Any]) -> Tuple[int, str]:
            sn = norm_ascii(it.get("section") or "")
            return (section_order.index(sn) if sn in section_order else len(section_order), sn)
        items.sort(key=_sec_rank)

    menu = {
        "menuKey": src["menuKey"],
        "menuName": src["menuName"],
        "sourceUrl": src.get("sourcePageUrl") or base_url,
        "items": items,
    }
    return content_hash, [menu], {"adapter": "woocommerce_store", "rawProducts": len(all_products), "keptItems": len(items)}


def extract_bruto_json(src: Dict[str, Any]) -> Tuple[str, List[Dict[str, Any]], Dict[str, Any]]:
    url = src["url"]
    code, raw = curl_get(url, timeout=25)
    if code != 200:
        raise RuntimeError(f"Bruto JSON HTTP {code} for {url}")
    text = raw.decode("utf-8", errors="replace")
    content_hash = sha256_text(text)
    data = json.loads(text)
    skip_subs = {norm_ascii(s) for s in (src.get("excludeSubcategories") or ["Valori Nutritionale", "TIGARETE"])}
    skip_subsubs = {norm_ascii(s) for s in (src.get("excludeSubsubcategories") or ["Menu of the Day"])}

    items: List[Dict[str, Any]] = []
    seen_names: Set[str] = set()
    for top in data if isinstance(data, list) else []:
        top_title = str(top.get("title") or "").strip()
        for sc in top.get("subcategories") or []:
            if sc.get("active") is False:
                continue
            sc_title = str(sc.get("title") or "").strip()
            if norm_ascii(sc_title) in skip_subs:
                continue
            for ss in sc.get("subsubcategories") or []:
                ss_title = str(ss.get("title") or "").strip()
                if norm_ascii(ss_title) in skip_subsubs:
                    continue
                cur_section = sc_title if norm_ascii(ss_title) in ("", "generic") else ss_title
                for row in ss.get("content") or []:
                    rtype = (row.get("type") or "").strip().lower()
                    title = re.sub(r"\s+", " ", str(row.get("title") or "")).strip()
                    if rtype in ("head", "superhead") and title:
                        cur_section = normalize_section_name(title, sc_title or top_title)
                        continue
                    if rtype != "item" or not title:
                        continue
                    norm_key = norm_ascii(f"{cur_section}:{title}")
                    if norm_key in seen_names:
                        continue
                    seen_names.add(norm_key)
                    raw_p = str(row.get("price") or "").strip()
                    pm = re.search(r"\d+(?:[.,]\d{1,2})?", raw_p)
                    price_val = round(float(pm.group(0).replace(",", ".")), 2) if pm else None
                    if src.get("requirePrice") and price_val is None:
                        continue
                    details = re.sub(r"\s+", " ", str(row.get("details") or "")).strip() or None
                    qty = re.sub(r"\s+", " ", str(row.get("quantity") or "")).strip() or None
                    alergens = [str(a).strip() for a in (row.get("alergens") or []) if str(a).strip()]
                    if alergens:
                        alg_str = f"Alergeni: {', '.join(alergens)}"
                        details = f"{details} | {alg_str}" if details else alg_str
                    extra_tags = list(src.get("defaultTags") or [])
                    if row.get("isVegan"):
                        extra_tags.extend(["vegan", "vegetarian", "de-post"])
                    if row.get("isGlutenFree"):
                        extra_tags.append("fara-gluten")
                    items.append({
                        "name": normalize_item_name(title),
                        "section": normalize_section_name(cur_section, sc_title or "Meniu"),
                        "price": price_val,
                        "currency": "RON",
                        "weightText": qty[:100] if qty else None,
                        "description": details[:1000] if details else None,
                        "tags": detect_dietary_tags(title, details or "", extra_tags),
                        "allergens": detect_allergens(f"{title} {details or ''}"),
                    })

    menu = {
        "menuKey": src["menuKey"],
        "menuName": src["menuName"],
        "sourceUrl": src.get("sourcePageUrl") or url,
        "items": items,
    }
    return content_hash, [menu], {"adapter": "bruto_json", "keptItems": len(items)}


def _smart_pick_lang(val: Any) -> str:
    if isinstance(val, str):
        return val.strip()
    if isinstance(val, dict):
        for lang in ("ro", "en", "de"):
            s = str(val.get(lang) or "").strip()
            if s:
                return s
    return ""


def extract_smart_menu(src: Dict[str, Any]) -> Tuple[str, List[Dict[str, Any]], Dict[str, Any]]:
    slug = src["smartMenuSlug"]
    rk = src["restaurantKey"]
    code, raw_menus = curl_get(f"{SMART_MENU_RTDB}/restaurant-menus/{slug}.json", timeout=25)
    if code != 200:
        raise RuntimeError(f"smart-menu restaurant-menus HTTP {code} for {slug}")
    menus_map = json.loads(raw_menus.decode("utf-8")) or {}

    allowed_names = {norm_ascii(m) for m in (src.get("includeMenus") or [])}
    allowed_ids = set(src.get("includeMenuIds") or [])
    sorted_menus = sorted(
        [(mid, m) for mid, m in menus_map.items() if isinstance(m, dict) and not m.get("disabled")],
        key=lambda kv: int(kv[1].get("priority") or 999),
    )

    out_menus: List[Dict[str, Any]] = []
    seen_menu_keys: Set[str] = set()
    hash_parts: List[str] = []
    total_items = 0

    for mid, mobj in sorted_menus:
        if allowed_ids and mid not in allowed_ids:
            continue
        mname_raw = strip_emojis(_smart_pick_lang(mobj.get("name"))).strip()
        if not mname_raw:
            continue
        if allowed_names and norm_ascii(mname_raw) not in allowed_names:
            continue

        code_c, raw_cats = curl_get(f"{SMART_MENU_RTDB}/menu-categories/{mid}.json", timeout=25)
        if code_c != 200:
            continue
        cats_map = json.loads(raw_cats.decode("utf-8")) or {}
        if not isinstance(cats_map, dict):
            continue

        sorted_cats = sorted(
            [(cid, c) for cid, c in cats_map.items() if isinstance(c, dict) and not c.get("disabled")],
            key=lambda kv: int(kv[1].get("priority") or 999),
        )

        menu_items: List[Dict[str, Any]] = []
        for cid, cobj in sorted_cats:
            cname = strip_emojis(_smart_pick_lang(cobj.get("name"))).strip() or mname_raw
            # Title-case ALL CAPS Romanian category names nicely
            if cname and (cname.isupper() or cname[0].islower()):
                cname = cname[0].upper() + cname[1:].lower() if cname.isupper() else cname[0].upper() + cname[1:]
            code_p, raw_prods = curl_get(f"{SMART_MENU_RTDB}/category-products/{cid}.json", timeout=25)
            if code_p != 200:
                continue
            prods_map = json.loads(raw_prods.decode("utf-8")) or {}
            if not isinstance(prods_map, dict):
                continue

            sorted_prods = sorted(
                [(pid, p) for pid, p in prods_map.items() if isinstance(p, dict)],
                key=lambda kv: int(kv[1].get("priority") or 999),
            )
            for pid, pobj in sorted_prods:
                if pobj.get("disabled") is True:
                    continue
                if str(pobj.get("isAvailable", "true")).lower() == "false":
                    continue
                if str(pobj.get("availableState") or "AVAILABLE").upper() not in ("AVAILABLE", ""):
                    continue

                pname = strip_emojis(_smart_pick_lang(pobj.get("name"))).strip()
                if not pname:
                    continue
                raw_price = pobj.get("price")
                price_val: Optional[float] = None
                if raw_price is not None and str(raw_price).strip():
                    m_p = re.search(r"\d+(?:[.,]\d{1,2})?", str(raw_price))
                    if m_p:
                        price_val = round(float(m_p.group(0).replace(",", ".")), 2)

                desc_ro = strip_emojis(_smart_pick_lang(pobj.get("description"))).strip()
                ing_ro = strip_emojis(_smart_pick_lang(pobj.get("ingredients"))).strip()
                nutr_ro = strip_emojis(_smart_pick_lang(pobj.get("nutritionalInfoString"))).strip()
                parts = []
                if desc_ro:
                    parts.append(desc_ro)
                if ing_ro and ing_ro.lower() not in (desc_ro or "").lower():
                    parts.append(f"Ingrediente: {ing_ro}")
                if nutr_ro:
                    nutr_one_line = re.sub(r"\s+", " ", nutr_ro)
                    parts.append(nutr_one_line[:220])
                full_desc = " ".join(parts).strip()[:1000] or None

                weight_text = str(pobj.get("mass") or "").strip()[:100] or None
                ptype = pobj.get("type") if isinstance(pobj.get("type"), dict) else {}
                extra_tags = list(src.get("defaultTags") or [])
                if ptype.get("fasting"):
                    extra_tags.extend(["de-post", "vegan", "vegetarian"])
                if ptype.get("vegetarian"):
                    extra_tags.append("vegetarian")
                if str(pobj.get("spicyLevel") or "").upper() not in ("", "NO_SPICY", "NONE"):
                    extra_tags.append("picant")

                photo_url = str(pobj.get("photoURL") or "").strip() or None
                hash_parts.append(f"{mname_raw}|{cname}|{pname}|{price_val}|{weight_text}")
                menu_items.append({
                    "name": pname[:NAME_MAX],
                    "section": cname[:SECTION_NAME_MAX],
                    "price": price_val,
                    "currency": "RON",
                    "weightText": weight_text,
                    "description": full_desc,
                    "imageUrl": photo_url,
                    "tags": detect_dietary_tags(pname, full_desc or "", extra_tags),
                    "allergens": detect_allergens(f"{pname} {full_desc or ''}"),
                })

        if menu_items:
            m_slug = slugify(mname_raw) or "meniu"
            m_key = f"{rk}-{m_slug}"[:MENU_KEY_MAX].rstrip("-")
            if m_key in seen_menu_keys:
                continue
            seen_menu_keys.add(m_key)
            # Pretty menu title
            pretty_title = mname_raw.title() if mname_raw.isupper() else mname_raw
            out_menus.append({
                "menuKey": m_key,
                "menuName": pretty_title,
                "sourceUrl": src.get("sourcePageUrl") or f"https://www.smart-menu.ro/{slug}",
                "items": menu_items,
            })
            total_items += len(menu_items)

    return sha256_text("\n".join(hash_parts)), out_menus, {
        "adapter": "smart_menu",
        "menus": len(out_menus),
        "keptItems": total_items,
    }


def _parse_jsonld_menu_blocks(html_text: str) -> List[Dict[str, Any]]:
    blocks = re.findall(r'<script[^>]*type=["\']application/ld\+json["\'][^>]*>(.*?)</script>', html_text, re.I | re.S)
    sections: List[Dict[str, Any]] = []
    for raw in blocks:
        raw = raw.strip()
        if not raw:
            continue
        try:
            data = json.loads(raw)
        except json.JSONDecodeError:
            continue
        nodes = data if isinstance(data, list) else [data]
        for node in nodes:
            if not isinstance(node, dict):
                continue
            if isinstance(node.get("hasMenuSection"), list):
                sections.extend(node["hasMenuSection"])
            hm = node.get("hasMenu")
            if isinstance(hm, dict) and isinstance(hm.get("hasMenuSection"), list):
                sections.extend(hm["hasMenuSection"])
            elif isinstance(hm, list):
                for m in hm:
                    if isinstance(m, dict) and isinstance(m.get("hasMenuSection"), list):
                        sections.extend(m["hasMenuSection"])
    return [s for s in sections if isinstance(s, dict)]


def extract_jsonld_menu(src: Dict[str, Any]) -> Tuple[str, List[Dict[str, Any]], Dict[str, Any]]:
    url = src["url"]
    rk = src["restaurantKey"]
    code, raw = curl_get(url, timeout=30)
    if code != 200:
        raise RuntimeError(f"jsonld_menu HTTP {code} for {url}")
    html_text = raw.decode("utf-8", errors="replace")
    sections = _parse_jsonld_menu_blocks(html_text)
    if not sections:
        raise RuntimeError(f"No schema.org Menu sections found at {url}")

    excluded = {norm_ascii(c) for c in (src.get("excludeSections") or [])}
    aliases = src.get("sectionAliases") or {}
    default_tags = list(src.get("defaultTags") or [])

    items: List[Dict[str, Any]] = []
    seen_names: Set[str] = set()
    hash_parts: List[str] = []

    for sec in sections:
        sec_raw = strip_emojis(str(sec.get("name") or "")).strip()
        if not sec_raw:
            continue
        if excluded and norm_ascii(sec_raw) in excluded:
            continue
        sec_name = normalize_section_name(sec_raw, "Meniu", aliases)
        for mi in (sec.get("hasMenuItem") or []):
            if not isinstance(mi, dict):
                continue
            name = normalize_item_name(str(mi.get("name") or ""))
            if not name or len(name) < 2:
                continue
            key = norm_ascii(name)
            if key in seen_names:
                continue
            seen_names.add(key)

            offers = mi.get("offers")
            if isinstance(offers, list):
                offers = offers[0] if offers else {}
            if not isinstance(offers, dict):
                offers = {}
            raw_price = offers.get("price")
            price_val: Optional[float] = None
            if raw_price is not None and str(raw_price).strip():
                try:
                    p = float(str(raw_price).replace(",", ".").strip())
                    if 1.0 <= p <= 5000.0:
                        price_val = round(p, 2)
                except ValueError:
                    price_val = None
            currency = str(offers.get("priceCurrency") or "RON").upper()[:3]

            desc_raw = strip_emojis(str(mi.get("description") or "")).strip()
            desc = re.sub(r"\s+", " ", desc_raw)[:1000] or None
            weight_text = None
            m_w = re.search(r"\b\d+(?:[.,]\d+)?\s*(?:g|gr|kg|ml|l|buc)\b", f"{name} {desc or ''}", re.I)
            if m_w:
                weight_text = m_w.group(0).strip()[:100]

            hash_parts.append(f"{sec_name}|{name}|{price_val}|{currency}")
            items.append({
                "name": name,
                "section": sec_name[:SECTION_NAME_MAX],
                "price": price_val,
                "currency": currency,
                "weightText": weight_text,
                "description": desc,
                "tags": detect_dietary_tags(name, desc or "", default_tags),
                "allergens": detect_allergens(f"{name} {desc or ''}"),
            })

    sec_order = [norm_ascii(s) for s in (src.get("sectionOrder") or [])]
    if sec_order:
        def _srank(x: Dict[str, Any]) -> int:
            sn = norm_ascii(x.get("section") or "")
            return sec_order.index(sn) if sn in sec_order else len(sec_order)
        items.sort(key=_srank)

    menu_key = src.get("menuKey") or f"{rk}-meniu-permanent"
    menu_name = src.get("menuName") or "Meniu Permanent"
    menus = [{
        "menuKey": menu_key,
        "menuName": menu_name,
        "sourceUrl": src.get("sourcePageUrl") or url,
        "items": items,
    }]
    return sha256_text("\n".join(hash_parts)), menus, {
        "adapter": "jsonld_menu",
        "sections": len(sections),
        "keptItems": len(items),
    }


def _discover_dflip_pdf(discovery_url: str) -> str:
    code, raw = curl_get(discovery_url, timeout=25)
    if code != 200:
        raise RuntimeError(f"dflip discovery HTTP {code} for {discovery_url}")
    html_text = raw.decode("utf-8", errors="replace")
    # dFlip embeds `"source":"https:\/\/...\/file.pdf"`
    m = re.search(r'"source"\s*:\s*"([^"]+\.pdf)"', html_text, re.I)
    if not m:
        m = re.search(r'(https?://[^\s"\'<>]+\.pdf)', html_text, re.I)
    if not m:
        raise RuntimeError(f"No PDF URL found on dflip page {discovery_url}")
    return m.group(1).replace("\\/", "/")


def _extract_chunks_with_minimax(
    chunks: List[Tuple[str, str]],
    src: Dict[str, Any],
    api_key: str,
    api_url: str,
    model: str,
    min_interval_s: float,
    workers: int = 3,
) -> Tuple[List[Dict[str, Any]], Dict[str, Any]]:
    rk_name = src["restaurantName"]
    default_tags = src.get("defaultTags") or []
    all_kept: List[Tuple[int, List[Dict[str, Any]]]] = []
    agg_stats = {
        "chunksTotal": len(chunks),
        "chunksProcessed": 0,
        "rawItems": 0,
        "keptItems": 0,
        "rejectedUngroundedName": 0,
        "rejectedUngroundedPrice": 0,
        "priceVerified": 0,
        "totalTokens": 0,
        "errors": 0,
    }

    def _run_one(idx: int, label: str, text: str) -> Tuple[int, List[Dict[str, Any]], Dict[str, int], Dict[str, int]]:
        parsed, usage = call_minimax(
            api_key=api_key,
            api_url=api_url,
            model=model,
            min_interval_s=min_interval_s,
            restaurant_name=rk_name,
            chunk_label=label,
            chunk_text=text,
        )
        raw_items = parsed.get("items") or []
        sec_hint = str(parsed.get("sectionHint") or "Meniu").strip() or "Meniu"
        kept, vstats = validate_ai_chunk_items(
            raw_items, text, default_section=sec_hint, require_price=bool(src.get("requirePrice", False))
        )
        aliases = src.get("sectionAliases") or {}
        for it in kept:
            it["section"] = normalize_section_name(it["section"], sec_hint, aliases)
            it["tags"] = detect_dietary_tags(it["name"], it.get("description") or "", list(default_tags) + list(it.get("tags") or []))
        return idx, kept, vstats, usage

    t0 = time.monotonic()
    with ThreadPoolExecutor(max_workers=max(1, min(workers, len(chunks) or 1))) as ex:
        futs = {ex.submit(_run_one, i, lbl, txt): (i, lbl) for i, (lbl, txt) in enumerate(chunks)}
        for fut in as_completed(futs):
            i, lbl = futs[fut]
            try:
                idx, kept, vstats, usage = fut.result()
                all_kept.append((idx, kept))
                agg_stats["chunksProcessed"] += 1
                agg_stats["rawItems"] += vstats["raw"]
                agg_stats["keptItems"] += vstats["kept"]
                agg_stats["rejectedUngroundedName"] += vstats["rejected_ungrounded_name"]
                agg_stats["rejectedUngroundedPrice"] += vstats["rejected_ungrounded_price"]
                agg_stats["priceVerified"] += vstats["price_verified"]
                agg_stats["totalTokens"] += usage["total_tokens"]
                print(
                    f"    [MiniMax] {lbl}: kept={vstats['kept']}/{vstats['raw']} "
                    f"(rej_name={vstats['rejected_ungrounded_name']}, rej_price={vstats['rejected_ungrounded_price']}, "
                    f"tok={usage['total_tokens']})",
                    flush=True,
                )
            except Exception as exc:
                agg_stats["errors"] += 1
                print(f"    [MiniMax ERROR] {lbl}: {exc}", file=sys.stderr, flush=True)

    # Restore original page order and deduplicate by normalized (name, price)
    all_kept.sort(key=lambda x: x[0])
    deduped: List[Dict[str, Any]] = []
    seen_norm: Set[str] = set()
    for _, items in all_kept:
        for it in items:
            key = norm_ascii(it["name"])
            if key in seen_norm:
                continue
            seen_norm.add(key)
            deduped.append(it)

    sec_order = [norm_ascii(s) for s in (src.get("sectionOrder") or [])]
    if sec_order:
        def _srank(x: Dict[str, Any]) -> int:
            sn = norm_ascii(x.get("section") or "")
            return sec_order.index(sn) if sn in sec_order else len(sec_order)
        deduped.sort(key=_srank)

    agg_stats["dedupedItems"] = len(deduped)
    agg_stats["elapsedSeconds"] = round(time.monotonic() - t0, 1)
    return deduped, agg_stats


def prepare_pdf_source(src: Dict[str, Any]) -> Tuple[str, str, List[Tuple[str, str]]]:
    pdf_url = src["url"] if src["adapter"] == "pdf_ai" else _discover_dflip_pdf(src["discoveryUrl"])
    code, pdf_bytes = curl_get(pdf_url, timeout=45)
    if code != 200 or not pdf_bytes.startswith(b"%PDF"):
        raise RuntimeError(f"PDF download failed ({code}, {len(pdf_bytes)}B) for {pdf_url}")

    with tempfile.NamedTemporaryFile(suffix=".pdf", delete=False) as tf:
        tf.write(pdf_bytes)
        pdf_path = tf.name
    try:
        r = subprocess.run(["pdftotext", "-layout", pdf_path, "-"], capture_output=True, text=True, check=True)
    finally:
        try:
            os.unlink(pdf_path)
        except OSError:
            pass

    raw_pdf_text = (r.stdout
                    .replace("\ufb00", "ff")
                    .replace("\ufb01", "fi")
                    .replace("\ufb02", "fl")
                    .replace("\ufb03", "ffi")
                    .replace("\ufb04", "ffl"))
    pages = raw_pdf_text.split("\x0c")
    max_pages = src.get("maxPages")
    if isinstance(max_pages, int) and max_pages > 0:
        pages = pages[:max_pages]
    content_hash = sha256_text("\x0c".join(pages))
    min_prices = int(src.get("minPricesPerPage", 2))
    if src.get("allowBarePrices"):
        price_pat = re.compile(r"(?:\b\d{1,3}(?:[.,]\d{1,2})?\s*(?:lei|ron)\b|\s[1-9]\d{1,2}(?:[.,]\d{1,2})?\s*$)", re.I | re.M)
    else:
        price_pat = re.compile(r"\b\d{1,3}(?:[.,]\d{1,2})?\s*(?:lei|ron)\b", re.I)

    selected_pages: List[Tuple[str, str]] = []
    max_lines = int(src.get("maxLinesPerChunk", 75))
    max_chars = int(src.get("maxCharsPerChunk", 12000))
    start_after_pat = src.get("startAfterPattern")
    start_after_re = re.compile(start_after_pat, re.I) if start_after_pat else None
    for idx, page_txt in enumerate(pages, start=1):
        if start_after_re:
            m_start = start_after_re.search(page_txt)
            if m_start:
                page_txt = page_txt[m_start.start():]
        cleaned_lines = [l.rstrip() for l in page_txt.splitlines() if l.strip()]
        if not cleaned_lines:
            continue
        joined = "\n".join(cleaned_lines)
        if len(price_pat.findall(joined)) < min_prices:
            continue
        if len(cleaned_lines) > max_lines or len(joined) > max_chars:
            part = 1
            buf: List[str] = []
            buf_chars = 0
            for ln in cleaned_lines:
                if buf and (len(buf) >= max_lines or buf_chars + len(ln) + 1 > max_chars):
                    selected_pages.append((f"Pagina {idx} (part {part})/{len(pages)}", "\n".join(buf)))
                    buf = []
                    buf_chars = 0
                    part += 1
                buf.append(ln)
                buf_chars += len(ln) + 1
            if buf:
                selected_pages.append((f"Pagina {idx} (part {part})/{len(pages)}", "\n".join(buf)))
        else:
            selected_pages.append((f"Pagina {idx}/{len(pages)}", joined[:max_chars]))

    return content_hash, pdf_url, selected_pages


def prepare_image_gallery_ocr_source(src: Dict[str, Any]) -> Tuple[str, str, List[Tuple[str, str]]]:
    disc_url = src["discoveryUrl"]
    code, raw = curl_get(disc_url, timeout=25)
    if code != 200:
        raise RuntimeError(f"Gallery HTTP {code} for {disc_url}")
    html_text = raw.decode("utf-8", errors="replace")
    pat = re.compile(src["imagePattern"], re.I)
    rel_urls = sorted(
        set(pat.findall(html_text)),
        key=lambda u: [int(x) if x.isdigit() else x for x in re.split(r"(\d+)", u)],
    )
    if not rel_urls:
        raise RuntimeError(f"No menu images matched {src['imagePattern']} on {disc_url}")

    abs_urls = [urllib.parse.urljoin(disc_url, u) for u in rel_urls]
    ocr_bin = ensure_vision_ocr_binary()

    with tempfile.TemporaryDirectory(prefix="foodfinder-ocr-") as td:
        img_paths: List[Path] = []
        for idx, u in enumerate(abs_urls, start=1):
            c, data = curl_get(u, timeout=25)
            if c == 200 and len(data) > 2000:
                ext = Path(urllib.parse.urlparse(u).path).suffix or ".jpg"
                p = Path(td) / f"page_{idx:02d}{ext}"
                p.write_bytes(data)
                img_paths.append(p)
        if not img_paths:
            raise RuntimeError(f"Failed to download any menu images from {disc_url}")

        res = subprocess.run(
            [str(ocr_bin)] + [str(p) for p in img_paths],
            capture_output=True, text=True, check=True,
        )

    raw_ocr = res.stdout
    content_hash = sha256_text(raw_ocr)
    # Split back into per-page texts
    page_blocks = re.split(r"(?m)^=== PAGE: ([^\n]+) ===$", raw_ocr)
    pages: List[Tuple[str, str]] = []
    for i in range(1, len(page_blocks), 2):
        pname = page_blocks[i].strip()
        ptext = page_blocks[i + 1].strip() if i + 1 < len(page_blocks) else ""
        # Skip cover/empty pages with no digits/prices
        if len(re.findall(r"\b\d{1,3}\b", ptext)) < 2 or len(ptext) < 40:
            continue
        pages.append((pname, ptext))

    # Group pagesPerChunk pages per MiniMax call for efficiency
    per_chunk = max(1, int(src.get("pagesPerChunk", 2)))
    chunks: List[Tuple[str, str]] = []
    for i in range(0, len(pages), per_chunk):
        grp = pages[i : i + per_chunk]
        lbl = " + ".join(p[0] for p in grp)
        txt = "\n\n".join(f"--- {p[0]} ---\n{p[1]}" for p in grp)
        chunks.append((lbl, txt[:14000]))

    return content_hash, disc_url, chunks


def prepare_html_ai_source(src: Dict[str, Any]) -> Tuple[str, str, List[Tuple[str, str]]]:
    urls = src.get("urls") or [src["url"]]
    combined: List[Tuple[str, str]] = []
    for u in urls:
        code, raw = curl_get(u, timeout=25)
        if code != 200:
            raise RuntimeError(f"HTML HTTP {code} for {u}")
        txt = clean_html_text(raw.decode("utf-8", errors="replace"))
        if txt:
            combined.append((u, txt))
    full_text = "\n\n".join(t for _, t in combined)
    content_hash = sha256_text(full_text)

    max_chars = int(src.get("maxCharsPerChunk", 6500))
    chunks: List[Tuple[str, str]] = []
    for u, txt in combined:
        lines = txt.splitlines()
        buf: List[str] = []
        size = 0
        part = 1
        for ln in lines:
            if size + len(ln) + 1 > max_chars and buf:
                chunks.append((f"{u} (part {part})", "\n".join(buf)))
                buf = []
                size = 0
                part += 1
            buf.append(ln)
            size += len(ln) + 1
        if buf:
            chunks.append((f"{u} (part {part})", "\n".join(buf)))
    return content_hash, urls[0], chunks


# ------------------------------------------------------------------ Live Diff against food-api


def fetch_live_permanent_items(api_base: str, restaurant_key: str) -> Dict[str, Dict[str, Any]]:
    code, raw = curl_get(f"{api_base.rstrip('/')}/api/restaurants/{restaurant_key}", timeout=20)
    if code != 200:
        return {}
    detail = json.loads(raw.decode("utf-8"))
    live: Dict[str, Dict[str, Any]] = {}
    for m in (detail.get("menus") or []):
        mtype = str(m.get("menuType") or "PERMANENT").upper()
        if mtype in ("DAILY", "WEEKLY") or m.get("validFrom") or m.get("validTo"):
            continue
        for sec in (m.get("sections") or []):
            for it in (sec.get("items") or []):
                nm = str(it.get("name") or "").strip()
                if nm:
                    live[norm_ascii(nm)] = {
                        "name": nm,
                        "price": float(it["price"]) if it.get("price") is not None else None,
                        "section": sec.get("name") or "",
                    }
    return live


def compute_menu_diff(
    live_items: Dict[str, Dict[str, Any]],
    new_menus: List[Dict[str, Any]],
) -> Dict[str, Any]:
    new_map: Dict[str, Dict[str, Any]] = {}
    for m in new_menus:
        for it in m.get("items", []):
            k = norm_ascii(it["name"])
            if k not in new_map:
                new_map[k] = it

    added = [v for k, v in new_map.items() if k not in live_items]
    removed = [v for k, v in live_items.items() if k not in new_map]
    price_changed = []
    unchanged = 0
    for k, nv in new_map.items():
        if k in live_items:
            old_p = live_items[k].get("price")
            new_p = nv.get("price")
            if old_p is not None and new_p is not None and abs(old_p - new_p) >= 0.01:
                price_changed.append({
                    "name": nv["name"],
                    "oldPrice": old_p,
                    "newPrice": new_p,
                    "delta": round(new_p - old_p, 2),
                })
            else:
                unchanged += 1

    return {
        "liveCount": len(live_items),
        "extractedCount": len(new_map),
        "addedCount": len(added),
        "removedCount": len(removed),
        "priceChangedCount": len(price_changed),
        "unchangedCount": unchanged,
        "addedSample": [f"{x['name']} ({x['price']} RON)" for x in added[:8]],
        "removedSample": [f"{x['name']} ({x['price']} RON)" for x in removed[:8]],
        "priceChanges": price_changed[:20],
    }


# ------------------------------------------------------------------ CSV Generation & Safe Admin Import


def build_csv_bundle(
    restaurant_key: str,
    menus: List[Dict[str, Any]],
    out_dir: Path,
    restaurant_meta: Optional[Dict[str, Any]] = None,
) -> Dict[str, Path]:
    out_dir.mkdir(parents=True, exist_ok=True)
    menu_rows: List[Dict[str, str]] = []
    product_rows: List[Dict[str, str]] = []
    menu_item_rows: List[Dict[str, str]] = []

    seen_product_keys: Dict[str, int] = {}
    name_to_pk: Dict[str, str] = {}
    emitted_pks: Set[str] = set()
    seen_pairs: Set[Tuple[str, str]] = set()

    def alloc_pk(name: str) -> str:
        nm = norm_ascii(name)
        if nm in name_to_pk:
            return name_to_pk[nm]
        base_slug = slugify(name) or "produs"
        max_len = PRODUCT_KEY_MAX - len(restaurant_key) - 1
        base_pk = f"{restaurant_key}-{base_slug[:max_len]}".rstrip("-")
        cnt = seen_product_keys.get(base_pk, 0)
        seen_product_keys[base_pk] = cnt + 1
        if cnt == 0:
            pk = base_pk
        else:
            suf = f"-{cnt + 1}"
            pk = (base_pk[: PRODUCT_KEY_MAX - len(suf)] + suf).rstrip("-")
        name_to_pk[nm] = pk
        return pk

    for menu in menus:
        mk = slugify(menu["menuKey"])[:MENU_KEY_MAX].rstrip("-")
        mname = str(menu["menuName"]).strip()[:NAME_MAX]
        src_url = str(menu.get("sourceUrl") or "")[:250]
        menu_rows.append({
            "menu_key": mk,
            "restaurant_key": restaurant_key,
            "name": mname,
            "menu_type": "PERMANENT",
            "status": "PUBLISHED",
            "source_url": src_url,
            "valid_from": "",
            "valid_to": "",
        })
        sort_order = 10
        for it in menu.get("items", []):
            name = str(it.get("name") or "").strip()[:NAME_MAX]
            if not name:
                continue
            pk = alloc_pk(name)
            section = str(it.get("section") or mname).strip()[:SECTION_NAME_MAX]
            if (mk, pk) in seen_pairs:
                continue
            seen_pairs.add((mk, pk))

            # Emit product row once per unique product_key
            if pk not in emitted_pks:
                emitted_pks.add(pk)
                weight_text = str(it.get("weightText") or "").strip()[:100]
                weight_grams = parse_weight_grams(weight_text)
                tags_list = list(it.get("tags") or [])
                sec_slug = slugify(section)
                if sec_slug and sec_slug not in tags_list:
                    tags_list.append(sec_slug)
                product_rows.append({
                    "product_key": pk,
                    "restaurant_key": restaurant_key,
                    "name": name,
                    "description": str(it.get("description") or "").strip()[:1000],
                    "weight_text": weight_text,
                    "weight_grams": str(weight_grams) if weight_grams is not None else "",
                    "category": section[:CATEGORY_MAX],
                    "tags": ",".join(tags_list)[:TAGS_MAX],
                    "status": "ACTIVE",
                })

            price = it.get("price")
            if price is not None and float(price) <= 0:
                price = None
            menu_item_rows.append({
                "menu_key": mk,
                "product_key": pk,
                "section_name": section,
                "price": f"{float(price):.2f}" if price is not None else "",
                "currency": str(it.get("currency") or "RON").upper()[:3],
                "available": "true",
                "sort_order": str(sort_order),
                "spice_level": "",
                "source_url": src_url,
            })
            sort_order += 10

    def _write(fname: str, headers: List[str], rows: List[Dict[str, str]]) -> Path:
        p = out_dir / fname
        with p.open("w", encoding="utf-8", newline="") as f:
            w = csv.DictWriter(f, fieldnames=headers, extrasaction="ignore")
            w.writeheader()
            for r in rows:
                w.writerow(r)
        return p

    out_paths: Dict[str, Path] = {}
    if restaurant_meta:
        r_row = {
            "restaurant_key": restaurant_key,
            "name": str(restaurant_meta.get("name") or "").strip()[:NAME_MAX],
            "website_url": str(restaurant_meta.get("websiteUrl") or "").strip()[:250],
            "address_line": str(restaurant_meta.get("addressLine") or "").strip()[:250],
            "city": str(restaurant_meta.get("city") or "Cluj-Napoca").strip()[:100],
            "latitude": "" if restaurant_meta.get("latitude") is None else str(restaurant_meta["latitude"]),
            "longitude": "" if restaurant_meta.get("longitude") is None else str(restaurant_meta["longitude"]),
            "status": str(restaurant_meta.get("status") or "ACTIVE").upper(),
        }
        out_paths["restaurants"] = _write(
            "restaurants.csv",
            ["restaurant_key", "name", "website_url", "address_line", "city", "latitude", "longitude", "status"],
            [r_row],
        )
    out_paths["menus"] = _write("menus.csv", ["menu_key", "restaurant_key", "name", "menu_type", "status", "source_url", "valid_from", "valid_to"], menu_rows)
    out_paths["products"] = _write("products.csv", ["product_key", "restaurant_key", "name", "description", "weight_text", "weight_grams", "category", "tags", "status"], product_rows)
    out_paths["menu-items"] = _write("menu-items.csv", ["menu_key", "product_key", "section_name", "price", "currency", "available", "sort_order", "spice_level", "source_url"], menu_item_rows)
    return out_paths


def post_csv_file(
    api_base: str,
    slug: str,
    csv_path: Path,
    username: str,
    password: str,
    dry_run: bool,
) -> Tuple[int, Dict[str, Any]]:
    url = f"{api_base.rstrip('/')}/admin/api/csv/{slug}?dryRun={str(dry_run).lower()}&actor=ai_menu_sync.py"
    res = subprocess.run(
        [
            "curl", "-4", "-sS", "--max-time", "90",
            "-u", f"{username}:{password}",
            "-F", f"file=@{csv_path};type=text/csv",
            "-w", "\nHTTP_STATUS:%{http_code}",
            url,
        ],
        capture_output=True, text=True, check=False,
    )
    out = res.stdout
    status_str = out.rsplit("HTTP_STATUS:", 1)[-1].strip() if "HTTP_STATUS:" in out else "0"
    body = out.rsplit("HTTP_STATUS:", 1)[0].strip() if "HTTP_STATUS:" in out else out
    code = int(status_str) if status_str.isdigit() else 0
    try:
        parsed = json.loads(body)
    except json.JSONDecodeError:
        parsed = {"raw": body[:300]}
    return code, parsed


# ------------------------------------------------------------------ State & Orchestration


def load_state(path: Path) -> Dict[str, Any]:
    if path.is_file():
        try:
            return json.loads(path.read_text(encoding="utf-8"))
        except Exception:
            pass
    return {"sources": {}}


def save_state(path: Path, state: Dict[str, Any], touched_keys: Optional[Set[str]] = None) -> None:
    """Merge only touched source keys into current on-disk state so parallel runs never clobber each other."""
    path.parent.mkdir(parents=True, exist_ok=True)
    merged = load_state(path)
    merged_sources = merged.setdefault("sources", {})
    for k, v in (state.get("sources") or {}).items():
        if touched_keys is None or k in touched_keys:
            cur = dict(merged_sources.get(k) or {})
            cur.update(v)
            merged_sources[k] = cur
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(merged, ensure_ascii=False, indent=2), encoding="utf-8")
    tmp.replace(path)


def run_source(
    src: Dict[str, Any],
    args: argparse.Namespace,
    state: Dict[str, Any],
    api_key: str,
    api_url: str,
    model: str,
    min_interval_s: float,
    admin_user: str,
    admin_pass: str,
    out_root: Path,
) -> Dict[str, Any]:
    rk = src["restaurantKey"]
    adapter = src["adapter"]
    src_state = state.setdefault("sources", {}).setdefault(rk, {})
    prev_hash = src_state.get("contentHash")

    print(f"\n=== [{rk}] {src['restaurantName']} ({adapter}) ===", flush=True)

    # 1. Fetch + Hash (or load previously verified --from-json artifact!)
    menus: List[Dict[str, Any]] = []
    meta: Dict[str, Any] = {}
    cached_json = Path(args.from_dir) / rk / "extracted.json" if args.from_dir else None
    if cached_json and cached_json.is_file():
        saved = json.loads(cached_json.read_text(encoding="utf-8"))
        content_hash = saved["contentHash"]
        menus = saved["menus"]
        meta = dict(saved.get("meta") or {}, loadedFrom=str(cached_json))
        # Re-normalize section/item names, apply requirePrice & sectionOrder cleanly
        req_price = bool(src.get("requirePrice", False))
        aliases = src.get("sectionAliases") or {}
        sec_order = [norm_ascii(s) for s in (src.get("sectionOrder") or [])]
        for m in menus:
            cleaned_items = []
            for it in m.get("items", []):
                if req_price and it.get("price") is None:
                    continue
                it = dict(it)
                it["name"] = normalize_item_name(str(it.get("name") or ""))
                it["section"] = normalize_section_name(str(it.get("section") or m["menuName"]), m["menuName"], aliases)
                cleaned_items.append(it)
            if sec_order:
                def _srank(x: Dict[str, Any]) -> int:
                    sn = norm_ascii(x.get("section") or "")
                    return sec_order.index(sn) if sn in sec_order else len(sec_order)
                cleaned_items.sort(key=_srank)
            m["items"] = cleaned_items
    elif adapter == "woocommerce_store":
        content_hash, menus, meta = extract_woocommerce_store(src)
    elif adapter == "bruto_json":
        content_hash, menus, meta = extract_bruto_json(src)
    elif adapter == "smart_menu":
        content_hash, menus, meta = extract_smart_menu(src)
    elif adapter == "jsonld_menu":
        content_hash, menus, meta = extract_jsonld_menu(src)
    elif adapter in ("dflip_pdf_ai", "pdf_ai", "image_gallery_ocr_ai", "html_ai"):
        if adapter in ("dflip_pdf_ai", "pdf_ai"):
            content_hash, resolved_url, chunks = prepare_pdf_source(src)
        elif adapter == "image_gallery_ocr_ai":
            content_hash, resolved_url, chunks = prepare_image_gallery_ocr_source(src)
        else:
            content_hash, resolved_url, chunks = prepare_html_ai_source(src)

        changed = (content_hash != prev_hash)
        print(
            f"  source={resolved_url} | chunks={len(chunks)} | sha256={content_hash[:12]} "
            f"| changed={changed}",
            flush=True,
        )

        if args.check:
            return {"restaurantKey": rk, "changed": changed, "contentHash": content_hash, "chunks": len(chunks)}

        if not changed and not args.force:
            print("  SKIP (unchanged contentHash; pass --force to re-extract)", flush=True)
            return {"restaurantKey": rk, "skipped": True, "contentHash": content_hash}

        items, ai_stats = _extract_chunks_with_minimax(
            chunks=chunks,
            src=src,
            api_key=api_key,
            api_url=api_url,
            model=model,
            min_interval_s=min_interval_s,
            workers=args.workers,
        )
        menus = [{
            "menuKey": src["menuKey"],
            "menuName": src["menuName"],
            "sourceUrl": src.get("sourcePageUrl") or resolved_url,
            "items": items,
        }]
        meta = ai_stats
    else:
        raise ValueError(f"Unsupported adapter: {adapter}")

    changed = (content_hash != prev_hash)
    if args.check:
        total_items = sum(len(m.get("items", [])) for m in menus)
        print(f"  CHECK: changed={changed} sha256={content_hash[:12]} items={total_items}", flush=True)
        return {"restaurantKey": rk, "changed": changed, "contentHash": content_hash, "items": total_items}

    total_items = sum(len(m.get("items", [])) for m in menus)
    print(f"  extracted: {len(menus)} menu(s), {total_items} items | meta={meta}", flush=True)

    # 2. Compute diff against live food-api
    live_items = fetch_live_permanent_items(args.api_base, rk)
    diff = compute_menu_diff(live_items, menus)
    print(
        f"  DIFF vs live: live={diff['liveCount']} -> new={diff['extractedCount']} "
        f"(+{diff['addedCount']} added, -{diff['removedCount']} removed, "
        f"~{diff['priceChangedCount']} price changes, ={diff['unchangedCount']} unchanged)",
        flush=True,
    )
    if diff["priceChanges"]:
        for pc in diff["priceChanges"][:8]:
            print(f"    ~ {pc['name']}: {pc['oldPrice']} -> {pc['newPrice']} RON ({pc['delta']:+.2f})", flush=True)
    if diff["addedSample"]:
        print(f"    + sample: {', '.join(diff['addedSample'][:5])}", flush=True)

    # 3. Write audit artifacts (JSON + CSVs)
    rk_out = out_root / rk
    rk_out.mkdir(parents=True, exist_ok=True)
    (rk_out / "extracted.json").write_text(
        json.dumps({"restaurantKey": rk, "contentHash": content_hash, "meta": meta, "diff": diff, "menus": menus}, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    rest_meta = None
    if isinstance(src.get("restaurant"), dict):
        rest_meta = dict(src["restaurant"])
        rest_meta.setdefault("name", src["restaurantName"])
    csv_paths = build_csv_bundle(rk, menus, rk_out, restaurant_meta=rest_meta)

    # 4. Apply via food-api CSV importer (per-entity dryRun pre-check -> live commit in FK order)
    if args.apply:
        if not admin_user or not admin_pass:
            raise RuntimeError("FOODFINDER_ADMIN_USERNAME and FOODFINDER_ADMIN_PASSWORD required for --apply")
        if total_items == 0:
            raise RuntimeError(f"Refusing to apply 0 items for {rk}")
        slugs = (["restaurants"] if "restaurants" in csv_paths else []) + ["menus", "products", "menu-items"]
        for slug in slugs:
            c_dry, r_dry = post_csv_file(args.api_base, slug, csv_paths[slug], admin_user, admin_pass, dry_run=True)
            errs = r_dry.get("errors") or []
            if c_dry != 200 or errs:
                raise RuntimeError(f"Dry-run failed for {rk}/{slug} (HTTP {c_dry}): {errs[:3] or r_dry}")
            c_live, r_live = post_csv_file(args.api_base, slug, csv_paths[slug], admin_user, admin_pass, dry_run=False)
            errs = r_live.get("errors") or []
            if c_live != 200 or errs:
                raise RuntimeError(f"Apply failed for {rk}/{slug} (HTTP {c_live}): {errs[:3] or r_live}")
            print(
                f"  [APPLIED {slug}] total={r_live.get('totalRows')} inserted={r_live.get('inserted')} "
                f"updated={r_live.get('updated')} errors={r_live.get('errorCount')}",
                flush=True,
            )
        src_state.update({
            "contentHash": content_hash,
            "lastAppliedAt": dt.datetime.now(dt.timezone.utc).isoformat(),
            "lastItemCount": total_items,
            "lastModel": model if adapter.endswith("_ai") else adapter,
        })
    else:
        src_state.setdefault("lastCheckedAt", dt.datetime.now(dt.timezone.utc).isoformat())

    return {
        "restaurantKey": rk,
        "contentHash": content_hash,
        "items": total_items,
        "meta": meta,
        "diff": diff,
        "applied": bool(args.apply),
    }


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="FoodFinder AI Menu Sync & Change Detector (MiniMax-M2.7)")
    parser.add_argument("--sources-file", default=str(DEFAULT_SOURCES_FILE), help="Path to menu_sources.json")
    parser.add_argument("--sources", default="", help="Comma-separated restaurantKeys to process (default: all)")
    parser.add_argument("--state-file", default=str(DEFAULT_STATE_FILE), help="State JSON file for contentHash tracking")
    parser.add_argument("--api-base", default=os.environ.get("FOODFINDER_API_BASE", DEFAULT_API_BASE))
    parser.add_argument("--admin-env", default="", help="Optional dotenv file with FOODFINDER_ADMIN_*")
    parser.add_argument("--minimax-url", default="", help="Override MiniMax chat completions URL")
    parser.add_argument("--model", default="", help="Override MiniMax model (default: MiniMax-M2.7)")
    parser.add_argument("--workers", type=int, default=3, help="Parallel MiniMax chunk workers (default: 3)")
    parser.add_argument("--out-dir", default="", help="Directory for audit JSON/CSV output")
    parser.add_argument("--from-dir", default="", help="Reuse previously extracted <dir>/<restaurantKey>/extracted.json without re-calling MiniMax")
    parser.add_argument("--check", action="store_true", help="Only check contentHash changes (0 LLM tokens, 0 writes)")
    parser.add_argument("--dry-run", action="store_true", help="Extract, validate, and diff without writing to DB")
    parser.add_argument("--apply", action="store_true", help="Extract, validate, diff, and import into live food-api")
    parser.add_argument("--force", action="store_true", help="Re-extract even if contentHash matches previous run")
    args = parser.parse_args(argv)

    if not (args.check or args.dry_run or args.apply):
        args.dry_run = True

    cfg = json.loads(Path(args.sources_file).read_text(encoding="utf-8"))
    sources = cfg.get("sources") or []
    wanted = {s.strip() for s in args.sources.split(",") if s.strip()} if args.sources else None
    if wanted:
        sources = [s for s in sources if s["restaurantKey"] in wanted]
    if not sources:
        print("No matching sources found.", file=sys.stderr)
        return 2

    api_key, api_url, model, min_interval_s = resolve_minimax_config(args)
    admin_user, admin_pass = resolve_admin_creds(args)
    state_path = Path(args.state_file)
    state = load_state(state_path)
    out_root = Path(args.out_dir) if args.out_dir else Path(tempfile.mkdtemp(prefix="foodfinder-ai-sync-"))

    results = []
    failures = 0
    for src in sources:
        try:
            r = run_source(src, args, state, api_key, api_url, model, min_interval_s, admin_user, admin_pass, out_root)
            results.append(r)
        except Exception as exc:
            failures += 1
            print(f"  [ERROR] {src['restaurantKey']}: {exc}", file=sys.stderr, flush=True)

    touched_keys = {s["restaurantKey"] for s in sources}
    save_state(state_path, state, touched_keys=touched_keys)
    print(f"\n[ai_menu_sync] done: {len(results)} ok, {failures} failed | artifacts: {out_root}", flush=True)
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())

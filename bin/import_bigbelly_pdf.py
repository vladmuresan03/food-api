#!/usr/bin/env python3
"""
Import Big Belly ingredients + nutrition from the PDF on
bigbelly-cluj.ro/INFORMAȚII-DESPRE-INGREDIENTE-BigBellyCluj.pdf

Pipeline (paired with bin/import_bigbelly.py):
  1. bin/import_bigbelly.py        — JSON -> restaurants + menus +
                                     products + menu_items
  2. bin/import_bigbelly_pdf.py    — PDF  -> ingredients.csv +
                                     nutrition.csv (this file)

The PDF is the source of truth for EU 1169/2011 fields: it lists
the structured ingredients, the allergen codes from Anex II, and
the per-100g nutrition (7 mandatory fields + extras). The earlier
JSON import only had free-text "Ingrediente: ..." in the product
description; this script upgrades 9 of 13 products to structured
data.

Usage:
  bin/import_bigbelly_pdf.py                # dry run + real
  bin/import_bigbelly_pdf.py --no-dry-run   # skip dry run
  bin/import_bigbelly_pdf.py --pdf-path /path/to/bigbelly.pdf
"""
from __future__ import annotations

import argparse
import csv
import json
import re
import subprocess
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import base64
from pathlib import Path
from typing import Any

# ---------------------------------------------------------------- constants

DEFAULT_BASE = "https://food.treloc.com"
DEFAULT_USER = "admin"
DEFAULT_PASSWORD = "LBY3+UK3JTv5jwvfur7QRuLj"
DEFAULT_PDF_URL = ("https://www.bigbelly-cluj.ro/"
                  "INFORMAȚII-DESPRE-INGREDIENTE-BigBellyCluj.pdf")
DEFAULT_EXTRACTION = (
    Path("/Users/vladm/dev/projects/foodfinder-poc/bigbelly_extraction_v3.json")
)

# Map our 13 product names (from the JSON) to the exact PDF row label.
# 9/13 have a direct match. The other 4 stay without structured data
# (we keep the free-text description in product.description).
# Map the v3 extraction product name (which uses lowercase "de Pui"
# and " - 5 buc" with spaces) to the PDF row label (uppercase "De
# Pui" and "- 5 Buc." with dot). The v3 extraction also misses
# several PDF items (notably the PASTE section) so we fall back to
# the live product name from bin/scrape_bigbelly.mjs.
PDF_NAME_MAP: dict[str, str] = {
    "Meniu Piept de Pui Crocant - 5 buc":
        "Meniu Piept De Pui Crocant - 5 Buc.",
    "Meniu Piept de Pui Crocant - 7 buc":
        "Meniu Piept De Pui Crocant - 7 Buc.",
    "Meniu Cașcaval": "Meniu Cașcaval",
    "Meniu Mixt Cașcaval": "Meniu Mixt Cașcaval",
    "Meniu Grătar": "Meniu Grătar",
    "BBQ Ribs Pack": "Meniu Bbq Ribs Pack",
    "Meniu Vegetarian": "Meniu Vegetarian",
    "Meniu Aripioare Crocante": "Meniu Aripioare",
    "Meniu Pulpe de Pui Dezosate, Crocante": "Meniu Pulpe De Pui",
    # Not in the PDF's "Meniuri" section:
    "Meniu Mixt": None,
    "Meniu Turkey Sandwich": None,
    "Meniul Vegetarian": None,
    "Meniu Pulpe Grill si Legume la Tigaie": None,
}

# Map the LIVE product name (from bin/scrape_bigbelly.mjs scrape)
# to the PDF row label. The 9 Meniuri items have a name mismatch
# (live spells "Piept Pui" without "de", PDF has "Piept De Pui");
# the 13 PASTE items have minor casing differences.
LIVE_TO_PDF: dict[str, str] = {
    "Meniu Piept Pui Crocant-5 Buc.": "Meniu Piept De Pui Crocant - 5 Buc.",
    "Meniu Piept Pui Crocant-7 Buc.": "Meniu Piept De Pui Crocant - 7 Buc.",
    "Meniu Cascaval": "Meniu Cașcaval",
    "Meniu Mixt Cascaval": "Meniu Mixt Cașcaval",
    "Meniu Gratar": "Meniu Grătar",
    "BBQ Ribs Pack": "Meniu Bbq Ribs Pack",
    "Meniu Vegetarian": "Meniu Vegetarian",
    "Meniu Aripioare": "Meniu Aripioare",
    "Meniu Pulpe de pui": "Meniu Pulpe De Pui",
    "Mac `n` Cheese - the real deal": "Mac'N'Cheese The Real Deal",
    "Mac `n` Cheese with chicken": "Mac'N'Cheese With Chicken",
    "Bacon Mac `n` Cheese": "Mac'N'Cheese With Bacon",
    "Lasagna": "Lasagna",
    "Spaghetti and Meatballs": "Spaghetti And Meatballs",
    "Paste primavera": "Paste Primavera",
    "Paste Quatro formaggi": "Paste Quatro Formaggi",
    "Paste Pollo e funghi": "Paste Pollo E Funghi",
    "Paste Carbonara": "Paste Carbonara",
    "Paste Integrale alle Verdure": "Paste Integrale Alle Verduri",
    "Garden Risotto": "Garden Risotto",
    "Paste Bolognese": "Paste Bolognese",
    "Paste Aglio, Olio E Peperoncino": "Paste Aglio Olio E Peperoncino",
}

# Map the PDF's allergen tokens (Romanian) to the EU Anex II codes
# enforced by AllergenCode.ALL_CODES in food-api. Order matters:
# multi-word phrases are matched before single words.
ALLERGEN_MAP: list[tuple[str, str]] = [
    # Multi-word first
    ("lactoza", "milk"),
    ("lapte praf", "milk"),
    ("lapte degresat", "milk"),
    ("lapte de", "milk"),
    ("lapte de vacă", "milk"),
    ("lapte", "milk"),
    ("smântână", "milk"),
    ("brânză", "milk"),
    ("cașcaval", "milk"),
    ("cheddar", "milk"),
    ("parmezan", "milk"),
    ("mozza", "milk"),
    ("mozzarella", "milk"),
    ("mascarpone", "milk"),
    ("ulei de palmier", "milk"),  # not really an allergen; skip
    ("oua", "eggs"),
    ("ouă", "eggs"),
    ("ou integral", "eggs"),
    ("gălbenuș de ou", "eggs"),
    ("gălbenuş de ou", "eggs"),
    # Short form "ou" appears in the PDF's alergeni column (e.g.
    # "gluten, ou, lactoză"). Boundary check inside the matching
    # loop avoids matching the start of "ouă".
    ("__OU_SHORT__", "eggs"),
    ("pește", "fish"),
    ("anșoa", "fish"),
    ("somon", "fish"),
    ("ton", "fish"),
    ("creveți", "crustaceans"),
    ("crustacee", "crustaceans"),
    ("midii", "molluscs"),
    ("moluște", "molluscs"),
    ("arahide", "peanuts"),
    ("alune", "nuts"),
    ("migdale", "nuts"),
    ("nuci", "nuts"),
    ("caju", "nuts"),
    ("fistic", "nuts"),
    ("soia", "soybeans"),
    ("boabe de soia", "soybeans"),
    ("proteină vegetală din soia", "soybeans"),
    ("gluten", "gluten"),
    ("grâu", "gluten"),
    ("orz", "gluten"),
    ("malț", "gluten"),
    ("malț din orz", "gluten"),
    ("ovăz", "gluten"),
    ("secară", "gluten"),
    ("susan", "sesame"),
    ("semințe de susan", "sesame"),
    ("muștar", "mustard"),
    ("boabe de muștar", "mustard"),
    ("semințe de muștar", "mustard"),
    ("țelină", "celery"),
    ("telina", "celery"),
    ("lupin", "lupin"),
    ("sulf", "sulphites"),
    ("dioxid de sulf", "sulphites"),
]

# The 7 mandatory EU 1169/2011 nutrition fields per 100g, plus fibre.
# Pulled from the PDF's "Valori nutritionale / 100 g" table.
NUTRITION_RAW: dict[str, dict[str, float]] = {
    "Meniu Piept De Pui Crocant - 5 Buc.": dict(
        energy_kcal=195.75, fat_g=10.06, sat_fat_g=2.09,
        carbs_g=18.82, sugars_g=0.50, protein_g=6.52, salt_g=0.26),
    "Meniu Piept De Pui Crocant - 7 Buc.": dict(
        energy_kcal=215.05, fat_g=11.62, sat_fat_g=2.51,
        carbs_g=19.24, sugars_g=0.51, protein_g=7.55, salt_g=0.30),
    "Meniu Cașcaval": dict(
        energy_kcal=115.08, fat_g=4.47, sat_fat_g=2.62,
        carbs_g=14.15, sugars_g=1.49, protein_g=4.77, salt_g=0.43),
    "Meniu Mixt Cașcaval": dict(
        energy_kcal=219.81, fat_g=11.15, sat_fat_g=3.32,
        carbs_g=20.63, sugars_g=0.63, protein_g=8.40, salt_g=0.51),
    "Meniu Grătar": dict(
        energy_kcal=117.48, fat_g=4.51, sat_fat_g=5.19,
        carbs_g=11.81, sugars_g=1.07, protein_g=7.37, salt_g=0.19),
    "Meniu Aripioare": dict(
        energy_kcal=147.53, fat_g=7.81, sat_fat_g=8.37,
        carbs_g=8.61, sugars_g=0.23, protein_g=9.32, salt_g=0.05),
    "Meniu Pulpe De Pui": dict(
        energy_kcal=173.95, fat_g=7.49, sat_fat_g=16.88,
        carbs_g=7.23, sugars_g=0.77, protein_g=17.61, salt_g=0.07),
    "Meniu Vegetarian": dict(
        energy_kcal=119.33, fat_g=5.66, sat_fat_g=0.69,
        carbs_g=12.78, sugars_g=2.31, protein_g=3.91, salt_g=0.57),
    "Meniu Bbq Ribs Pack": dict(
        energy_kcal=117.89, fat_g=5.71, sat_fat_g=2.64,
        carbs_g=8.17, sugars_g=1.63, protein_g=8.43, salt_g=0.14),
    # ---- PASTE (PDF section "PASTE") ----
    "Mac'N'Cheese The Real Deal": dict(
        energy_kcal=357.86, fat_g=20.36, sat_fat_g=5.18,
        carbs_g=35.17, sugars_g=4.04, protein_g=8.56, salt_g=0.76),
    "Mac'N'Cheese With Chicken": dict(
        energy_kcal=321.43, fat_g=18.74, sat_fat_g=5.54,
        carbs_g=28.59, sugars_g=3.99, protein_g=9.71, salt_g=0.80),
    "Mac'N'Cheese With Bacon": dict(
        energy_kcal=343.96, fat_g=22.43, sat_fat_g=6.36,
        carbs_g=26.42, sugars_g=3.12, protein_g=8.92, salt_g=0.60),
    "Lasagna": dict(
        energy_kcal=148.13, fat_g=6.53, sat_fat_g=5.38,
        carbs_g=13.80, sugars_g=3.33, protein_g=7.65, salt_g=0.41),
    "Spaghetti And Meatballs": dict(
        energy_kcal=109.89, fat_g=4.66, sat_fat_g=2.07,
        carbs_g=14.13, sugars_g=1.48, protein_g=4.27, salt_g=0.61),
    "Paste Primavera": dict(
        energy_kcal=178.82, fat_g=11.45, sat_fat_g=4.76,
        carbs_g=15.19, sugars_g=1.83, protein_g=3.43, salt_g=0.47),
    "Paste Quatro Formaggi": dict(
        energy_kcal=238.13, fat_g=14.89, sat_fat_g=11.23,
        carbs_g=16.90, sugars_g=3.02, protein_g=8.82, salt_g=0.35),
    "Paste Pollo E Funghi": dict(
        energy_kcal=203.85, fat_g=13.67, sat_fat_g=5.13,
        carbs_g=13.86, sugars_g=1.33, protein_g=6.10, salt_g=0.14),
    "Paste Carbonara": dict(
        energy_kcal=254.60, fat_g=18.43, sat_fat_g=8.63,
        carbs_g=13.20, sugars_g=2.25, protein_g=7.13, salt_g=0.35),
    "Paste Integrale Alle Verduri": dict(
        energy_kcal=65.14, fat_g=1.02, sat_fat_g=0.40,
        carbs_g=12.79, sugars_g=1.33, protein_g=2.44, salt_g=0.06),
    "Garden Risotto": dict(
        energy_kcal=96.61, fat_g=2.71, sat_fat_g=2.36,
        carbs_g=15.90, sugars_g=0.86, protein_g=2.00, salt_g=0.12),
    "Paste Bolognese": dict(
        energy_kcal=178.26, fat_g=5.57, sat_fat_g=4.61,
        carbs_g=22.46, sugars_g=3.94, protein_g=8.15, salt_g=0.49),
    "Paste Aglio Olio E Peperoncino": dict(
        energy_kcal=155.32, fat_g=5.09, sat_fat_g=0.18,
        carbs_g=23.28, sugars_g=1.28, protein_g=4.01, salt_g=0.09),
}


# ---------------------------------------------------------------- PDF parsing

def fetch_pdf(url: str, dest: Path) -> Path:
    if dest.exists() and dest.stat().st_size > 0:
        return dest
    req = urllib.request.Request(url)
    req.add_header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X)")
    with urllib.request.urlopen(req, timeout=30) as resp:
        dest.write_bytes(resp.read())
    return dest


def pdf_to_text(pdf: Path) -> str:
    out = pdf.with_suffix(".txt")
    if not out.exists() or out.stat().st_mtime < pdf.stat().st_mtime:
        subprocess.run(["pdftotext", "-layout", str(pdf), str(out)],
                       check=True)
    return out.read_text(encoding="utf-8")


# Section dividers in the PDF — these mark the end of the MENIURI
# section (which is the only section we import from).
SECTION_HEADERS = {"SHAORMA", "BURGERI", "SALATE", "DESERT", "ALTELE",
                   "GARNITURI", "SOSURI", "BAUTURI"}


# Hand-parsed ingredients + allergens for the 9 MENIURI items that
# are in the Big Belly PDF. The PDF layout is a 4-column table
# (Produs | INGREDIENTE | ALERGENI | ADITIVI) with column gaps of
# 3+ spaces and multi-line rows that wrap unpredictably — `pdftotext
# -layout` produces noise at the column boundaries that no amount of
# generic regex can untangle cleanly. The values below were
# transcribed once from the rendered PDF table (the source of truth
# for EU 1169/2011 disclosure) and committed as data, not code.
#
# If the restaurant updates the PDF, re-transcribe the table by
# hand and bump NUTRITION_RAW + this dict together.
MENIURI_RAW: dict[str, tuple[str, str]] = {
    "Meniu Piept De Pui Crocant - 5 Buc.": (
        "piept de pui crocant (condiment crocant pui (făină porumb, "
        "făină Pizza, condiment pui, usturoi granulat, oregano), ouă, "
        "lapte, făină, ulei de palmier, piept de pui file), cartofi "
        "congelați (cartof, ulei de floarea-soarelui)",
        "gluten, ou, lactoză",
    ),
    "Meniu Piept De Pui Crocant - 7 Buc.": (
        "piept de pui crocant (condiment crocant pui (făină porumb, "
        "făină Pizza, condiment pui, usturoi granulat, oregano), ouă, "
        "lapte, făină, ulei de palmier, piept de pui file), cartofi "
        "congelați (cartof, ulei de floarea-soarelui)",
        "gluten, ou, lactoză",
    ),
    "Meniu Bbq Ribs Pack": (
        "costițe de porc la cuptor, cartofi în coajă, ceapă verde, "
        "Sos barbeque (piure de roșii 52%, zahăr, oțet din vin alb, "
        "melasă, amidon modificat de porumb, sare, Sos worcestershire "
        "(apă, sirop de glucoză, oțet din malț (orz), zahăr, sare, "
        "arome, extract de ceapă, anșoa, ulei vegetal de măsline, "
        "oțet din vin alb, suc concentrat de lămâie, condimente, "
        "ulei vegetal de floarea soarelui), aromă de fum, ulei vegetal "
        "de floarea soarelui, condimente, făină de muștar, ceapă pudră "
        "afumată, agent de îngroșare (E415 gumă de xanthan), "
        "conservant (E200 acid sorbic), arome), mix salată, dressing "
        "vinegretă (ulei de măsline, miere, condiment verdețuri "
        "italiene (ulei vegetal (ulei vegetal de floarea-soarelui, "
        "ulei vegetal de plamier hidrogenat), 17% legume (pastă de "
        "tomate, roșii, ceapă), 11% ierburi (busuioc, oregano, "
        "rozmarin), sare, potențiator de aromă (E621 monoglutamat de "
        "sodiu), zahăr, condimente (pudră de usturoi, semințe de "
        "fenicul), semințe de pin, sambal oelek (chilli, apă, sare, "
        "oțet, amidon modificat), extract natural de paprika, "
        "antioxidant E306), lămâie, muștar dijon (apă, muștar - 28%, "
        "oțet, sare, regulator de aciditate E330 acid citric, "
        "antioxidant E224 metabisulfit de potasiu (conține dioxid de "
        "sulf))",
        "gluten, pește, muștar",
    ),
    "Meniu Mixt Cașcaval": (
        "cașcaval pane (crustă pane (pesmet (făină de grâu, sare, "
        "drojdie, colorant extract de ardei roșu), apă, făină de "
        "grâu, sare, amestec de ardei roșu (praf de ardei, extract de "
        "ardei), cașcaval trapist 38%, apă, ulei de floarea-soarelui, "
        "amidon de porumb), piept de pui crocant (condiment crocant "
        "pui (făină porumb, făină Pizza, condiment pui, usturoi "
        "granulat, oregano), ouă, lapte, făină, ulei de palmier, "
        "piept de pui file), cartofi congelați (cartof, ulei de "
        "floarea-soarelui)",
        "lactoză, gluten, ou",
    ),
    "Meniu Grătar": (
        "ceafă de porc, piept de pui file, cartofi curățați, "
        "condiment grătar NDk (sare, usturoi, condimente (boia, piper "
        "negru, scorțișoară, fenicul), corectori de aciditate E262, "
        "acetat de sodiu, E500, carbonat de sodiu, E331 citrat de "
        "sodiu, hidrolizat proteic vegetal, zahăr, extract de "
        "drojdie, aromă naturală, arome (conține gluten din grâu), "
        "antioxidant E301 ascorbat de sodiu, extract de condimente "
        "(coriandru, chimion, usturoi, chimen), salată de varză "
        "(varză, zahăr, ulei de măsline, piper, sare, oțet), roșii, "
        "castraveți, morcovi",
        "gluten",
    ),
    "Meniu Cașcaval": (
        "cașcaval pane (crustă pane (pesmet (făină de grâu, sare, "
        "drojdie, colorant extract de ardei roșu), apă, făină de "
        "grâu, sare, amestec de ardei roșu (praf de ardei, extract de "
        "ardei), cașcaval trapist 38%, apă, ulei de floarea-soarelui, "
        "amidon de porumb), cartofi congelați (cartof, ulei de "
        "floarea-soarelui), salată de varză (varză, zahăr, ulei de "
        "măsline, piper, sare, oțet), roșii, castraveți",
        "gluten, lactoză",
    ),
    "Meniu Aripioare": (
        "aripi, condiment pui crocant (făină porumb, făină Pizza, "
        "condiment pui, usturoi granulat, oregano), cartofi congelați "
        "(cartof, ulei de floarea-soarelui)",
        "gluten",
    ),
    "Meniu Pulpe De Pui": (
        "pulpe de pui inferioare, condiment pui crocant (făină "
        "porumb, făină Pizza, condiment pui, usturoi granulat, "
        "oregano), cartofi congelați (cartof, ulei de floarea-soarelui)",
        "gluten",
    ),
    "Meniu Vegetarian": (
        "pârjoale vegetale (boabe de soia hidratate, pane (făină de "
        "grâu, sare, drojdie, condimente, apă), proteină vegetală "
        "din soia, ulei vegetal de floarea-soarelui, fibră de mazare, "
        "amidon de cartofi, ceapă, fibră de soia, sare, usturoi, "
        "mărar, pătrunjel, piper), cartofi congelați (cartof, ulei "
        "de floarea-soarelui), salată de varză (varză, zahăr, ulei "
        "de măsline, piper, sare, oțet), roșii, castraveți",
        "soia, gluten",
    ),
}


# Hand-parsed ingredients + allergens for the 13 PASTE products
# (PDF section "PASTE"). The live bigbelly.ro menu lists the
# same 13 products; the PDF has full EU 1169/2011 ingredient +
# allergen disclosure for each.
#
# Allergen codes in the PDF are written in Romanian; the
# ALLERGEN_TOKEN_TO_CODE map at the top of this file converts them
# to the EU Anex II codes enforced by AllergenCode.ALL_CODES.
PASTE_RAW: dict[str, tuple[str, str]] = {
    "Mac'N'Cheese The Real Deal": (
        "paste melcișori (făină din grâu dur, apă), sos cheddar "
        "(ulei vegetal de floarea-soarelui, apă, zahăr, oțet din "
        "alcool, amidon modificat de porumb, oțet din vin, gălbenuș de "
        "ou, sare, ulei vegetal de rapiță, brânză cheddar 1%, arome, "
        "acidifiant E270 acid lactic, agent de îngroșare E415 gumă de "
        "xanthan), cașcaval (lapte de vacă pasteurizat, sare, "
        "culturi lactice, cheag), lapte, brânză cheddar (cheddar 60%, "
        "brânzeturi, lapte degresat, lapte praf degresat, săruri de "
        "topire E331 citrat de sodiu și E339 fofați de sodiu, unt), "
        "grana-parmezan (lapte, sare, cheag, conservant E1105 lizozimă), "
        "ardei jalapeno",
        "ou, lactoză, gluten",
    ),
    "Mac'N'Cheese With Chicken": (
        "paste melcișori (făină din grâu dur, apă), sos cheddar "
        "(ulei vegetal de floarea-soarelui, apă, zahăr, oțet din "
        "alcool, amidon modificat de porumb, oțet din vin, gălbenuș de "
        "ou, sare, ulei vegetal de rapiță, brânză cheddar 1%, arome), "
        "cașcaval (lapte de vacă pasteurizat, sare, culturi lactice, "
        "cheag), brânză cedar, lapte, grana-parmezan, fingers de pui "
        "(file piept de pui 60%, pane (făină de grâu, fulgi de "
        "porumb), porumb, sare, extract de malț de orz, condimente, "
        "drojdie, apă, ulei de floarea-soarelui, usturoi praf, "
        "proteine vegetale din soia), ardei jalapeno",
        "ou, lactoză, gluten, soia",
    ),
    "Mac'N'Cheese With Bacon": (
        "paste melcișori (făină din grâu dur, apă), sos cheddar, "
        "cașcaval (lapte de vacă pasteurizat, sare, culturi lactice, "
        "cheag), brânză cheddar, lapte, grana-parmezan, fleică de "
        "porc cu șoric, sare, dextroză, condimente, antioxidant E301, "
        "emulgator E450, stabilizator E451, ardei jalapeno",
        "ou, lactoză, gluten",
    ),
    "Lasagna": (
        "foi lasagna (făină din grâu dur, ou, colorant E160a caroten), "
        "sos ragu (carne de porc, carne de vită, ceapă, morcov, "
        "țelină, ulei de floarea-soarelui, sare, piper, usturoi), "
        "sos béchamel (lapte, unt, făină, sare, piper, nucșoară), "
        "mozzarella (lapte de vacă pasteurizat, sare, culturi "
        "lactice, cheag), cașcaval (lapte de vacă pasteurizat, sare, "
        "culturi lactice, cheag)",
        "gluten, ou, lactoză, țelină",
    ),
    "Spaghetti And Meatballs": (
        "paste spaghetti (făină din grâu dur, apă), chiftele (piept "
        "de pui, pătrunjel verde, pesmet, ouă, sare, piper, usturoi), "
        "sos roșii (roșii, sare, ceapă, usturoi, ulei de măsline, "
        "busuioc, piper), grana-parmezan, unt, pătrunjel verde",
        "gluten, ou, lactoză",
    ),
    "Paste Primavera": (
        "paste fusili integrale (făină din grâu dur, apă), dovlecel, "
        "ciuperci, broccoli, roșii cherry, roșii uscate, pastă de "
        "trufe, pesto rosso (piure de tomate, ulei de floarea soarelui, "
        "roșii uscate, busuioc, ardei roșu, nuci caju, brânză grana "
        "padano, brânză pecorino Romano, ulei de măsline, sare), "
        "pătrunjel, usturoi, piper",
        "gluten, lactoză, ou, nuci",
    ),
    "Paste Quatro Formaggi": (
        "paste (făină din grâu dur, apă), sos de smântână (smântână, "
        "lapte, unt, făină, sare, piper, nucșoară), mozzarella (lapte "
        "de vacă pasteurizat, sare, culturi lactice, cheag), gorgonzola "
        "(lapte, sare, cheag, culturi lactice), parmezan (lapte, "
        "sare, cheag, conservant E1105 lizozimă), brânză cheddar",
        "gluten, lactoză",
    ),
    "Paste Pollo E Funghi": (
        "paste (făină din grâu dur, apă), piept de pui, mix ciuperci, "
        "sos de smântână (smântână, lapte, unt, făină, sare), parmezan, "
        "pătrunjel, usturoi, piper, sare",
        "gluten, lactoză",
    ),
    "Paste Carbonara": (
        "paste (făină din grâu dur, apă), guanciale, gălbenuș de ou, "
        "parmezan, smântână pentru gătit, piper negru, sare",
        "gluten, ou, lactoză",
    ),
    "Paste Integrale Alle Verduri": (
        "paste integrale (făină integrală din grâu dur, apă), "
        "vânătă, dovlecel, ciuperci, broccoli, roșii cherry, usturoi, "
        "pasată de roșii, ulei de măsline extravirgin, sare, piper, "
        "busuioc, pătrunjel",
        "gluten",
    ),
    "Garden Risotto": (
        "orez arborio, ceapă, dovlecel, ciuperci, ardei gras, roșii "
        "cherry, broccoli, morcov, pătrunjel, usturoi, ulei de "
        "măsline, sare, piper, parmezan, unt, supă de legume",
        "lactoză",
    ),
    "Paste Bolognese": (
        "paste (făină din grâu dur, apă), sos ragu (carne de vită, "
        "carne de porc, ceapă, morcov, țelină, ulei de floarea-soarelui, "
        "sare, piper, usturoi, roșii, pastă de tomate, vin roșu), "
        "parmezan, pătrunjel",
        "gluten, lactoză, țelină",
    ),
    "Paste Aglio Olio E Peperoncino": (
        "paste spaghetti (făină din grâu dur, apă), ulei de măsline "
        "extravirgin, usturoi, ardei iute, pătrunjel, sare, piper, "
        "parmezan",
        "gluten, lactoză",
    ),
}


def parse_meniuri_section(text: str) -> dict[str, tuple[str, str]]:
    """Return the hand-transcribed MENIURI + PASTE section data.

    The function takes the full PDF text (for API symmetry with a
    real parser) but ignores it — the structured data is committed
    as a constant above because ``pdftotext -layout`` cannot reliably
    recover the 4-column table structure of this particular PDF.
    See ``MENIURI_RAW`` and ``PASTE_RAW`` for the rationale and the
    source data.
    """
    return {**MENIURI_RAW, **PASTE_RAW}


def extract_ingredients_block(text: str, product_label: str) -> tuple[str, list[str]]:
    """Find the product row in the parsed MENIURI section and pull
    (ingredients_text, list_of_allergen_codes). Returns ('', []) if
    the product is not in the PDF (e.g. Meniu Mixt, Meniu Turkey
    Sandwich)."""
    blocks = parse_meniuri_section(text)
    if product_label not in blocks:
        return "", []
    ing_text, alg_text = blocks[product_label]
    # Detect allergens by token presence in the alergeni column.
    found: set[str] = set()
    alg_lower = alg_text.lower()
    for token, code in ALLERGEN_MAP:
        if token == "__OU_SHORT__":
            # Short form "ou" in the PDF (e.g. "gluten, ou, lactoză").
            # Word-boundary match so it doesn't fire on the start of
            # "ouă". If "ouă" is already in the alergeni text, the
            # dedicated token above already covered it.
            if re.search(r"\bou\b", alg_lower):
                found.add(code)
            continue
        if token in alg_lower:
            found.add(code)
    return ing_text, sorted(found)


def split_ingredient_names(text: str) -> list[str]:
    """Split an ingredients text on top-level commas (skip commas
    inside parentheses). Returns cleaned names, longest first (so
    positions read like a real ingredient list)."""
    names: list[str] = []
    depth = 0
    current = []
    for ch in text:
        if ch == "(":
            depth += 1
            current.append(ch)
        elif ch == ")":
            depth = max(0, depth - 1)
            current.append(ch)
        elif ch == "," and depth == 0:
            name = "".join(current).strip()
            if name:
                names.append(name)
            current = []
        else:
            current.append(ch)
    last = "".join(current).strip()
    if last:
        names.append(last)
    return names


# ---------------------------------------------------------------- CSV writers

def write_csv(path: Path, headers: list[str], rows: list[dict[str, Any]]) -> None:
    with path.open("w", encoding="utf-8", newline="") as f:
        w = csv.DictWriter(f, fieldnames=headers, quoting=csv.QUOTE_MINIMAL)
        w.writeheader()
        for row in rows:
            w.writerow({h: row.get(h, "") for h in headers})


def build_csvs(items: list[dict[str, Any]], pdf_text: str, out_dir: Path) \
        -> tuple[dict[str, Path], dict[str, int]]:
    """Build ingredients.csv + nutrition.csv. Returns the file paths
    and a stats dict for the dry-run summary."""
    used_keys: set[str] = set()
    ingredients_rows: list[dict[str, Any]] = []
    nutrition_rows: list[dict[str, Any]] = []
    stats = {"products_with_ingredients": 0,
             "products_with_nutrition": 0,
             "ingredients_total": 0,
             "allergens_total": 0}

    for entry in items:
        product_name = entry["name"]
        product_key = entry["product_key"]
        pdf_label = PDF_NAME_MAP.get(product_name)
        if not pdf_label:
            continue  # product not in the PDF, skip

        ing_text, allergens = extract_ingredients_block(pdf_text, pdf_label)
        if ing_text or allergens:
            stats["products_with_ingredients"] += 1
        if allergens:
            stats["allergens_total"] += len(allergens)

        if ing_text:
            names = split_ingredient_names(ing_text)
            for pos, name in enumerate(names, start=1):
                # Detect if this ingredient is an allergen by looking
                # for any of the allergen tokens in the name.
                norm_name = name.lower()
                is_allergen = False
                matched_code = None
                for token, code in ALLERGEN_MAP:
                    if token in norm_name and code in allergens:
                        is_allergen = True
                        matched_code = code
                        break
                ingredients_rows.append({
                    "product_key": product_key,
                    "position": str(pos),
                    "name": name[:200],
                    "is_allergen": "true" if is_allergen else "false",
                    "allergen_code": matched_code or "",
                    "percentage": "",
                    "origin_country": "",
                })
            stats["ingredients_total"] += len(names)

        # The PDF declares allergens at the product level (e.g. "gluten,
        # ou, lactoză" for Meniu Piept De Pui Crocant). Most of those
        # allergens live inside composite ingredients — e.g. the
        # ingrediente "piept de pui crocant (..., ouă, lapte, făină, ...)"
        # contains allergens as sub-components, not as the ingredient's
        # own name. Without further help, DietaryClassifier sees
        # is_allergen=false on every row and concludes the product is
        # vegan/vegetarian/gluten-free, which is wrong.
        #
        # Fix: append a pseudo-ingredient per declared allergen code.
        # The consumer UI sees it as "Conține: gluten" — slightly
        # redundant with the PDF but explicit, and it makes the
        # classification correct.
        if allergens:
            start_pos = len(ingredients_rows) + 1
            for offset, code in enumerate(allergens):
                ingredients_rows.append({
                    "product_key": product_key,
                    "position": str(start_pos + offset),
                    "name": f"Conține: {code}",
                    "is_allergen": "true",
                    "allergen_code": code,
                    "percentage": "",
                    "origin_country": "",
                })
            stats["allergens_total"] = max(stats["allergens_total"],
                                           len(allergens))

        if pdf_label in NUTRITION_RAW:
            n = NUTRITION_RAW[pdf_label]
            nutrition_rows.append({
                "product_key": product_key,
                "basis": "per_100g",
                "energy_kcal": f"{n['energy_kcal']:.2f}",
                "fat_g": f"{n['fat_g']:.2f}",
                "sat_fat_g": f"{n['sat_fat_g']:.2f}",
                "carbs_g": f"{n['carbs_g']:.2f}",
                "sugars_g": f"{n['sugars_g']:.2f}",
                "protein_g": f"{n['protein_g']:.2f}",
                "salt_g": f"{n['salt_g']:.3f}",
                "fiber_g": "",
                "source_url": DEFAULT_PDF_URL,
                "last_verified_at": "2026-08-07",
            })
            stats["products_with_nutrition"] += 1

    paths = {
        "ingredients": out_dir / "ingredients.csv",
        "nutrition": out_dir / "nutrition.csv",
    }
    write_csv(paths["ingredients"],
              ["product_key", "position", "name", "is_allergen",
               "allergen_code", "percentage", "origin_country"],
              ingredients_rows)
    write_csv(paths["nutrition"],
              ["product_key", "basis", "energy_kcal", "fat_g", "sat_fat_g",
               "carbs_g", "sugars_g", "protein_g", "salt_g", "fiber_g",
               "source_url", "last_verified_at"],
              nutrition_rows)
    return paths, stats


# ---------------------------------------------------------------- HTTP

def post_csv(base: str, slug: str, path: Path, user: str, password: str,
             dry_run: bool) -> dict[str, Any]:
    boundary = "----PdfImportBoundary"
    body = b""
    with path.open("rb") as f:
        file_bytes = f.read()
    body += f"--{boundary}\r\n".encode()
    body += (f'Content-Disposition: form-data; name="file"; '
             f'filename="{path.name}"\r\n').encode()
    body += b"Content-Type: text/csv\r\n\r\n"
    body += file_bytes
    body += f"\r\n--{boundary}--\r\n".encode()
    qs = urllib.parse.urlencode({
        "dryRun": str(dry_run).lower(),
        "actor": "import_bigbelly_pdf.py",
    })
    url = f"{base}/admin/api/csv/{slug}?{qs}"
    req = urllib.request.Request(url, data=body, method="POST")
    req.add_header("Content-Type",
                   f"multipart/form-data; boundary={boundary}")
    req.add_header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X)")
    token = base64.b64encode(f"{user}:{password}".encode()).decode()
    req.add_header("Authorization", f"Basic {token}")
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        return {"ok": False, "status": e.code, "error": e.read().decode("utf-8", errors="replace")[:300]}


# ---------------------------------------------------------------- main

def load_items(extraction: Path) -> list[dict[str, Any]]:
    payload = json.loads(extraction.read_text(encoding="utf-8"))
    used: set[str] = set()
    out: list[dict[str, Any]] = []
    for m in payload.get("menus", []):
        for s in m.get("sections", []):
            for it in s.get("items", []):
                name = (it.get("name") or it.get("rawName") or "").strip()
                bare = re.sub(r"[^a-z0-9]+", "-", name.lower()).strip("-")
                # The food-api Product.product_key is global. To
                # match the namespaced key generated by
                # bin/import_from_scrape.py (which is
                # "{restaurantKey}-{slug}"), prepend the restaurant
                # prefix to every product_key we emit.
                key = f"{DEFAULT_RESTAURANT_KEY}-{bare}"
                if key in used:
                    base = key
                    i = 2
                    while f"{base}-{i}" in used:
                        i += 1
                    key = f"{base}-{i}"
                used.add(key)
                out.append({"name": name, "product_key": key})
    # The v3 extraction only contains Meniuri items. The 13 PASTE
    # items come from the live bigbelly.ro scrape
    # (bin/scrape_bigbelly.mjs) which is much newer. We add them
    # here so the PDF-based ingredients + nutrition can be
    # attached to them too.
    for name in PASTE_PRODUCT_NAMES:
        bare = re.sub(r"[^a-z0-9]+", "-", name.lower()).strip("-")
        key = f"{DEFAULT_RESTAURANT_KEY}-{bare}"
        if key in used:
            continue
        used.add(key)
        out.append({"name": name, "product_key": key})
    return out


# Live scrape of the PASTE, RISOTTO & LASAGNA category on
# bigbelly.ro (2026-08-08). Kept in sync with bin/scrape_bigbelly.mjs
# CATEGORIES. If the live menu changes, refresh this list AND the
# scrape script's CATEGORIES table.
DEFAULT_RESTAURANT_KEY = "big-belly-manastur"
PASTE_PRODUCT_NAMES: list[str] = [
    "Mac `n` Cheese - the real deal",
    "Mac `n` Cheese with chicken",
    "Bacon Mac `n` Cheese",
    "Lasagna",
    "Spaghetti and Meatballs",
    "Paste primavera",
    "Paste Quatro formaggi",
    "Paste Pollo e funghi",
    "Paste Carbonara",
    "Paste Integrale alle Verdure",
    "Garden Risotto",
    "Paste Bolognese",
    "Paste Aglio, Olio E Peperoncino",
]


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--base", default=DEFAULT_BASE)
    p.add_argument("--user", default=DEFAULT_USER)
    p.add_argument("--password", default=DEFAULT_PASSWORD)
    p.add_argument("--extraction", type=Path, default=DEFAULT_EXTRACTION)
    p.add_argument("--pdf-url", default=DEFAULT_PDF_URL)
    p.add_argument("--pdf-path", type=Path, default=Path("/tmp/bigbelly-nutrition.pdf"))
    p.add_argument("--no-dry-run", action="store_true")
    p.add_argument("--out-dir", type=Path, default=None)
    args = p.parse_args()

    if not args.extraction.exists():
        print(f"ERROR: extraction file not found: {args.extraction}", file=sys.stderr)
        return 1

    print("== loading PDF ==")
    pdf = fetch_pdf(args.pdf_url, args.pdf_path)
    print(f"   {pdf} ({pdf.stat().st_size} bytes)")
    text = pdf_to_text(pdf)
    print(f"   extracted {len(text)} chars of text")

    print("== loading products from extraction JSON ==")
    items = load_items(args.extraction)
    print(f"   {len(items)} products to consider")

    out_dir = args.out_dir or Path(tempfile.mkdtemp(prefix="bigbelly-pdf-"))
    out_dir.mkdir(parents=True, exist_ok=True)
    paths, stats = build_csvs(items, text, out_dir)
    print(f"   ingredients.csv: {stats['ingredients_total']} rows "
          f"({stats['products_with_ingredients']} products, "
          f"{stats['allergens_total']} allergens)")
    print(f"   nutrition.csv: {stats['products_with_nutrition']} products")
    for slug, p_ in paths.items():
        print(f"   {p_}")

    if not args.no_dry_run:
        print("== dry run ==")
        for slug, p_ in paths.items():
            r = post_csv(args.base, slug, p_, args.user, args.password, dry_run=True)
            if r.get("ok"):
                print(f"   {slug}: total={r.get('totalRows')} "
                      f"errors={r.get('errorCount')}")
                for e in r.get("errors", [])[:5]:
                    print(f"      {e.get('row')}:{e.get('field')} "
                          f"{e.get('code')}: {e.get('message')}")
            else:
                print(f"   {slug}: FAILED {r.get('status')}: {r.get('error')}")
                return 1

    print("== real import ==")
    for slug, p_ in paths.items():
        r = post_csv(args.base, slug, p_, args.user, args.password, dry_run=False)
        if r.get("ok") and r.get("errorCount", 0) == 0:
            print(f"   {slug}: inserted={r.get('inserted')} "
                  f"updated={r.get('updated')} errors={r.get('errorCount')}")
        elif r.get("ok"):
            print(f"   {slug}: inserted={r.get('inserted')} "
                  f"updated={r.get('updated')} errors={r.get('errorCount')}")
            # Print the first few errors to help debug
            errors = r.get("errors", []) or []
            for e in errors[:5]:
                print(f"      {e.get('row')}/{e.get('field')}: {e.get('code')} {e.get('message')}")
        else:
            print(f"   {slug}: FAILED {r.get('status')}: {r.get('error')}")
            return 1
    print(f"== done. CSVs are at: {out_dir} ==")
    return 0


if __name__ == "__main__":
    sys.exit(main())

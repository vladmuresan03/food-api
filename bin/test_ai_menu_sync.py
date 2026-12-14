#!/usr/bin/env python3
"""Unit tests for bin/ai_menu_sync.py (verbatim anti-hallucination validator, diff engine, helpers)."""

from __future__ import annotations

import unittest
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import ai_menu_sync as m


class TestAiMenuSync(unittest.TestCase):
    def test_extract_json_strips_think_and_fences(self):
        raw = "<think>reasoning here</think>\n```json\n{\"items\": [{\"name\": \"Ciorbă\", \"price\": 22}]}\n```"
        obj = m._extract_json_object(raw)
        self.assertEqual(len(obj["items"]), 1)
        self.assertEqual(obj["items"][0]["price"], 22)

    def test_verbatim_validator_keeps_grounded_and_rejects_hallucinations(self):
        source = """
        MELANZANE PARMIGIANA
        vinete in crusta panko, sos de rosii, mozzarella, busuioc
        500g . 54 lei
        alergeni: gluten, lactoza, ou

        SUPA CREMA DE LINTE (de post)
        350 ml . 24.50 lei
        """
        raw_items = [
            # Grounded dish + grounded price -> KEEP
            {
                "name": "Melanzane Parmigiana",
                "section": "Plant Based & Veggie",
                "price": 54,
                "weightText": "500g",
                "description": "vinete în crustă panko, sos de roșii, mozzarella, busuioc",
                "allergens": ["gluten", "lactoză", "ou"],
                "tags": ["vegetarian"],
            },
            # Grounded dish + grounded decimal price -> KEEP + de-post/vegan tags
            {
                "name": "Supă cremă de linte",
                "section": "Supe",
                "price": 24.5,
                "weightText": "350 ml",
                "description": "de post",
                "tags": [],
            },
            # Hallucinated dish name -> REJECT
            {
                "name": "Homar la grătar cu caviar",
                "section": "Special",
                "price": 54,
            },
            # Grounded dish name but hallucinated price -> REJECT
            {
                "name": "Melanzane Parmigiana",
                "section": "Plant Based & Veggie",
                "price": 99,
            },
        ]
        kept, stats = m.validate_ai_chunk_items(raw_items, source, default_section="Meniu")
        self.assertEqual(stats["kept"], 2)
        self.assertEqual(stats["rejected_ungrounded_name"], 1)
        self.assertEqual(stats["rejected_ungrounded_price"], 1)
        self.assertEqual(stats["price_verified"], 2)
        self.assertIn("de-post", kept[1]["tags"])
        self.assertIn("vegan", kept[1]["tags"])
        self.assertIn("milk", kept[0]["allergens"])

    def test_compute_menu_diff(self):
        live = {
            "ciorba de burta": {"name": "Ciorbă de burtă", "price": 24.0, "section": "Supe"},
            "papanași": {"name": "Papanași", "price": 28.0, "section": "Desert"},
            "papanasi": {"name": "Papanași", "price": 28.0, "section": "Desert"},
            "sarmale": {"name": "Sarmale", "price": 42.0, "section": "Tradițional"},
        }
        # Clean normalized keys as fetch_live_permanent_items produces
        live_norm = {
            "ciorba de burta": {"name": "Ciorbă de burtă", "price": 24.0, "section": "Supe"},
            "papanasi": {"name": "Papanași", "price": 28.0, "section": "Desert"},
            "sarmale": {"name": "Sarmale", "price": 42.0, "section": "Tradițional"},
        }
        new_menus = [{
            "menuKey": "test-meniu",
            "menuName": "Meniu",
            "items": [
                {"name": "Ciorbă de burtă", "price": 26.0},
                {"name": "Papanași", "price": 28.0},
                {"name": "Mici cu muștar", "price": 32.0},
            ],
        }]
        diff = m.compute_menu_diff(live_norm, new_menus)
        self.assertEqual(diff["addedCount"], 1)
        self.assertEqual(diff["removedCount"], 1)
        self.assertEqual(diff["priceChangedCount"], 1)
        self.assertEqual(diff["unchangedCount"], 1)
        self.assertEqual(diff["priceChanges"][0]["delta"], 2.0)

    def test_parse_weight_grams(self):
        self.assertEqual(m.parse_weight_grams("350 g"), 350)
        self.assertEqual(m.parse_weight_grams("300/150 gr."), 450)
        self.assertEqual(m.parse_weight_grams("1.2 kg"), 1200)
        self.assertIsNone(m.parse_weight_grams("330 ml"))

    def test_parse_jsonld_menu_blocks_and_restaurants_csv(self):
        import tempfile
        html = """<html><head><script type="application/ld+json">
        {"@context":"https://schema.org","@type":"Restaurant","name":"Test Bistro",
         "hasMenu":{"@type":"Menu","hasMenuSection":[
           {"@type":"MenuSection","name":"Burgeri","hasMenuItem":[
             {"@type":"MenuItem","name":"Classic Burger","description":"Vită 350 g","offers":{"@type":"Offer","price":45,"priceCurrency":"RON"}}
           ]}
         ]}}
        </script></head></html>"""
        secs = m._parse_jsonld_menu_blocks(html)
        self.assertEqual(len(secs), 1)
        self.assertEqual(secs[0]["name"], "Burgeri")
        with tempfile.TemporaryDirectory() as td:
            paths = m.build_csv_bundle(
                "test-bistro",
                [{"menuKey": "test-bistro-meniu", "menuName": "Meniu", "items": [{"name": "Classic Burger", "section": "Burgeri", "price": 45.0}]}],
                Path(td),
                restaurant_meta={"name": "Test Bistro", "addressLine": "Str. Test 1", "city": "Cluj-Napoca", "latitude": 46.77, "longitude": 23.59},
            )
            self.assertIn("restaurants", paths)
            csv_txt = paths["restaurants"].read_text(encoding="utf-8")
            self.assertIn("test-bistro,Test Bistro,", csv_txt)
            self.assertIn("46.77,23.59,ACTIVE", csv_txt)

    def test_bare_price_pdf_validation(self):
        source = "05 Burger\nSignature Burger 58\n350g vegan\nchifla, conopida, naut\nSalata Hugo\n28lei\n"
        raw = [
            {"name": "Signature Burger", "section": "Burger", "price": 58, "weightText": "350g", "tags": ["vegan"]},
            {"name": "Salata Hugo", "section": "Salate", "price": 28},
        ]
        kept, stats = m.validate_ai_chunk_items(raw, source, require_price=True)
        self.assertEqual(stats["kept"], 2)
        self.assertEqual(kept[0]["price"], 58.0)
        self.assertEqual(kept[1]["price"], 28.0)
        self.assertIn("vegan", kept[0]["tags"])


if __name__ == "__main__":
    unittest.main()

"""Check the release boundary independently of the application build."""
from hashlib import sha256
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

import catalog


class ProviderTests(unittest.TestCase):
    def test_provider_sources_are_unique_and_distinct_from_payloads(self):
        names = set()
        for src in sorted(p for p in catalog.ROOT.glob("*/*/src") if p.parents[1].name in catalog.SCHEMAS):
            name = (src / "main/provider").read_text(encoding="ascii").strip()
            self.assertRegex(name, r"^(?:[A-Za-z_]\w*\.)+[A-Za-z_]\w*$")
            self.assertNotIn(name, names)
            names.add(name)
            package, _, cls = name.rpartition(".")
            parent = src / "main/java" / package.replace(".", "/")
            declarations = [p for p in parent.glob("*.kt")
                            if re.search(r"\bclass\s+" + cls + r"\s*:\s*DeviceProvider\b", p.read_text())]
            self.assertEqual(len(declarations), 1)
            self.assertFalse(list(src.rglob("*.ctp")))
        self.assertTrue(names)

    def test_every_default_is_one_whole_published_revision(self):
        entries = catalog.unpack(catalog.INDEX.read_bytes(), b"CTPE-CATALOG/2\t").splitlines()[1:]
        published = {tuple(entry.decode().split("\t")[:3]) for entry in entries}
        devices = set()
        for row in (catalog.ROOT / "tools/preinstalled.sha256").read_text().splitlines():
            digest, name = row.split("  ")
            group, device, version, file = Path(name).parts
            self.assertIn((group, device, version), published)
            self.assertEqual(file, "profile.ctp")
            self.assertEqual(digest, sha256((catalog.ROOT / name).read_bytes()).hexdigest())
            self.assertNotIn((group, device), devices)
            devices.add((group, device))
        self.assertTrue(devices)

    def test_extension_strings_are_unique_and_localized(self):
        global_keys = set()
        for src in sorted(p for p in catalog.ROOT.glob("*/*/src") if p.parents[1].name in catalog.SCHEMAS):
            res = src / "main/res"
            files = {p.parent.name: p for p in res.glob("values*/extension_strings.xml")}
            self.assertEqual(set(files), {"values", "values-zh-rCN", "values-nl"}, src)
            locale_keys = {name: {el.get("name") for el in ET.parse(path).findall("string")}
                           for name, path in files.items()}
            base = locale_keys["values"]
            self.assertTrue(base, src)
            for name, keys in locale_keys.items():
                self.assertEqual(keys, base, f"{src}: {name}")
            self.assertFalse(global_keys & base, f"duplicate extension string keys: {global_keys & base}")
            global_keys |= base

import subprocess
from pathlib import Path
import unittest
import catalog


class CatalogTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.records = {}
        for path in catalog.ROOT.rglob("*.ctp"):
            body = catalog.unpack(path.read_bytes(), b"CTPE/1\t")
            name = path.relative_to(catalog.ROOT)
            cls.records[name] = body

    def test_signed_index_matches_layout(self):
        index = catalog.unpack(catalog.INDEX.read_bytes(), b"CTPE-CATALOG/1\t")
        serial = int(index.splitlines()[0].split(b"\t")[1])
        self.assertEqual(index, catalog.build(serial))

    def test_untrusted_content_rejected(self):
        for doc in [catalog.INDEX, *(catalog.ROOT / path for path in self.records)]:
            with self.subTest(doc=doc), self.assertRaises(subprocess.CalledProcessError):
                catalog.unpack(doc.read_bytes() + b"extra=true\n", b"CTPE")

    def test_name_cannot_change_location(self):
        for path, data in self.records.items():
            with self.subTest(path=path), self.assertRaises(ValueError):
                catalog.parse(data, Path("other", path))

    def test_no_unlisted_fields_or_missing_values(self):
        for path, data in self.records.items():
            for body in (data + b"exec=forbidden\n", data + b"recipe=other\n",
                         data[:data.rfind(b"\n", 0, -1) + 1], data.replace(b"\n", b"\r\n")):
                with self.subTest(path=path), self.assertRaises(ValueError):
                    catalog.parse(body, path)

    def test_reject_ambiguous_key_weak_identity_and_unsupported_ranges(self):
        for path, data in self.records.items():
            for needle, replacement in ((b"158:BACK", b"28:MENU"), (b"brand=TCL", b"brand=unknown"),
                                        (b"5150-5895", b"2400-5900"), (b"vid=0416", b"vid=0000"),
                                        (b"dualsense,dualsense-edge", b"dualsense,dualsense")):
                if needle in data:
                    with self.subTest(path=path), self.assertRaises(ValueError):
                        catalog.parse(data.replace(needle, replacement), path)


if __name__ == "__main__":
    unittest.main()

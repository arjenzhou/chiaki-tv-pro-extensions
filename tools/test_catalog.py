import subprocess
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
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

    def test_publish_uses_new_directory_and_preserves_existing_signature(self):
        # Exercise the actual publishing flow with an independent short-lived key.
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp, "test-repo")
            key = Path(temp, "signer.pem")
            pub = Path(temp, "public.pem")
            subprocess.run(["openssl", "genpkey", "-algorithm", "EC", "-pkeyopt",
                            "ec_paramgen_curve:P-256", "-out", key], check=True)
            subprocess.run(["openssl", "pkey", "-in", key, "-pubout", "-out", pub], check=True)
            first = Path("controllers/dualsense/1/profile.ctp")
            second = Path("controllers/dualsense/2/profile.ctp")
            body = self.records[first]
            with patch.multiple(catalog, ROOT=root, PUBLIC=pub, INDEX=root / "catalog.v1"):
                (root / first).parent.mkdir(parents=True)
                (root / first).write_bytes(body)
                catalog.build(1, key)
                signed = (root / first).read_bytes()
                index = catalog.INDEX.read_bytes()
                (root / second).parent.mkdir(parents=True)
                newer = body.replace(b"\t1\t", b"\t2\t", 1)
                (root / second).write_bytes(newer)
                for replacement in (None, body, catalog.seal(body.replace(b" + ", b" and "), key)):
                    with self.subTest(missing=replacement is None):
                        if replacement is None:
                            (root / first).unlink()
                        else:
                            (root / first).write_bytes(replacement)
                        with self.assertRaisesRegex(ValueError, "published file|new revision"):
                            catalog.build(2, key)
                        self.assertEqual(catalog.INDEX.read_bytes(), index)
                        self.assertEqual((root / second).read_bytes(), newer)
                (root / first).write_bytes(signed)
                with self.assertRaisesRegex(ValueError, "increase catalog serial"):
                    catalog.build(1, key)
                (root / second).write_bytes(newer.replace(b"id=", b"id=changed.", 1))
                with self.assertRaisesRegex(ValueError, "changed rule id"):
                    catalog.build(2, key)
                (root / second).write_bytes(newer)
                updated = catalog.build(2, key)
                self.assertIn(b"controllers\tdualsense\t2\t", updated)
                self.assertEqual(catalog.build(2), updated)
                self.assertEqual((root / first).read_bytes(), signed)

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

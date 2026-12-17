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
        index = catalog.unpack(catalog.INDEX.read_bytes(), b"CTPE-CATALOG/2\t")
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
            with patch.multiple(catalog, ROOT=root, PUBLIC=pub, INDEX=root / "catalog.v2"):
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
                (root / second).write_bytes(newer.replace(b"id=controller.", b"id=controller.changed-", 1))
                with self.assertRaisesRegex(ValueError, "changed rule id"):
                    catalog.build(2, key)
                (root / second).write_bytes(newer)
                updated = catalog.build(2, key)
                self.assertIn(b"controllers\tdualsense\t1\t", updated)
                self.assertIn(b"controllers\tdualsense\t2\t", updated)
                self.assertEqual(catalog.build(2), updated)
                self.assertEqual((root / first).read_bytes(), signed)
                # Continue publishing after a compatibility boundary, retaining every earlier checksum.
                tenth = Path("controllers/dualsense/10/profile.ctp")
                (root / tenth).parent.mkdir(parents=True)
                (root / tenth).write_bytes(body.replace(b"\t1\t", b"\t10\t", 1) + b"minApp=900\n")
                with_future = catalog.build(3, key)
                rows = [line.split(b"\t") for line in with_future.splitlines()[1:]]
                self.assertEqual([line[2] for line in rows], [b"1", b"2", b"10"])
                self.assertEqual([line[-1] for line in rows], [b"59", b"59", b"900"])
                self.assertEqual(rows[0][5].decode(), catalog.sha(signed))
                inserted = root / "controllers/dualsense/3/profile.ctp"
                inserted.parent.mkdir(parents=True)
                inserted.write_bytes(catalog.seal(body.replace(b"\t1\t", b"\t3\t", 1), key))
                with self.assertRaisesRegex(ValueError, "increase profile revision"):
                    catalog.build(4, key)
                self.assertEqual(catalog.unpack(catalog.INDEX.read_bytes(), b"CTPE-CATALOG/2"), with_future)
                (root / first).write_bytes(body)
                with self.assertRaisesRegex(ValueError, "new revision"):
                    catalog.build(4, key)

    def test_each_device_has_one_owner_even_across_different_directories(self):
        for first, body in self.records.items():
            kind, slug, version, _ = first.parts
            other = Path(kind, "another-owner", version, "profile.ctp")
            duplicate = body.replace(("\t" + slug + "\t").encode(), b"\tanother-owner\t", 1)
            prefix = {"hosts": b"host.", "controllers": b"controller.", "peripherals": b"remote."}[kind]
            duplicate = duplicate.replace(b"id=" + prefix, b"id=" + prefix + b"other-", 1)
            with self.subTest(kind=kind), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp, "extensions")
                key = Path(tmp, "test.pem")
                pub = Path(tmp, "pub.pem")
                subprocess.run(["openssl", "genpkey", "-algorithm", "EC", "-pkeyopt",
                                "ec_paramgen_curve:P-256", "-out", key], check=True)
                subprocess.run(["openssl", "pkey", "-in", key, "-pubout", "-out", pub], check=True)
                with patch.multiple(catalog, ROOT=root, PUBLIC=pub, INDEX=root / "catalog.v2"):
                    for name, data in ((first, body), (other, duplicate)):
                        (root / name).parent.mkdir(parents=True)
                        (root / name).write_bytes(data)
                    with self.assertRaisesRegex(ValueError, "device split"):
                        catalog.build(1, key)
                    self.assertFalse(catalog.INDEX.exists())
                    self.assertEqual((root / first).read_bytes(), body)

    def test_publish_multiple_hosts_and_reject_partial_upgrade(self):
        first = Path("hosts/tcl-mt9655/1/profile.ctp")
        second = Path("hosts/tcl-mt9655/2/profile.ctp")
        other = Path("hosts/another-tv/1/profile.ctp")
        body = self.records[first]
        distinct = body.replace(b"tcl-mt9655", b"another-tv").replace(b"device=MT9655", b"device=OTHER")
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp, "extensions")
            key = Path(temp, "signer.pem")
            pub = Path(temp, "public.pem")
            subprocess.run(["openssl", "genpkey", "-algorithm", "EC", "-pkeyopt",
                            "ec_paramgen_curve:P-256", "-out", key], check=True)
            subprocess.run(["openssl", "pkey", "-in", key, "-pubout", "-out", pub], check=True)
            with patch.multiple(catalog, ROOT=root, PUBLIC=pub, INDEX=root / "catalog.v2"):
                for name, data in ((first, body), (other, distinct)):
                    (root / name).parent.mkdir(parents=True)
                    (root / name).write_bytes(data)
                index = catalog.build(1, key)
                self.assertEqual(index.count(b"hosts\t"), 2)
                old = catalog.INDEX.read_bytes()
                version = body.replace(b"\t1\t", b"\t2\t", 1)
                # This rule is valid alone but leaves out a component of the previous full package.
                partial = version.replace(b"direct-listen,", b"").replace(b"direct.mhz=5150-5895\n", b"")
                catalog.parse(partial, second)
                (root / second).parent.mkdir(parents=True)
                (root / second).write_bytes(partial)
                with self.assertRaisesRegex(ValueError, "incomplete device upgrade"):
                    catalog.build(2, key)
                self.assertEqual(catalog.INDEX.read_bytes(), old)
                self.assertEqual((root / second).read_bytes(), partial)

    def test_host_declarations_and_components_must_agree(self):
        path = Path("hosts/tcl-mt9655/1/profile.ctp")
        data = self.records[path]
        for original, replacement in ((b"pointer.name=", b"unknown.name="), (b"direct.mhz=", b"mhz="),
                (b"direct-listen,internal-pointer", b"internal-pointer"),
                (b"direct-listen,internal-pointer", b"direct-listen,direct-listen"),
                (b"api=34", b"api=33"), (b"host-platform", b"direct-listen")):
            with self.subTest(field=replacement), self.assertRaises(ValueError):
                catalog.parse(data.replace(original, replacement), path)

    def test_subcomponents_cannot_be_install_targets(self):
        bad = ["hosts/vendor/1/subcomponent.ctp", "hosts/vendor/network/1/profile.ctp",
               "network/device/1/profile.ctp", "pointers/device/1/profile.ctp",
               "controllers/dual/1/driver.dex", "peripherals/remote/keys/1/profile.ctp"]
        for relative in bad:
            with self.subTest(path=relative), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                file = root / relative
                file.parent.mkdir(parents=True)
                file.touch()
                with patch.object(catalog, "ROOT", root), self.assertRaises(ValueError):
                    catalog.validate_tree()

    def test_untrusted_content_rejected(self):
        for doc in [catalog.INDEX, *(catalog.ROOT / path for path in self.records)]:
            with self.subTest(doc=doc), self.assertRaises(subprocess.CalledProcessError):
                catalog.unpack(doc.read_bytes() + b"extra=true\n", b"CTPE")

    def test_minimum_client_is_a_version_code(self):
        for path, data in self.records.items():
            for version in (b"0", b"58", b"059", b"negative", b"1000000"):
                with self.assertRaises(ValueError):
                    catalog.parse(data + b"minApp=" + version + b"\n", path)

    def test_peripheral_requires_supported_roles(self):
        path = Path("peripherals/rc901a-b1/1/profile.ctp")
        data = self.records[path]
        for role in (b"unknown", b"keyboard-dpad,keyboard-dpad", b"internal-pointer", b""):
            with self.assertRaises(ValueError):
                catalog.parse(data.replace(b"keyboard-dpad", role), path)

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

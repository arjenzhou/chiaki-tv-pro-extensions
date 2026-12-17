#!/usr/bin/env python3
"""Build a signed index of immutable, declarative device profiles. Python 3.9+, OpenSSL 3."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
INDEX = ROOT / "catalog.v2"
PUBLIC = ROOT / "catalog-public.pem"
SCHEMAS = {
    "controllers": ("native-pad", "models"),
    "peripherals": ("peripheral", "components name vid pid"),
    "hosts": ("host-platform", "components api brand model device board hardware soc firmware"),
}
FIRST_CLIENT = 59
MAX_CATALOG = 384 * 1024
MAX_VERSIONS = 1024
PERIPHERAL_COMPONENTS = {"keyboard-dpad": "axis keys"}
HOST_COMPONENTS = {
    "internal-pointer": "pointer.name pointer.vid pointer.pid pointer.sources",
    "direct-listen": "direct.mhz",
}
SLUG = r"[a-z][a-z0-9]*(?:-[a-z0-9]+)*"
MAX_NUMBER = 999999


def check(condition, message):
    if not condition:
        raise ValueError(str(message))


def valid_number(n):
    return re.fullmatch(r"[1-9][0-9]{0,5}", n) is not None


def validate_navigation(attrs, path):
    check(attrs["axis"] == "32", path)
    codes = set()
    for mapping in attrs["keys"].split(","):
        code, action = mapping.split(":")
        check(valid_number(code) and int(code) <= 767 and code not in codes, path)
        codes.add(code)
        check(action in ("BACK", "MENU", "CONFIRM", "LEFT", "RIGHT", "UP", "DOWN"), path)
    check(len(codes) <= 12, path)


def parse(body, path):
    check(len(body) <= 2048 and body.endswith(b"\n"), path)
    check(all(x in (9, 10) or 32 <= x <= 126 for x in body), path)
    first, *lines = body.decode("ascii").splitlines()
    magic, kind, slug, revision, title = first.split("\t")
    check(magic == "CTPE/1" and kind in SCHEMAS, path)
    check(len(slug) <= 40 and re.fullmatch(SLUG, slug) and valid_number(revision), path)
    check(path == Path(kind, slug, revision, "profile.ctp"), path)
    check(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9 ._()+-]{0,47}", title) and title == title.strip(), path)
    attrs = {}
    for line in lines:
        key, value = line.split("=")
        check(key not in attrs and 0 < len(value) <= 128 and value == value.strip() and "\t" not in line, path)
        attrs[key] = value
    recipe, fields = SCHEMAS[kind]
    required = {"id", "recipe", *fields.split()}
    components = recipe
    if "minApp" in attrs:
        required.add("minApp")
    minimum = attrs.get("minApp", str(FIRST_CLIENT))
    check(valid_number(minimum) and int(minimum) >= FIRST_CLIENT, path)
    if "components" in required:
        definitions = HOST_COMPONENTS if kind == "hosts" else PERIPHERAL_COMPONENTS
        components = attrs.get("components", "")
        names = components.split(",")
        check(names == sorted(set(names)) and set(names) <= definitions.keys(), path)
        for component in names:
            required.update(definitions[component].split())
    check(set(attrs) == required and attrs["recipe"] == recipe, path)
    prefix = {"hosts": "host.", "controllers": "controller.", "peripherals": "remote."}[kind]
    check(re.fullmatch(r"[a-z][a-z0-9.-]{0,63}", attrs["id"]) and attrs["id"].startswith(prefix), path)
    if kind == "peripherals":
        check(all(re.fullmatch(r"[0-9a-f]{4}", attrs[k]) for k in ("vid", "pid")), path)
        owners = [(kind, attrs["vid"], attrs["pid"], attrs["name"].strip().lower().removesuffix(" keyboard"))]
        check("0000" not in (attrs["vid"], attrs["pid"]), path)
        if "keyboard-dpad" in names:
            validate_navigation(attrs, path)
    elif kind == "hosts":
        facts = "brand model device board hardware soc".split()
        fact_re = r"[a-zA-Z0-9][a-zA-Z0-9 ._()+-]{0,63}"
        check(all(re.fullmatch(fact_re, attrs[k]) and attrs[k].lower() != "unknown" for k in facts), path)
        firmwares = attrs["firmware"].split(",")
        check(1 <= len(firmwares) <= 16 and len(set(firmwares)) == len(firmwares) and
              all(re.fullmatch(fact_re, fw) and fw.lower() != "unknown" for fw in firmwares), path)
        check(valid_number(attrs["api"]) and 31 <= int(attrs["api"]) <= 99, path)
        owners = [(kind, *(attrs[k].lower() for k in facts))]
        if "internal-pointer" in names:
            check(all(re.fullmatch(r"[0-9a-f]{4}", attrs[k]) for k in ("pointer.vid", "pointer.pid")), path)
            check(attrs["pointer.sources"] == "mouse,relative,relative-touchpad", path)
        if "direct-listen" in names:
            lo, hi = attrs["direct.mhz"].split("-")
            check(int(attrs["api"]) >= 34, path)
            check(valid_number(lo) and valid_number(hi) and 5150 <= int(lo) <= int(hi) <= 5895, path)
    else:
        models = attrs["models"].split(",")
        check(len(set(models)) == len(models) <= 8 and
              all(len(s) <= 40 and re.fullmatch(SLUG, s) for s in models), path)
        owners = [(kind, model) for model in models]
    return kind, slug, int(revision), title, attrs["id"], components, int(minimum), owners


def sha(data):
    return hashlib.sha256(data).hexdigest()


def unpack(data, tag):
    check(len(data) <= MAX_CATALOG, "file too long")
    heading, body = data.split(b"\n", 1)
    check(re.fullmatch(rb"p256-sha256 (?:[a-f0-9]{2}){8,72}", heading), tag)
    signature = bytes.fromhex(heading.decode().split(" ")[1])
    with tempfile.TemporaryDirectory() as tmp:
        sig = Path(tmp, "sig")
        sig.write_bytes(signature)
        subprocess.run(["openssl", "dgst", "-sha256", "-verify", PUBLIC, "-signature", sig],
                       input=body, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, check=True)
    check(body.startswith(tag), "wrong document type")
    return body


def seal(data, key):
    sig = subprocess.check_output(["openssl", "dgst", "-sha256", "-sign", key], input=data)
    signed = b"p256-sha256 " + sig.hex().encode() + b"\n" + data
    unpack(signed, data[:6])
    return signed


def write(path, data):
    tmp = path.with_suffix(".tmp")
    with tmp.open("xb") as out:
        out.write(data)
    os.replace(tmp, path)


def published_versions(index):
    """Keep each published path immutable even when the candidate also adds a newer revision."""
    versions, paths = {}, set()
    for line in index.decode("ascii").splitlines()[1:]:
        kind, slug, revision, _, size, digest, _, _, _ = line.split("\t")
        check(kind in SCHEMAS and re.fullmatch(SLUG, slug) and valid_number(revision), "invalid index")
        file = ROOT / kind / slug / revision / "profile.ctp"
        check(file.is_file() and file.resolve() == file, f"missing published file: {file}")
        paths.add(file)
        data = file.read_bytes()
        check(len(data) == int(size) and sha(data) == digest, f"publish a new revision: {file}")
        versions[kind, slug] = max(versions.get((kind, slug), 0), int(revision))
    return versions, paths


def validate_tree():
    # One directory per installable device and one payload per revision.
    for path in ROOT.iterdir():
        check(not path.is_symlink(), path)
        if not path.is_dir() or path.name.startswith(".") or path.name == "tools":
            continue
        check(path.name in SCHEMAS and not path.is_symlink(), path)
        for device in path.iterdir():
            check(device.is_dir() and not device.is_symlink() and len(device.name) <= 40
                  and re.fullmatch(SLUG, device.name), device)
            revisions = 0
            for child in device.iterdir():
                check(not child.is_symlink(), child)
                if child.name == "README.md" and child.is_file():
                    continue
                if child.name == "src" and child.is_dir():
                    for item in child.rglob("*"):
                        check(not item.is_symlink() and (item.is_dir() or
                              (item.is_file() and (item.suffix in {".java", ".kt", ".py", ".xml"}
                              or item == child / "main/provider"))), item)
                    continue
                check(child.is_dir() and valid_number(child.name), child)
                check(list(child.iterdir()) == [child / "profile.ctp"]
                      and (child / "profile.ctp").is_file(), "missing published file or extra component")
                revisions += 1
            check(revisions, "missing published file")


def build(serial, key=None):
    check(1 <= serial <= MAX_NUMBER, "serial")
    releases, ids, rules, owners = {}, {}, {}, {}
    prior, published = {}, set()
    if key and INDEX.exists():
        old = unpack(INDEX.read_bytes(), b"CTPE-CATALOG/2\t")
        check(serial > int(old.splitlines()[0].split(b"\t")[1]), "increase catalog serial")
        prior, published = published_versions(old)
    validate_tree()
    pending = {}
    for path in sorted(ROOT.rglob("*.ctp")):
        check(not path.is_symlink() and path.resolve() == path, "symbolic link")
        data = path.read_bytes()
        if data.startswith(b"CTPE/1\t") and key:
            kind, slug, revision, *_ = parse(data, path.relative_to(ROOT))
            check(revision > prior.get((kind, slug), 0), "increase profile revision")
            data = seal(data, key)
            pending[path] = data
        body = unpack(data, b"CTPE/1\t")
        kind, slug, revision, title, rule, components, minimum, claims = parse(body, path.relative_to(ROOT))
        name = (kind, slug)
        if key and path not in published:
            check(revision > prior.get(name, 0), "increase profile revision")
        for claim in claims:
            check(owners.setdefault(claim, name) == name, "device split between packages")
        check(ids.setdefault(rule, name) == name, "conflicting rule id")
        check(rules.setdefault(name, rule) == rule, "changed rule id")
        releases[kind, slug, revision] = (title, len(data), sha(data), rule, components, minimum, set(claims))
    check(0 < len(rules) <= 64 and len(releases) <= MAX_VERSIONS, "invalid number of extensions")
    rows = ["CTPE-CATALOG/2\t" + str(serial)]
    previous_parts = {}
    previous_claims = {}
    for (kind, slug, version), values in sorted(releases.items()):
        # The entire history is signed. A client may need a previous, still compatible revision.
        *row_values, claim_set = values
        parts = set(row_values[4].split(","))
        check(previous_parts.get((kind, slug), set()) <= parts, "incomplete device upgrade")
        if kind == "controllers":
            check(previous_claims.get((kind, slug), set()) <= claim_set, "incomplete device upgrade")
            previous_claims[kind, slug] = claim_set
        previous_parts[kind, slug] = parts
        rows.append("\t".join(map(str, (kind, slug, version, *row_values))))
    body = ("\n".join(rows) + "\n").encode()
    check(len(body) + 157 <= MAX_CATALOG, "catalog too large")
    if key:
        data = seal(body, key)
        for path, profile in pending.items():
            write(path, profile)
        write(INDEX, data)
    return body


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sign", type=Path, metavar="PRIVATE_KEY")
    parser.add_argument("--serial", type=int)
    args = parser.parse_args()
    if args.sign:
        check(args.sign.resolve() != ROOT and ROOT not in args.sign.resolve().parents,
              "keep signing keys outside the repository")
        check(args.serial, "supply catalog serial")
        build(args.serial, args.sign)
    else:
        check(not args.serial, "--serial requires --sign")
    current = unpack(INDEX.read_bytes(), b"CTPE-CATALOG/2\t")
    prior = int(current.splitlines()[0].split(b"\t")[1])
    check(build(prior) == current, "stale catalog")
    print("Verified catalog", prior, "and all signed profiles")


if __name__ == "__main__":
    main()

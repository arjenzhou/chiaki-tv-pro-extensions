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
INDEX = ROOT / "catalog.v1"
PUBLIC = ROOT / "catalog-public.pem"
SCHEMAS = {
    "controllers": ("native-pad", "models"),
    "remotes": ("keyboard-dpad", "name vid pid axis keys"),
    "pointers": ("internal-pointer", "name vid pid sources"),
    "network": ("direct-listen", "api brand model device board hardware soc firmware mhz"),
}
SLUG = r"[a-z][a-z0-9]*(?:-[a-z0-9]+)*"
MAX_NUMBER = 999999


def check(condition, message):
    if not condition:
        raise ValueError(str(message))


def valid_number(n):
    return re.fullmatch(r"[1-9][0-9]{0,5}", n) is not None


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
    check(set(attrs) == {"id", "recipe", *fields.split()} and attrs["recipe"] == recipe, path)
    check(re.fullmatch(r"[a-z][a-z0-9.-]{0,63}", attrs["id"]), path)
    if kind in ("remotes", "pointers"):
        check(all(re.fullmatch(r"[0-9a-f]{4}", attrs[k]) for k in ("vid", "pid")), path)
    if kind == "pointers":
        check(attrs["sources"] == "mouse,relative,relative-touchpad", path)
    elif kind == "remotes":
        check("0000" not in (attrs["vid"], attrs["pid"]) and attrs["axis"] == "32", path)
        codes = set()
        for mapping in attrs["keys"].split(","):
            code, action = mapping.split(":")
            check(valid_number(code) and int(code) <= 767 and code not in codes, path)
            codes.add(code)
            check(action in ("BACK", "MENU", "CONFIRM", "LEFT", "RIGHT", "UP", "DOWN"), path)
        check(len(codes) <= 12, path)
    elif kind == "network":
        lo, hi = attrs["mhz"].split("-")
        check(valid_number(attrs["api"]) and 33 <= int(attrs["api"]) <= 99, path)
        check(valid_number(lo) and valid_number(hi) and 5150 <= int(lo) <= int(hi) <= 5895, path)
        check(all(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9 ._()+-]{0,63}", v)
                  and v.lower() != "unknown" for v in attrs.values()), path)
    else:
        models = attrs["models"].split(",")
        check(len(set(models)) == len(models) <= 8 and
              all(len(s) <= 40 and re.fullmatch(SLUG, s) for s in models), path)
    return kind, slug, int(revision), title, attrs["id"]


def sha(data):
    return hashlib.sha256(data).hexdigest()


def unpack(data, tag):
    check(len(data) <= 16384, "file too long")
    heading, body = data.split(b"\n", 1)
    check(re.fullmatch(rb"p256-sha256 [a-f0-9]{16,144}", heading), tag)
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
    versions = {}
    for line in index.decode("ascii").splitlines()[1:]:
        kind, slug, revision, _, size, digest = line.split("\t")
        check(kind in SCHEMAS and re.fullmatch(SLUG, slug) and valid_number(revision), "invalid index")
        file = ROOT / kind / slug / revision / "profile.ctp"
        check(file.is_file() and file.resolve() == file, f"missing published file: {file}")
        data = file.read_bytes()
        check(len(data) == int(size) and sha(data) == digest, f"publish a new revision: {file}")
        versions[kind, slug] = int(revision)
    return versions


def build(serial, key=None):
    check(1 <= serial <= MAX_NUMBER, "serial")
    newest, ids, rules = {}, {}, {}
    prior = {}
    if key and INDEX.exists():
        old = unpack(INDEX.read_bytes(), b"CTPE-CATALOG/1\t")
        check(serial > int(old.splitlines()[0].split(b"\t")[1]), "increase catalog serial")
        prior = published_versions(old)
    pending = {}
    for path in sorted(ROOT.rglob("*.ctp")):
        check(not path.is_symlink() and path.resolve() == path, "symbolic link")
        data = path.read_bytes()
        if data.startswith(b"CTPE/1\t") and key:
            kind, slug, revision, _, _ = parse(data, path.relative_to(ROOT))
            check(revision > prior.get((kind, slug), 0), "increase profile revision")
            data = seal(data, key)
            pending[path] = data
        body = unpack(data, b"CTPE/1\t")
        kind, slug, revision, title, rule = parse(body, path.relative_to(ROOT))
        name = (kind, slug)
        check(ids.setdefault(rule, name) == name, "conflicting rule id")
        check(rules.setdefault(name, rule) == rule, "changed rule id")
        if name not in newest or newest[name][0] < revision:
            newest[name] = (revision, title, len(data), sha(data))
    check(0 < len(newest) <= 64, "invalid number of extensions")
    rows = ["CTPE-CATALOG/1\t" + str(serial)]
    for name, values in sorted(newest.items()):
        rows.append("\t".join(map(str, (*name, *values))))
    body = ("\n".join(rows) + "\n").encode()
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
    current = unpack(INDEX.read_bytes(), b"CTPE-CATALOG/1\t")
    prior = int(current.splitlines()[0].split(b"\t")[1])
    check(build(prior) == current, "stale catalog")
    print("Verified catalog", prior, "and all signed profiles")


if __name__ == "__main__":
    main()

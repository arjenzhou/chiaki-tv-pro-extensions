"""Public guides must not contain device identifiers or actual network endpoints."""
from pathlib import Path
import re
import subprocess
import unittest
from urllib.parse import unquote

ROOT = Path(__file__).resolve().parents[1]
IDENTIFIER = re.compile(
    r"(?<![\da-f])(?:[\da-f]{2}[:-]){5}[\da-f]{2}(?![\da-f])"
    r"|(?<![\da-f])(?:[\da-f]{4}\.){2}[\da-f]{4}(?![\da-f])"
    r"|(?<![\da-f])[\da-f]{12}(?![\da-f])"
    r"|(?<!\w)(?:\d{1,3}\.){3}\d{1,3}(?!\w)"
    r"|(?<![\da-f])(?:[\da-f]{1,4}:){3,}[\da-f:]+"
    r"|\b[\da-f]{4}:[\da-f]{4}\b|\bPS[45]-\d{2,}\b"
    r"|(?:ssid|bssid|host_?id|serial(?:number)?)\s*[:=]\s*\S+",
    re.IGNORECASE | re.ASCII,
)


class PrivacyTest(unittest.TestCase):
    def test_guides_do_not_copy_device_or_network_identifiers(self):
        guides = subprocess.check_output(["git","ls-files","-z","*.md","*.mdx","*.rst"],
                                         cwd=ROOT).decode().split("\0")
        for path in filter(None, guides):
            for number, line in enumerate((ROOT / path).read_text(encoding="utf-8").splitlines(), 1):
                if IDENTIFIER.search(unquote(line)):
                    self.fail(f"Remove identifying example in {path} line {number}")

    def test_identifiers_are_detected_without_printing_the_value(self):
        pairs = [f"{n:02x}" for n in range(6)]
        for text in [joiner.join(pairs) for joiner in ("", "-", ":")] + [
                ".".join(str(n) for n in range(4)), ":".join(["abcd"]*8)]:
            self.assertTrue(IDENTIFIER.search(text) is not None)
        self.assertIsNone(IDENTIFIER.search("https://example.org/commit/"+"f"*40))

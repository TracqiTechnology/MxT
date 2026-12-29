"""Fetch public issue #89/#93 fixtures, preserving upstream bytes and verifying SHA-256."""
import hashlib
import http.client
import json
from pathlib import Path
import sys
import time
import urllib.error
import urllib.request

RETRY_DELAYS_S = (5, 15, 30)


def download(url):
    """The bytes at [url]; a server or connection fault is tried again, a refused request (4xx) is not."""
    for delay in (*RETRY_DELAYS_S, None):
        try:
            with urllib.request.urlopen(url, timeout=90) as response:
                return response.read()
        except (OSError, http.client.HTTPException) as fault:
            refused = isinstance(fault, urllib.error.HTTPError) and fault.code < 500 and fault.code != 429
            if refused or delay is None:
                raise
            print(f"{fault}; trying again in {delay} s", file=sys.stderr)
            time.sleep(delay)


root = Path(sys.argv[1] if len(sys.argv) > 1 else "build/contributed-fixtures")
for item in json.loads(Path(__file__).with_name("contributed.json").read_text()):
    target = root / item["path"]
    if target.exists() and hashlib.sha256(target.read_bytes()).hexdigest() == item["sha256"]:
        continue
    content = download(item["url"])
    if hashlib.sha256(content).hexdigest() != item["sha256"]:
        raise ValueError(f"Fixture hash mismatch: {item['path']}")
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(content)
    print(f"Verified {item['path']}")

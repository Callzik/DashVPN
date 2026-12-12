"""Rebuild both bundled filters with the pinned sing-box CLI. Run from repository root."""
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import sys
import tarfile
import tempfile
from urllib.request import urlopen

REV = "51adeaf86cb21c3a32963d9f4a42e2e3d29f7f9c"
SHA = "8343ca6ca1d96d4d8feedb23047b7a0bc737f729f6ace93db50373b49505bc68"
source = f"https://codeload.github.com/v2fly/domain-list-community/tar.gz/{REV}"
binary = sys.argv[1]
version = re.search(r"^SING_BOX_VERSION=(.+)$", Path("versions.env").read_text(), re.M)[1]
if subprocess.check_output([binary, "version"], text=True).splitlines()[0] != "sing-box version " + version:
    raise SystemExit("Use sing-box " + version)

with urlopen(source, timeout=60) as response:
    archive = response.read()
if hashlib.sha256(archive).hexdigest() != SHA:
    raise SystemExit("Unexpected domain list archive")
files = {}
with tarfile.open(fileobj=io.BytesIO(archive)) as tar:
    for member in tar:
        if member.isfile():
            files[member.name.split("/", 1)[1]] = tar.extractfile(member).read().decode()

# Take explicit domain entries only. Never expand an @ads include into
# the whole provider list or treat a full hostname as a suffix.
suffix, exact = set(), set()
def collect(name, ads_only=False):
    for line in files["data/" + name].splitlines():
        parts = line.partition("#")[0].lower().split()
        if not parts or (ads_only and "@ads" not in parts[1:]):
            continue
        entry = parts[0]
        if entry.startswith("include:"):
            if not ads_only:
                collect(entry[8:], "@ads" in parts[1:])
            continue
        host = entry.removeprefix("full:").removeprefix("domain:")
        if re.fullmatch(r"[a-z0-9-]+(?:\.[a-z0-9-]+)+", host):
            (exact if entry.startswith("full:") else suffix).add(host)

collect("category-ads")
for host in ["google.com", "yandex.ru", "github.com", "www.gstatic.com", "cp.cloudflare.com"]:
    if host in exact or any(host == d or host.endswith("." + d) for d in suffix):
        raise SystemExit("Unexpected match for " + host)
if not {"doubleclick.net", "google-analytics.com", "mc.yandex.ru"} <= suffix:
    raise SystemExit("Expected ads and analytics entries missing")
rules = {"version": 3, "rules": [{"domain_suffix": sorted(suffix), "domain": sorted(exact)}]}
with tempfile.TemporaryDirectory() as tmp:
    src = Path(tmp) / "ads.json"
    src.write_text(json.dumps(rules))
    subprocess.run([binary, "rule-set", "compile", str(src)], check=True)
    data = src.with_suffix(".srs").read_bytes()
    for folder in ("assets/rules", "windows/assets/rules"):
        (Path(folder) / "ads.srs").write_bytes(data)
notice = f"DNS filter derived from https://github.com/v2fly/domain-list-community/tree/{REV}\n\n"
for folder in ("assets", "windows/ui"):
    (Path(folder) / "DNS-LICENSE.txt").write_text(notice + files["LICENSE"])
print(len(suffix), "suffixes,", len(exact), "exact hosts")

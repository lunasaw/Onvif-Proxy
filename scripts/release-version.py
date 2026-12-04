"""Validate and align the three release POMs; never write the version back to master."""
import argparse
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
VERSION = re.compile(r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)")
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--run-number", type=int)
parser.add_argument("--version")
options = parser.parse_args()

files = [ROOT / path for path in ("pom.xml", "onvif-client/pom.xml", "onvif-server/pom.xml")]
sources = [path.read_text() for path in files]
coordinate = r"(<artifactId>onvif-proxy</artifactId>\s*<version>)([^<]+)(</version>)"
matches = [re.search(coordinate, source) for source in sources]
if not all(matches) or len({m[2] for m in matches}) != 1:
    parser.error("Parent and child POM coordinates must match")
seed = matches[0][2].removesuffix("-SNAPSHOT")
if not VERSION.fullmatch(seed):
    parser.error("Invalid snapshot version")
if options.version:
    target = options.version
else:
    if options.run_number is None or options.run_number < 1:
        parser.error("--run-number must be positive")
    major, minor, patch = map(int, seed.split("."))
    target = f"{major}.{minor}.{patch + options.run_number - 1}"
if not VERSION.fullmatch(target):
    parser.error("Release must be a numeric major.minor.patch")
for path, source in zip(files, sources):
    path.write_text(re.sub(coordinate, lambda m: m[1] + target + m[3], source, count=1))
print(target)

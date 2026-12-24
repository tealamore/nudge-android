#!/usr/bin/env python3
"""Looks up every library the app ships with in OSV, the public list of known security holes.

    ./gradlew :app:dependencies --configuration releaseRuntimeClasspath > deps.txt
    python3 tools/check_known_holes.py deps.txt

Only public library names and versions are sent.
"""
import json
import re
import sys
import urllib.request

found = set()
for line in open(sys.argv[1], encoding="utf-8"):
    match = re.search(r"[+\\]--- ([\w.\-]+):([\w.\-]+)(?::([\w.\-]+))?(?: -> ([\w.\-]+))?", line)
    if match and (match.group(4) or match.group(3)):
        found.add((f"{match.group(1)}:{match.group(2)}", match.group(4) or match.group(3)))
if len(found) < 10:
    sys.exit(f"Only {len(found)} libraries found, so the list wasn't read right.")

libraries = sorted(found)
request = urllib.request.Request(
    "https://api.osv.dev/v1/querybatch",
    data=json.dumps({"queries": [
        {"package": {"ecosystem": "Maven", "name": name}, "version": version} for name, version in libraries
    ]}).encode(),
    headers={"Content-Type": "application/json"},
)
results = json.load(urllib.request.urlopen(request, timeout=60))["results"]
bad = [(library, [v["id"] for v in result["vulns"]]) for library, result in zip(libraries, results) if result.get("vulns")]
print(f"Checked {len(libraries)} libraries.")
for (name, version), holes in bad:
    print(f"{name} {version}: {', '.join(holes)}")
sys.exit(1 if bad else 0)

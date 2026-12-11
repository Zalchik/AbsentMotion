#!/usr/bin/env python3
# Builds shared/assets/effects/alight-export.json: the property types Alight Motion saves for each of its effects
# (read from the Alight projects in testdata) and how well each Alight effect matches ours (tools/alight_compat.json).
# AlightExport uses it to write effects back the way Alight saves them.
import glob
import json
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "shared/assets/effects/alight-export.json"
RANK = {"same": 0, "close": 1, "unmeasured": 2, "similar": 3}

types = {}
for path in sorted(glob.glob(str(ROOT / "testdata/**/*.xml"), recursive=True)):
    try:
        tree = ET.parse(path)
    except ET.ParseError:
        continue
    if not (tree.getroot().get("am") or "").startswith("com.alightcreative"):
        continue
    for effect in tree.iter("effect"):
        fx = effect.get("id", "")
        if not fx.startswith("com.alightcreative"):
            continue
        known = types.setdefault(fx, {})
        for prop in effect.findall("property"):
            if prop.get("name") and prop.get("type"):
                known.setdefault(prop.get("name"), prop.get("type"))

foreign = json.loads((ROOT / "shared/assets/effects/foreign.json").read_text(encoding="utf-8"))
match = {}
for row in json.loads((ROOT / "tools/alight_compat.json").read_text(encoding="utf-8")):
    if row.get("measured") in RANK:
        for prefix in ("com.alightcreative.effects.", "com.alightcreative.effect.", "com.alightcreative."):
            if prefix + row["id"] in foreign:
                match.setdefault(prefix + row["id"], {"rank": RANK[row["measured"]], "current": row["name"][:1].isupper()})

OUT.write_text(json.dumps({"types": dict(sorted(types.items())), "match": dict(sorted(match.items()))}, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
print(len(types), "effects with types,", len(match), "with a match")

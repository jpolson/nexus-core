#!/usr/bin/env python3
import json
import sys

args = json.load(sys.stdin)
text = str(args.get("text", ""))
needle = str(args.get("contains", "")).lower()
kept = [line for line in text.splitlines() if needle in line.lower()]
json.dump({"count": len(kept), "lines": kept}, sys.stdout)

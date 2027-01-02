#!/usr/bin/env python3
import json
import sys

args = json.load(sys.stdin)
document = args.get("document", "")
path = str(args.get("path", "")).strip()
data = json.loads(document) if isinstance(document, str) else document
current = data
if path:
    for part in path.split("."):
        if isinstance(current, list) and part.isdigit():
            current = current[int(part)]
        elif isinstance(current, dict):
            current = current[part]
        else:
            raise KeyError(path)
json.dump({"path": path, "value": current}, sys.stdout)

#!/usr/bin/env python3
import hashlib
import json
import sys

args = json.load(sys.stdin)
text = str(args.get("text", ""))
digest = hashlib.sha256(text.encode("utf-8")).hexdigest()
json.dump({"sha256": digest}, sys.stdout)

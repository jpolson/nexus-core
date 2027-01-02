#!/usr/bin/env python3
import json
import sys

args = json.load(sys.stdin)
text = str(args.get("text", ""))
lines = text.splitlines()
words = text.split()
json.dump(
    {
        "chars": len(text),
        "words": len(words),
        "lines": len(lines) if text else 0,
    },
    sys.stdout,
)

#!/usr/bin/env python3
import json
import sys
from datetime import datetime, timezone

json.load(sys.stdin)
now = datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")
json.dump({"utc": now}, sys.stdout)

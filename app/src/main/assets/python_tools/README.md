# NEXUS CORE Python tool scripts

Local-first script repo. Each catalogued script becomes an MCP tool named `py_*`.
The orchestrator still sends every call through the existing firewall before execution.

## Layout

```
python_tools/
  README.md
  catalog.json
  scripts/
    text_stats.py
    json_extract.py
    sha256_text.py
    utc_now.py
    line_filter.py
```

On device the APK seeds this tree into `filesDir/python_tools/`. Add a script by:

1. Dropping `scripts/<name>.py` into that folder (or into this asset tree before a rebuild).
2. Adding a `catalog.json` entry with `name` (`py_...`), `script` (`scripts/<name>.py`), `description`, `parameters`, and `riskTier`.
3. Refreshing the MCP mesh (app restart or mesh refresh).

## Script contract

- Read one JSON object from stdin (the tool arguments).
- Write the result to stdout. JSON is preferred.
- Exit `0` on success. Non-zero is a tool error.
- Stay inside the script's own process. Do not assume network or extra packages.

## Runtime order

1. Local `python3` if the process can start it.
2. Otherwise Omalauncher Arch proot `python3` through the signed loopback bridge.

`riskTier` defaults to `READ_ONLY` (`AUTO_ALLOW`). Use `LOCAL_MUTATION` or higher when a script writes or leaves the device.

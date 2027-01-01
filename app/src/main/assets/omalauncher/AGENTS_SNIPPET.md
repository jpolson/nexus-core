# NEXUS // CORE — Omalauncher Arch Linux Agent Integration

Add this block to `~/.config/omalauncher/AGENTS.md` so **Claude Code**, **Codex CLI**, and **OpenCode** running inside proot Arch Linux ARM can inspect Pixel 11 state, invoke Android tools, and offload fast local inference to Gemini Nano 4 over `127.0.0.1:8765`.

## Reverse Phone MCP Server (`http://127.0.0.1:8765/mcp`)

- **Transport**: MCP Streamable-HTTP (`2025-06-18`, JSON-RPC 2.0)
- **Authentication**: Mandatory `Authorization: Bearer <TOKEN>` (copy from NEXUS Deck `03 // MSH`)
- **Security**: Never send a browser `Origin` header (`403 Forbidden`).

### Example: Claude Code / OpenCode / Codex MCP Config

```json
{
  "mcpServers": {
    "nexus-phone": {
      "type": "http",
      "url": "http://127.0.0.1:8765/mcp",
      "headers": {
        "Authorization": "Bearer <NEXUS_REVERSE_MCP_TOKEN>"
      }
    }
  }
}
```

### Example: Direct `curl` Health & Local Nano 4 Inference

```bash
export NEXUS_TOKEN="<NEXUS_REVERSE_MCP_TOKEN>"

# 1. Check Reverse MCP & Pixel 11 NPU status
curl -sS http://127.0.0.1:8765/status \
  -H "Authorization: Bearer ${NEXUS_TOKEN}" | jq .

# 2. List phone & mesh tools
curl -sS -X POST http://127.0.0.1:8765/mcp \
  -H "Authorization: Bearer ${NEXUS_TOKEN}" \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}' | jq .

# 3. Run local Pixel 11 Gemini Nano 4 prompt
curl -sS -X POST http://127.0.0.1:8765/mcp \
  -H "Authorization: Bearer ${NEXUS_TOKEN}" \
  -H "Content-Type: application/json" \
  -d '{
    "jsonrpc":"2.0",
    "id":2,
    "method":"tools/call",
    "params":{
      "name":"pixel_aicore_prompt",
      "arguments":{"prompt":"Summarize git diff risks in 3 bullet points."}
    }
  }' | jq .
```

### Starting the Arch Loopback Daemon (`127.0.0.1:8766`)

```bash
mkdir -p ~/.config/omalauncher
cp ~/Downloads/nexuscore/nexus-arch-daemon.py ~/.config/omalauncher/
printf '%s' '<ARCH_HMAC_SECRET>' > ~/.config/omalauncher/nexus_hmac.secret
chmod 600 ~/.config/omalauncher/nexus_hmac.secret
python3 ~/.config/omalauncher/nexus-arch-daemon.py --port 8766
```

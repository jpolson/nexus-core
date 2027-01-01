#!/usr/bin/env python3
"""
NEXUS // CORE — Omalauncher proot Arch Linux Bridge Daemon (127.0.0.1:8766)

Standalone Python 3 stdlib HTTP server:
  - Binds strictly to 127.0.0.1:8766
  - Rejects ANY request containing a browser `Origin` header (403 Forbidden)
  - Verifies HMAC-SHA256 `X-Nexus-Signature` over `<timestamp>.<nonce>.<body>`
  - Protects against replay via timestamp window (+/- 120s) + bounded nonce cache
  - Executes bash commands, pacman queries, omalauncher CLI calls, and stdio MCP servers
"""

import argparse
import collections
import hashlib
import hmac
import http.server
import json
import os
import shlex
import subprocess
import sys
import threading
import time

VERSION = "1.0.0"
DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 8766
MAX_BODY_BYTES = 1024 * 1024
MAX_OUTPUT_CHARS = 32768
REPLAY_WINDOW_SEC = 120.0
NONCE_CACHE_MAX = 2048


class NonceReplayGuard:
    def __init__(self, max_entries: int = NONCE_CACHE_MAX, ttl_sec: float = REPLAY_WINDOW_SEC * 2):
        self._lock = threading.Lock()
        self._cache = collections.OrderedDict()
        self._max_entries = max_entries
        self._ttl_sec = ttl_sec

    def check_and_record(self, nonce: str, now_sec: float) -> bool:
        if not nonce or len(nonce) < 8 or len(nonce) > 128:
            return False
        with self._lock:
            cutoff = now_sec - self._ttl_sec
            while self._cache:
                oldest_k, oldest_ts = next(iter(self._cache.items()))
                if oldest_ts < cutoff or len(self._cache) >= self._max_entries:
                    self._cache.popitem(last=False)
                else:
                    break
            if nonce in self._cache:
                return False
            self._cache[nonce] = now_sec
            return True


class StdioMcpWorker:
    """Manages a child stdio MCP server process speaking newline-delimited JSON-RPC 2.0."""

    def __init__(self, server_cmd: str):
        self.server_cmd = server_cmd
        self._lock = threading.Lock()
        self._next_id = 1
        argv = shlex.split(server_cmd)
        self.proc = subprocess.Popen(
            argv,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            bufsize=1,
        )
        self._initialize()

    def is_alive(self) -> bool:
        return self.proc.poll() is None

    def _next_req_id(self) -> int:
        rid = self._next_id
        self._next_id += 1
        return rid

    def _send_rpc(self, method: str, params: dict, timeout_sec: float = 20.0) -> dict:
        if not self.is_alive():
            raise RuntimeError(f"stdio MCP process exited ({self.proc.returncode})")
        req_id = self._next_req_id()
        payload = json.dumps({"jsonrpc": "2.0", "id": req_id, "method": method, "params": params})
        assert self.proc.stdin is not None and self.proc.stdout is not None
        self.proc.stdin.write(payload + "\n")
        self.proc.stdin.flush()

        deadline = time.monotonic() + timeout_sec
        while time.monotonic() < deadline:
            line = self.proc.stdout.readline()
            if not line:
                raise RuntimeError("EOF from stdio MCP server")
            line = line.strip()
            if not line:
                continue
            try:
                msg = json.loads(line)
            except json.JSONDecodeError:
                continue
            if msg.get("id") == req_id:
                return msg
        raise TimeoutError(f"Timed out waiting for stdio MCP response to {method}")

    def _send_notification(self, method: str, params: dict) -> None:
        if not self.is_alive() or self.proc.stdin is None:
            return
        payload = json.dumps({"jsonrpc": "2.0", "method": method, "params": params})
        self.proc.stdin.write(payload + "\n")
        self.proc.stdin.flush()

    def _initialize(self) -> None:
        with self._lock:
            self._send_rpc(
                "initialize",
                {
                    "protocolVersion": "2025-06-18",
                    "capabilities": {},
                    "clientInfo": {"name": "nexus-arch-daemon", "version": VERSION},
                },
            )
            self._send_notification("notifications/initialized", {})

    def call_tool(self, tool_name: str, arguments: dict) -> dict:
        with self._lock:
            if tool_name == "__list_tools__":
                return self._send_rpc("tools/list", {})
            return self._send_rpc("tools/call", {"name": tool_name, "arguments": arguments or {}})


class StdioMcpPool:
    def __init__(self):
        self._lock = threading.Lock()
        self._workers: dict[str, StdioMcpWorker] = {}

    def get_or_spawn(self, server_cmd: str) -> StdioMcpWorker:
        with self._lock:
            worker = self._workers.get(server_cmd)
            if worker is None or not worker.is_alive():
                worker = StdioMcpWorker(server_cmd)
                self._workers[server_cmd] = worker
            return worker

    def list_active(self) -> list[dict]:
        with self._lock:
            return [
                {"command": cmd, "pid": w.proc.pid, "alive": w.is_alive()}
                for cmd, w in self._workers.items()
            ]


def run_shell(command: str, cwd: str | None = None, timeout: int = 30) -> dict:
    if not command.strip():
        return {"ok": False, "exit_code": 1, "stdout": "", "stderr": "Empty command"}
    work_dir = os.path.expanduser(cwd) if cwd else os.path.expanduser("~")
    if not os.path.isdir(work_dir):
        work_dir = os.path.expanduser("~")
    try:
        proc = subprocess.run(
            ["bash", "-lc", command],
            cwd=work_dir,
            capture_output=True,
            text=True,
            timeout=max(1, min(timeout, 120)),
        )
        return {
            "ok": proc.returncode == 0,
            "exit_code": proc.returncode,
            "stdout": proc.stdout[:MAX_OUTPUT_CHARS],
            "stderr": proc.stderr[:MAX_OUTPUT_CHARS],
        }
    except subprocess.TimeoutExpired:
        return {"ok": False, "exit_code": 124, "stdout": "", "stderr": f"Timed out after {timeout}s"}
    except Exception as exc:
        return {"ok": False, "exit_code": -1, "stdout": "", "stderr": str(exc)}


def make_handler(secret: str, replay_guard: NonceReplayGuard, mcp_pool: StdioMcpPool):
    class NexusArchHandler(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt: str, *args) -> None:
            sys.stderr.write(f"[nexus-arch-daemon] {fmt % args}\n")

        def _send_json(self, status: int, obj: dict) -> None:
            raw = json.dumps(obj).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(raw)

        def _verify_and_read_body(self) -> tuple[bool, dict]:
            # P0 #4: Reject any browser Origin header (DNS-rebinding defense)
            if self.headers.get("Origin") is not None:
                self._send_json(403, {"ok": False, "error": "Origin header rejected"})
                return False, {}

            ts_raw = self.headers.get("X-Nexus-Timestamp", "").strip()
            nonce = self.headers.get("X-Nexus-Nonce", "").strip()
            sig = self.headers.get("X-Nexus-Signature", "").strip().lower()

            if not ts_raw or not nonce or not sig:
                self._send_json(403, {"ok": False, "error": "Missing HMAC auth headers"})
                return False, {}

            try:
                ts_val = float(ts_raw)
                # Accept epoch milliseconds (Android) or epoch seconds
                ts_sec = ts_val / 1000.0 if ts_val > 1e11 else ts_val
            except ValueError:
                self._send_json(403, {"ok": False, "error": "Invalid X-Nexus-Timestamp"})
                return False, {}

            now_sec = time.time()
            if abs(now_sec - ts_sec) > REPLAY_WINDOW_SEC:
                self._send_json(403, {"ok": False, "error": "Timestamp outside replay window"})
                return False, {}

            length = int(self.headers.get("Content-Length", "0") or "0")
            if length < 0 or length > MAX_BODY_BYTES:
                self._send_json(413, {"ok": False, "error": "Payload too large"})
                return False, {}
            body_bytes = self.rfile.read(length) if length > 0 else b""
            body_str = body_bytes.decode("utf-8", errors="replace")

            canonical = f"{ts_raw}.{nonce}.{body_str}".encode("utf-8")
            expected = hmac.new(secret.encode("utf-8"), canonical, hashlib.sha256).hexdigest().lower()
            if not hmac.compare_digest(expected, sig):
                self._send_json(403, {"ok": False, "error": "Invalid HMAC signature"})
                return False, {}

            if not replay_guard.check_and_record(nonce, now_sec):
                self._send_json(403, {"ok": False, "error": "Nonce replayed or invalid"})
                return False, {}

            if not body_str.strip():
                return True, {}
            try:
                parsed = json.loads(body_str)
                return True, parsed if isinstance(parsed, dict) else {}
            except json.JSONDecodeError:
                self._send_json(400, {"ok": False, "error": "Invalid JSON body"})
                return False, {}

        def do_GET(self) -> None:
            ok, _ = self._verify_and_read_body()
            if not ok:
                return
            if self.path in ("/health", "/ping"):
                uname = " ".join(os.uname())
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "version": VERSION,
                        "uname": uname,
                        "stdio_workers": mcp_pool.list_active(),
                    },
                )
            else:
                self._send_json(404, {"ok": False, "error": f"Unknown path: {self.path}"})

        def do_POST(self) -> None:
            ok, data = self._verify_and_read_body()
            if not ok:
                return

            if self.path == "/ping":
                uname = " ".join(os.uname())
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "version": VERSION,
                        "uname": uname,
                        "stdio_workers": mcp_pool.list_active(),
                    },
                )
            elif self.path == "/exec":
                cmd = str(data.get("command", ""))
                cwd = data.get("cwd")
                timeout = int(data.get("timeout", 30))
                self._send_json(200, run_shell(cmd, cwd=cwd, timeout=timeout))
            elif self.path == "/pacman":
                query = str(data.get("query", "")).strip()
                cmd = f"pacman -Qs {shlex.quote(query)}" if query else "pacman -Q | head -n 120"
                self._send_json(200, run_shell(cmd, timeout=20))
            elif self.path == "/omalauncher":
                raw_args = str(data.get("args", "")).strip()
                tokens = shlex.split(raw_args) if raw_args else ["--help"]
                quoted = " ".join(shlex.quote(t) for t in tokens)
                self._send_json(200, run_shell(f"omalauncher {quoted}", timeout=20))
            elif self.path == "/mcp-stdio/list":
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "exit_code": 0,
                        "stdout": json.dumps({"servers": mcp_pool.list_active()}, indent=2),
                    },
                )
            elif self.path == "/mcp-stdio":
                server_cmd = str(data.get("server_command", "")).strip()
                tool_name = str(data.get("tool_name", "")).strip() or "__list_tools__"
                arguments = data.get("arguments", {})
                if not server_cmd:
                    self._send_json(400, {"ok": False, "exit_code": 1, "stderr": "Missing server_command"})
                    return
                try:
                    worker = mcp_pool.get_or_spawn(server_cmd)
                    resp = worker.call_tool(tool_name, arguments if isinstance(arguments, dict) else {})
                    self._send_json(
                        200,
                        {
                            "ok": "error" not in resp,
                            "exit_code": 0 if "error" not in resp else 1,
                            "stdout": json.dumps(resp.get("result", resp), ensure_ascii=False),
                            "stderr": json.dumps(resp.get("error", "")) if "error" in resp else "",
                        },
                    )
                except Exception as exc:
                    self._send_json(200, {"ok": False, "exit_code": 1, "stdout": "", "stderr": str(exc)})
            else:
                self._send_json(404, {"ok": False, "error": f"Unknown path: {self.path}"})

    return NexusArchHandler


def resolve_secret(cli_secret: str | None) -> str:
    if cli_secret:
        return cli_secret.strip()
    env_secret = os.environ.get("NEXUS_ARCH_HMAC_SECRET", "").strip()
    if env_secret:
        return env_secret
    secret_file = os.path.expanduser("~/.config/omalauncher/nexus_hmac.secret")
    if os.path.isfile(secret_file):
        with open(secret_file, "r", encoding="utf-8") as fh:
            return fh.read().strip()
    sys.stderr.write(
        "ERROR: No HMAC secret provided.\n"
        "Set NEXUS_ARCH_HMAC_SECRET, pass --secret <HEX>, or save to ~/.config/omalauncher/nexus_hmac.secret\n"
    )
    sys.exit(2)


def main() -> None:
    parser = argparse.ArgumentParser(description="NEXUS // CORE Omalauncher Arch proot bridge daemon")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help="Loopback TCP port (default: 8766)")
    parser.add_argument("--secret", type=str, default=None, help="HMAC-SHA256 shared secret from NEXUS MSH deck")
    args = parser.parse_args()

    secret = resolve_secret(args.secret)
    replay_guard = NonceReplayGuard()
    mcp_pool = StdioMcpPool()
    handler_cls = make_handler(secret, replay_guard, mcp_pool)

    # Strict loopback binding (P0 #4)
    server = http.server.ThreadingHTTPServer((DEFAULT_HOST, args.port), handler_cls)
    sys.stdout.write(f"NEXUS Arch bridge listening strictly on http://{DEFAULT_HOST}:{args.port}\n")
    sys.stdout.flush()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        server.shutdown()


if __name__ == "__main__":
    main()

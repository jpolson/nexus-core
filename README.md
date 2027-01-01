# NEXUS // CORE — Pixel 11 Local AI Core & 5-Layer MCP Tactical Harness

**NEXUS // CORE** (`dev.jpolson.nexuscore`) is a local-first, hardware-accelerated autonomous agent harness built specifically for **Pixel 11** (`compileSdk = 37`, `minSdk = 34`, **locked bootloader**). It pairs **Android AI Core (Gemini Nano 4)** on the Tensor NPU with smart privacy-gated escalation to **Cloud Gemini (`gemini-helium`, `gemini-4-neon`, `gemini-4-carbon`, `gemini-nano-banana-3`, `gemini-decision-2`)**, **Dual-Engine Voice-to-Voice** (100% offline local STT/TTS + **`gemini-live-duplex-1`** / **`gemini-live-1`** full-duplex AV), and a **5-Layer Unified Model Context Protocol (MCP) Mesh**—including first-class integration with **Omalauncher (`dev.omalauncher`) + proot Arch Linux ARM** and **Shizuku**.

---

## Core Architecture

### 1. Locked-Bootloader Pixel 11 AI Core Engine (`engine.aicore`)
- Direct NPU execution via **`com.google.mlkit:genai-prompt:1.0.0`** and **`com.google.mlkit:genai-schema:1.0.0`** (`ModelReleaseStage.PREVIEW` + `ModelPreference.FAST` for Gemini Nano 4 native `Feature.FUNCTION_CALLING`, with automatic fallback to `Generation.getClient()` + strict JSON-mode tool schemas).
- **4K Context Window Discipline**: Two-stage domain routing (`<= 8` compact macro-tools per turn), byte-stable `[SystemPrompt + Sorted Tool Schemas]` prefix for AICore **Prefix Cache** hits, `countTokens()` pre-flight gating, indexed UI tree compression, and `NanoForegroundGate` (`NanoHostActivity`) recovery from `BACKGROUND_USE_BLOCKED` (`E-AIC-07`).
- **Guarded Aircraft `LOCAL LOCK`**: Two-stage 3D mechanical flip-cover switch that hard-severs all cloud egress at the orchestrator level.

### 2. Cloud Gemini Interactions, Calibrated Routing & Multi-Provider Support (`engine.cloud`)
- **Gemini Interactions API (`v1beta`)**: Streaming SSE + multi-turn tool calling across `gemini-helium`, `gemini-4-neon`, `gemini-4-carbon`, and `gemini-nano-banana-3` (image generation & dense visual perception), plus **`gemini-decision-2`** (`POST /v1beta/decisions`) calibrated `noul` escalation scoring.
- **Reversible PII Redaction Proxy**: Tokenizes phone numbers, emails, API keys/JWTs, credit cards (Luhn-checked), SSNs, and Tailscale/LAN IPs (`[PII_PHONE_1]`, `[PII_EMAIL_1]`, etc.) before cloud escalation and rehydrates locally.
- **OpenAI-Compatible & Anthropic Multi-Provider**: Native streaming tool-call support for **xAI Grok**, **Anthropic**, **OpenRouter**, and local/Tailscale **Ollama / vLLM** (`http://127.0.0.1:11434/v1`).

### 3. 5-Layer Unified MCP Mesh (`mcp.*`, `bridge.*`)
1. **L1 — Built-in Native Phone MCP Pack**: 16 token-compact macro-tools wrapping **45+ Android capabilities**:
   - `screen` (`AccessibilityService` tree dump, find, click, type, scroll, gesture, global actions, 1-FPS screenshot — hardened with **Anti-Self-Approval** blocking gestures on `dev.jpolson.nexuscore` windows)
   - `pim` (Contacts, SMS read/send, Call Logs, Dialer, Calendar query/create)
   - `notif` (`NotificationListenerService` active list, inline `RemoteInput` reply, action click, dismiss)
   - `health` (`androidx.health.connect:connect-client:1.1.0` — Steps with Android 14+ SDK Ext 22 `DeviceDataSource` SPN deduping, Sleep Sessions, Heart Rate, Resting Heart Rate)
   - `device` (Battery/thermal headroom, GPS Location, Barometer/Light/Step sensors, Flashlight, Volume, Alarms/Timers, Clipboard, Settings)
   - `fs`, `apps`, `camera_snap`, `shizuku_shell`, `arch_linux`, `skill_ops`, `memory_ops`, `automation_ops`, `mcp_call`, `tool_search`, `escalate_to_cloud_model`
2. **L2 — Android 17 Native AppFunctions (`androidx.appfunctions:appfunctions:1.0.0`)**: Exposes `askLocalAiCore`, `saveMemoryNote`, and `listAgentSkills` via `@AppFunctionServiceEntryPoint` + discovers cross-app `AppFunctionManager` tools.
3. **L3 — Omalauncher + proot Arch Linux Bridge (`127.0.0.1:8766`)**: HMAC-SHA256 authenticated loopback bridge (`X-Nexus-Timestamp`, `X-Nexus-Nonce`, `X-Nexus-Signature`) to execute `bash`, `pacman`, `omalauncher` CLI subcommands, and proxy **any stdio MCP server** installed inside Arch Linux. Bundles one-tap export of `nexus-arch-daemon.py`, `nexuscore.owl` home widget, and `~/.config/omalauncher/AGENTS.md` instructions.
4. **L4 — Remote Streamable-HTTP / SSE MCP Client**: JSON-RPC 2.0 MCP client (`2025-06-18` Streamable-HTTP + SSE fallback).
5. **L5 — Reverse Phone MCP Server (`127.0.0.1:8765` / Tailscale)**: Embedded Ktor CIO Streamable-HTTP MCP server (hardened with constant-time Bearer auth even on loopback + browser `Origin` rejection against DNS-rebinding) so coding agents inside Omalauncher Arch Linux (`claude`, `codex`, `opencode`) or desktop machines over Tailscale can call Pixel 11 tools & local Gemini Nano 4 inference (`pixel_aicore_prompt`).

### 4. Dual-Engine Voice-to-Voice & Android System Entry Surfaces (`voice.*`, `service.*`)
- **Single-Owner `AudioCaptureHub` with Hardware AEC**: `VOICE_COMMUNICATION` 16 kHz mono PCM16, `MODE_IN_COMMUNICATION` + `setCommunicationDevice`, `AcousticEchoCanceler` + `NoiseSuppressor`, feeding on-device `SpeechRecognizer` via `RecognizerIntent.EXTRA_AUDIO_SOURCE` pipe for `<20 ms` VAD barge-in during local `TextToSpeech`.
- **Cloud `gemini-live-duplex-1` & `gemini-live-1`**: Live WebSocket audio + 1 FPS `<48 KiB` JPEG screen/camera vision + 3-row rolling captions (`YOU ›` / `LIVE ‹`) + bidirectional local Phone MCP tool execution.
- **System Surfaces**: Default Digital Assistant (`VoiceInteractionService` + mandatory `RecognitionService`), Floating Cyber-HUD Overlay Pill (`TYPE_ACCESSIBILITY_OVERLAY` / `TYPE_APPLICATION_OVERLAY`), Quick Settings Tile, and Share Sheet / `PROCESS_TEXT` ("NEXUS // EXECUTE") target.

---

## 6-Deck Tactical Neural OS Cockpit (`ui.*`)

Built on a 120 Hz Pixel 11 OLED design system (`#030508` Void, custom **AGSL `RuntimeShader` Plasma Orb** with Reinhard tonemapping & LTPO thermal throttling, `VibrationEffect.startComposition()` tactical haptics, bundled `Michroma` / `JetBrains Mono` / `IBM Plex Sans Condensed` typography, and opposing-corner chamfer geometry):

- **`01 // CMD`** — Scroll-collapsing AGSL Plasma Orb, guarded aircraft `LOCAL LOCK` switch, streaming write-head token feed, collapsible thought traces, syntax-highlighted tool cards, and 3-row rolling Duplex Live captions.
- **`02 // OPS`** — Pan/zoom Sugiyama-lite Execution DAG, parallel `SUB_AGENT_1..N` racks, mid-flight JSON argument editor, turn fork/retry, and 20-segment TPS meter.
- **`03 // MSH`** — 5-Layer MCP Patch Bay with rolling latency micro-oscilloscopes, pure-Kotlin ISO QR Reverse MCP card (`FLAG_SECURE` hold-to-reveal tokens), Omalauncher Arch Linux bundle exporter, Shizuku Restricted Settings unlocker, and Live Tool Test Bench.
- **`04 // SOL`** — Zero-GC Barnes-Hut force-directed **Soul Memory Constellation** (±6° gyroscope parallax + 128-dim hybrid vector/BM25 search) & Hermes-style self-evolving **`SKILL.md` Studio** with unified version diffing.
- **`05 // SRG`** — Stacked 4,096-token NPU budget bar, AICore Prefix Cache controls, sampling steppers, and surgical block-by-block context tape editor.
- **`06 // SHD`** — Per-tool Firewall Policy LED Matrix (`AUTO`, `ONCE`, `CONFIRM`, `BIOMETRIC` via `BiometricGateActivity`, `DRY-RUN`, `BLOCK`), prompt-injection **Taint Escalation**, live PII Redaction test bench, Keystore-HMAC hash-chained **Audit Log**, and Cron/Event Trigger builder.

---

## Quick Setup on Pixel 11

1. **Install APK**:
   ```bash
   adb install -r app/build/outputs/apk/release/app-release.apk
   ```
2. **Unlock Sideload Restricted Settings (Android 15–17)**:
   - Tap **`SYS INIT`** in the top bar -> either tap **`SHIZUKU UNLOCK`** (auto-runs `appops set dev.jpolson.nexuscore ACCESS_RESTRICTED_SETTINGS allow` via Shizuku Wireless ADB) OR tap **`APP INFO`** -> top-right `⋮` -> **Allow restricted settings**, then enable **NEXUS // CORE** in **Accessibility** and **Notification Access**.
3. **Omalauncher + proot Arch Linux Bridge**:
   - Open **`03 // MSH`** -> tap **`EXPORT ARCH DAEMON + .OWL WIDGET + AGENTS.MD`** (exports to `/sdcard/Download/nexus-omalauncher/`).
   - Inside Omalauncher's Arch Linux terminal:
     ```bash
     mkdir -p ~/.config/omalauncher
     cp ~/Downloads/nexus-arch-daemon.py ~/.config/omalauncher/
     NEXUS_ARCH_HMAC_SECRET="<paste secret from Deck 03>" python3 ~/.config/omalauncher/nexus-arch-daemon.py --port 8766 &
     ```

## Build from Source

Requires JDK 21 and Android SDK Platform 37.2 (`platforms;android-37.2`, `build-tools;37.0.0`):

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

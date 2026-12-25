# MC-Net-Router

[简体中文](README_zh.md)

A Windows-only Minecraft Java client mod that routes traffic on demand inside the game process, with no TUN device and no system-wide proxy changes. A single Forge JAR embeds the Rust sidecar `mc-net-router-core.exe`, which routes TCP/UDP connections by priority and mod tags to a direct connection or to one local SOCKS5 proxy client, while adding in-flow QoS throttling and low-latency socket tuning. No server-side deployment is required.

## Supported environment

- **Platform**: Windows x64 (`x86_64`) only. No 32-bit x86, Linux, or macOS client.
- **Game versions**: Minecraft Java Edition **1.20.1 and newer** (including 1.21.x and 26.x).
- **Loader**: **Minecraft Forge** only. NeoForge and Fabric are not supported.
- **Runtime**: client Java 17 or newer; mod bytecode is locked to `--release 17`.
- **Voice mods**: Simple Voice Chat is detected automatically. When present, non-loopback UDP voice datagrams are tunneled through MCNR `Mode = 0x02` frames; if the voice mod is absent or the sidecar is not ready, voice traffic keeps working directly.

## Installation

1. Download `mc-net-router-forge-<version>.jar` from the `mc-net-router-forge-windows` artifact of a successful CI run, or from a tagged GitHub Release.
2. Place the JAR into the `mods/` folder of your Minecraft directory.
3. Start the Forge client. On first launch, `mc-net-router.toml` is created in the game directory and the embedded sidecar is extracted to `<game dir>/.mcnr-cache/bin/<first 16 hex of sha256>/` (falling back to `%LOCALAPPDATA%\mc-net-router\bin\<hash>/`), which avoids file-lock conflicts when multiple instances run.
4. Dedicated servers skip initialization silently and produce no proxy behavior. On the client, if the sidecar fails to start or the handshake times out (>500 ms), traffic falls back to direct connections (**Fail-Open**) with a Chinese log warning.

> This mod does not install a TUN driver and does not modify system proxy settings. It only intercepts network entry points already used inside the game process: Forge client HTTP/Netty connections, Authlib authentication, optional OkHttp/Apache HttpClient, and Simple Voice Chat UDP.

## Routing configuration

The default configuration is generated on first launch. A typical single-proxy setup points both outbounds at one local SOCKS5 proxy client; leave an `address` empty to use direct connections:

```toml
[general]
fail_open = true
log_level = "info"
enabled = true

[qos]
p2_limit_kbps_when_p0_active = 2048
p3_limit_kbps_when_p0_active = 512
p3_max_concurrent = 2
p0_cooldown_ms = 2000

[outbounds.direct]
type = "direct"

[outbounds.game_socks5]
type = "socks5"
address = "127.0.0.1:1080"
udp_mode = "auto"
uot_magic_host = "sp.v2.udp-over-tcp.arpa"

[outbounds.download_socks5]
type = "socks5"
address = "127.0.0.1:1080"
udp_mode = "auto"
uot_magic_host = "sp.v2.udp-over-tcp.arpa"

[server_overrides]
"play.example.com" = "proxy"
"localhost:25565" = "direct"

[[rules]]
name = "拦截遥测流量"
domains = ["*.telemetry.minecraft.net", "snoop.minecraft.net"]
priority = "P4"
outbound = "reject"

[[rules]]
name = "游戏主连接"
traffic_types = ["mc_game_play"]
priority = "P0"
outbound = "game_socks5"

[[rules]]
name = "语音Mod流量"
mods = ["voicechat", "plasmovoice"]
protocols = ["udp"]
priority = "P0"
outbound = "game_socks5"

[[rules]]
name = "服务器列表Ping"
traffic_types = ["mc_status_ping"]
priority = "P1"
outbound = "game_socks5"

[[rules]]
name = "登录验证服务"
domains = [
  "sessionserver.mojang.com",
  "api.minecraftservices.com",
  "authserver.mojang.com",
]
priority = "P1"
outbound = "game_socks5"

[[rules]]
name = "皮肤与资源包资产"
domains = ["textures.minecraft.net", "resources.download.minecraft.net"]
priority = "P2"
outbound = "download_socks5"

[[rules]]
name = "默认兜底规则"
priority = "P3"
outbound = "direct"
```

Notes:

- Rules are evaluated in file order and the **first match wins**. `domains` supports `*.example.com` wildcards. `mods` matches mod IDs. `traffic_types` supports `mc_game_play`, `mc_status_ping`, and `asset_download`. `protocols` supports `tcp` and `udp`.
- Outbound `type` supports `direct`, `socks5`, and `reject`. A `socks5` outbound with an empty `address` is treated as `direct` and logs this truthfully.
- SOCKS5 `udp_mode` supports `native`, `uot` (UDP-over-TCP), `auto` (prefer native UDP, fall back to UoT), and `direct_fallback`.
- `[server_overrides]` keys are lowercase server addresses (`host` or `host:port`) with values `proxy`, `direct`, or `default`.
- After editing the file, no game restart is needed: the sidecar polls the config every 2 seconds and hot-reloads it, or you can call `POST /reload` on the local API.

## P0–P4 priorities and in-flow throttling

| Priority | Typical traffic | Behavior |
| :--- | :--- | :--- |
| **P0** | Main game connection, voice mod UDP | Lock-free forwarding with forced `TCP_NODELAY`; never throttled; triggers priority yielding while active |
| **P1** | Authentication, server-list ping | High priority; not blocked by normal throttling |
| **P2** | Skin and resource-pack downloads | Throttled in-flow to `p2_limit_kbps_when_p0_active` while P0 is active, restored after cooldown |
| **P3** | Default fallback traffic | Throttled to `p3_limit_kbps_when_p0_active` while P0 is active, bounded by `p3_max_concurrent` |
| **P4** | Telemetry and other rejected traffic | Blocked by `reject` |

P2/P3 forwarding checks `p0_busy()` on every copied chunk: while a P0 connection is active or within the `p0_cooldown_ms` window, it yields; afterwards bandwidth recovers smoothly without reconnecting. Loopback traffic and P0/P1/UoT sockets all force `TCP_NODELAY`; P0/P1 reuse 16 KB buffers, P2/P3 reuse 32 KB buffers.

## In-game UI and local Web panel

No manual file editing is required. Routing can be managed inside the game:

- On the **title**, **pause**, and **multiplayer** screens, the top-right corner shows a `Route: ON/OFF` master toggle and a `Web Panel` button. Positions are recalculated from the live window width/height, so resizing or toggling fullscreen never misplaces them.
- The **multiplayer** screen additionally shows a per-server `Server: Proxy/Direct/Auto` button that cycles the selected server address and writes `[server_overrides]` immediately.
- Clicking `Web Panel` does not launch the browser. It expands/collapses an inline row containing:
  - `Copy Panel URL`: copies `http://127.0.0.1:<api_port>/ui?token=<token>` to the clipboard and shows `URL Copied`;
  - `Open in Browser`: opens the default browser only when explicitly clicked.
- All in-game labels are translated in real time from the Minecraft language (EN/ZH); the panel URL carries `&lang=zh|en`.
- The embedded **Web panel** (`GET /ui?token=<token>`, rendered by the sidecar, no extra disk files) supports:
  - toggling `[general].enabled`;
  - choosing **one shared outbound** or configuring `game_socks5` / `download_socks5` separately (empty address = direct; invalid non-empty address is rejected);
  - managing `[server_overrides]` per-server proxy/direct/default entries;
  - quick toggles for 28 common Minecraft ecosystem domains with EN/ZH descriptions;
  - P0–P4 meaning and dynamic yielding explanation;
  - P2/P3 rate limits in continuous `64 KB/s` steps; click a value to switch between `KB/s` and `MB/s` (saved as integer `KB/s`);
  - live stats cards, connection log table (in-memory ring buffer, at most 100 entries), clear logs, and a compact diagnostic copy.

## Local API and troubleshooting

The sidecar listens on two dynamic ports on `127.0.0.1`; the Java layer receives them from the single stdout handshake line. Every API request must include the `X-MCNR-Token` header (a random 32-character lowercase hex token generated by the mod). `/ui?token=<hex>` authenticates via its query parameter.

```bash
# Health: returns {"status":"ok","active_p0":N}
curl -H "X-MCNR-Token: <token>" http://127.0.0.1:<api_port>/health

# Stats: active P0, total up/down bytes, connection logs, breakdowns by mod/priority/outbound
curl -H "X-MCNR-Token: <token>" http://127.0.0.1:<api_port>/stats

# Reload mc-net-router.toml and outbounds
curl -X POST -H "X-MCNR-Token: <token>" http://127.0.0.1:<api_port>/reload
```

Other endpoints: `POST /tag-hint`, `GET /watchdog`, `GET /ui`, `GET|POST /api/config`, `POST /api/toggle`, `POST /api/logs/clear`.

Manual standalone launch for debugging:

```powershell
$env:MCNR_TOKEN = "0123456789abcdef0123456789abcdef"
$env:MCNR_CONFIG = "<absolute path to mc-net-router.toml>"
$env:MCNR_LOG_LEVEL = "debug"
.\mc-net-router-core.exe
```

- All logs go to `stderr`; `stdout` emits exactly one JSON handshake line:
  `{"version":1,"proxy_port":54321,"api_port":54322}`.
- If logs show the sidecar was not ready and traffic fell back under Fail-Open, or the handshake timed out, check the TOML syntax, verify the local SOCKS5 port is reachable, and confirm security software did not block the `.exe`.
- If voice chat has no audio, confirm the `protocols = ["udp"]` rule and the `udp_mode` of the voice outbound; check `/stats` traffic types and connection logs to see whether UDP tunneling matched.

## Auto hot-reload and orphan-process protection

- The sidecar checks the modification time and size of `MCNR_CONFIG` every 2 seconds and hot-reloads automatically, with Chinese logs. If parsing fails, the previous config stays active and existing connections are not interrupted.
- Three safeguards prevent `mc-net-router-core.exe` from surviving after Minecraft exits:
  1. Java `ShutdownHook` closes stdin and forcibly terminates the sidecar (with a 100 ms Windows handle-release grace window).
  2. The Rust stdin watchdog exits immediately on EOF (`Ok(0)`) or any read error.
  3. A long-lived TCP `/watchdog` connection is held after startup; when the JVM crashes or is killed, EOF/RST makes the sidecar exit.

## Build and release

All compilation and tests run in GitHub Actions on `windows-latest`; no local build is required.

- `.github/workflows/ci.yml`: runs the forbidden-term gate, embedded JS `node --check`, Rust tests and release build, Java 17 tests, Forge JAR packaging, and uploads `mc-net-router-forge-windows`.
- `.github/workflows/release.yml`: triggered only by `v*` tags; builds with remapped paths and stripped symbols, generates `.sha256`, checks that no `.pdb` is shipped, and publishes a GitHub Release with bilingual notes.

## FAQ

- **Are NeoForge or Fabric supported?** No, only Forge.
- **Does it change system proxy settings or install drivers?** No TUN, no system proxy modification; everything stays inside the game process and is cleaned up on exit.
- **Garbled Chinese text?** Set the launcher JVM file encoding to UTF-8. Mod bytecode stays at `--release 17`, compatible with 1.20.1 through the latest version.

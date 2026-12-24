# MC-Net-Router

无 TUN、全进程内按需路由的 Windows 版 Minecraft Java 版客户端 Mod。单个 Forge JAR 内嵌 Rust 伴生内核
`mc-net-router-core.exe`，按优先级与 Mod 标签把 TCP/UDP 流量分流到直连或本机 SOCKS5 代理客户端（如 proxyN / proxy），
配合双出口隔离、流中动态让路限速与低延迟参数，在不需要服务端部署的情况下保障联机稳定性。

## 支持范围

- **平台**：仅 Windows x64（`x86_64`）；不提供 32 位 x86、Linux 或 macOS 客户端。
- **游戏版本**：Minecraft Java 版 **1.20.1 至最新版本**（含 1.21.x / 26.x）。
- **加载器**：仅 **Minecraft Forge**。
- **运行环境**：客户端 Java 17 及以上（Mod 字节码锁定 `--release 17`）。
- **语音 Mod**：自动探测 Simple Voice Chat，命中后把非回环 UDP 语音数据报经 MCNR `Mode = 0x02` 帧流隧道转发；
  未安装或 Sidecar 未就绪时完全不影响原语音 Mod 直连。

## 安装方法

1. 从 GitHub Actions 的 `mc-net-router-forge-windows` Artifact 下载 `mc-net-router-forge-<版本>.jar`。
2. 将 JAR 放入 Minecraft 游戏目录的 `mods/` 文件夹。
3. 启动 Forge 客户端即可。首次启动会在游戏目录自动生成 `mc-net-router.toml`，并在
   `<游戏目录>/.mcnr-cache/bin/<哈希前16位>/` 解压伴生内核（避免 Windows 多开文件锁）。
4. 专用服务端环境会静默跳过初始化，不会产生任何代理行为；客户端侧 Sidecar 启动失败或握手超时（>500ms）时
   自动按 **Fail-Open** 放行直连，并在日志中输出中文警告。

> 注意：本 Mod 不含 TUN 驱动，也不会修改系统全局代理；仅接管游戏进程内已适配的网络入口
> （Forge 客户端 HTTP/Netty 连接、Authlib 验证、可选 OkHttp/Apache HttpClient 与 Simple Voice Chat UDP）。

## 配合 proxyN / proxy 的双出口配置示例

在 proxyN 中准备两个本地 SOCKS5 入站端口（例如 `127.0.0.1:1080` 走游戏代理，`127.0.0.1:1081` 走下载/备用线路），
然后编辑游戏目录下的 `mc-net-router.toml`：

```toml
[general]
fail_open = true
log_level = "info"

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
address = "127.0.0.1:1081"
udp_mode = "direct_fallback"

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
name = "登录验证与列表Ping"
domains = [
  "sessionserver.mojang.com",
  "api.minecraftservices.com",
  "authserver.mojang.com",
]
traffic_types = ["mc_status_ping"]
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

说明：

- 规则按书写顺序**首次命中生效**；`domains` 支持 `*.example.com` 通配，`mods` 匹配 ModId，
  `traffic_types` 支持 `mc_game_play` / `mc_status_ping` / `asset_download`，`protocols` 支持 `tcp` / `udp`。
- 出站 `type` 支持 `direct`、`socks5`、`reject`；SOCKS5 的 `udp_mode` 支持
  `native`、`uot`（UDP-over-TCP）、`auto`（优先原生、失败回退 UoT）、`direct_fallback`。
- 修改配置后无需重启游戏，可调用本地控制接口 `/reload` 热重载（不中断已建立连接）。

## P0–P4 优先级与流中动态让路

| 优先级 | 典型流量 | 行为 |
| :--- | :--- | :--- |
| **P0** | 游戏主连接、语音 Mod UDP | 无锁直通并强制 `TCP_NODELAY`，不参与限速；活跃期间触发动态让路 |
| **P1** | 登录验证、服务器列表 Ping | 高优先级，不被常规限速阻塞 |
| **P2** | 皮肤与资源包下载 | P0 活跃时按 `p2_limit_kbps_when_p0_active` 流中限速，P0 冷却结束后恢复 |
| **P3** | 默认兜底直连流量 | P0 活跃时按 `p3_limit_kbps_when_p0_active` 限速，并受 `p3_max_concurrent` 并发上限约束 |
| **P4** | 遥测等应拒绝流量 | 命中 `reject` 直接阻断 |

P2/P3 的限速在转发循环中**每块实时查询** `p0_busy()`：P0 连接存在或处于 `p0_cooldown_ms` 冷却窗口内时
自动让路，冷却结束后平滑恢复，不需要重建连接。

## 排查方法与本地控制接口

Rust 伴生内核在 `127.0.0.1` 上监听两个动态端口，端口号在启动握手时告知 Java 层（不对外开放）。
本地控制接口所有请求都必须携带 `X-MCNR-Token` 请求头（由 Mod 启动时随机生成的 32 位十六进制令牌）：

```bash
# 健康检查：返回 {"status":"ok","active_p0":N}
curl -H "X-MCNR-Token: <你的令牌>" http://127.0.0.1:<api_port>/health

# 统计信息：活跃 P0、总上下行字节、按 mod/优先级/出站的连接明细与流量类型
curl -H "X-MCNR-Token: <你的令牌>" http://127.0.0.1:<api_port>/stats

# 热重载 mc-net-router.toml 与出站配置
curl -X POST -H "X-MCNR-Token: <你的令牌>" http://127.0.0.1:<api_port>/reload
```

如需手动联调，可直接以独立进程方式启动伴生内核并显式指定令牌与配置路径：

```powershell
$env:MCNR_TOKEN = "0123456789abcdef0123456789abcdef"
$env:MCNR_CONFIG = "D:\MC_Net_Router\mc-net-router.toml"
$env:MCNR_LOG_LEVEL = "debug"
.\mc-net-router-core.exe
```

- 日志全部输出到 `stderr`，`stdout` 仅输出唯一一行 JSON 握手：
  `{"version":1,"proxy_port":54321,"api_port":54322}`。
- 若日志出现「Sidecar 未就绪，已按 Fail-Open 放行直连」或「握手超时」，说明伴生内核未能启动，游戏流量会继续直连；
  检查 `mc-net-router.toml` 语法、本地 SOCKS5 端口是否可连通以及 Windows 安全软件是否拦截了 `.exe`。
- 若语音无声音，确认 `[[rules]]` 中 `protocols = ["udp"]` 的规则与 `outbounds.game_socks5` 的 `udp_mode`
  配置正确；可在 `/stats` 的 `traffic_types` 与连接明细中确认 UDP 隧道是否命中。

## 游戏内按钮与本地配置面板

安装后无需手动编辑文件，可在游戏内直接管理分流：

- **标题界面 / 暂停界面 / 多人游戏界面**右上角会出现 `路由: 开/关` 总开关按钮与 `高级设置面板` 按钮；每次窗口缩放或切换全屏都会按实时窗口宽高重新定位，不会错位。
- **多人游戏界面**额外显示 `本服: 代理/直连/默认` 按钮，按当前选中的服务器地址循环切换并即时写回 `mc-net-router.toml` 的 `[server_overrides]`。
- 点击 `高级设置面板` **不会直接弹出系统浏览器**，而是切换展开/收起；展开后仅在顶栏下方显示横向并排的两个按钮：
  - `复制面板地址`：把 `http://127.0.0.1:<api_port>/ui?token=<token>` 写入剪贴板，并反馈 `已复制地址`；
  - `在浏览器中打开`：仅在明确点击此按钮时调用 Windows `rundll32 url.dll,FileProtocolHandler` 打开默认浏览器。
- 切换界面时展开区会自动收起；同一界面缩放或切换全屏时保持当前展开状态。
- 本地 Web 配置面板（`GET /ui?token=<token>`，由伴生内核内嵌提供，不产生任何额外磁盘文件）支持：
  - 切换全局总开关 `[general].enabled`；
  - 修改上游 `game_socks5` / `download_socks5` 地址；
  - 管理 `[server_overrides]` 逐服覆盖表（代理 / 直连 / 默认）；
  - 快捷设置 `piston-meta.mojang.com` 等常用域名的代理或直连走向；
  - 调整 P2 / P3 限速滑块并实时查看 `/stats`。

## 自动热重载与进程零残留

- 伴生内核每 2 秒检查 `MCNR_CONFIG` 的修改时间与大小，检测到变化即自动热重载并打印中文日志；解析失败时保留旧配置继续运行，不中断已有连接。
- 通过三层保险彻底避免关闭游戏后 `mc-net-router-core.exe` 残留：
  1. Java `ShutdownHook` 在 JVM 退出时主动关闭看门狗并强制清理伴生进程；
  2. Rust `stdin` 看门狗读到 EOF（`Ok(0)`）或任意读取错误时立即退出；
  3. Java 启动成功后维持一条持久 TCP `/watchdog` 连接，JVM 崩溃或被强杀时内核收到 FIN/RST，Rust 立即退出。

## 常见问题

- **支持 NeoForge / Fabric 吗？** 不支持，当前仅提供 Forge 版本。
- **会修改系统代理或安装驱动吗？** 不会，全程无 TUN、无系统代理修改，进程退出即清理。
- **中文提示乱码？** 请在启动器中将 JVM 文件编码设置为 UTF-8；Mod 自身字节码固定 `--release 17`，兼容 1.20.1 至最新版。

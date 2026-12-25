# MC-Net-Router

[English](README.md)

无 TUN、全进程内按需路由的 Windows 版 Minecraft Java 版客户端 Mod。单个 Forge JAR 内嵌 Rust 伴生内核 `mc-net-router-core.exe`，按优先级与 Mod 标签将 TCP/UDP 流量分流至直连或现有本地 SOCKS5 代理客户端，配合流中动态让路限速与低延迟参数，在无需服务端部署的情况下保障联机稳定性。

## 支持范围

- **平台**：仅 Windows x64（`x86_64`），不提供 32 位 x86、Linux 或 macOS 客户端。
- **游戏版本**：Minecraft Java 版 **1.20.1 至最新版本**（含 1.21.x / 26.x）。
- **加载器**：仅 **Minecraft Forge**，不支持 NeoForge / Fabric。
- **运行环境**：客户端 Java 17 及以上（Mod 字节码锁定 `--release 17`）。
- **语音 Mod**：自动探测 Simple Voice Chat，命中后将非回环 UDP 语音数据报经 MCNR `Mode = 0x02` 帧流隧道转发；未安装或 Sidecar 未就绪时不影响原语音 Mod 直连。

## 安装方法

1. 从成功构建的 CI Run 的 `mc-net-router-forge-windows` Artifact，或带 Tag 的 GitHub Release 下载 `mc-net-router-forge-<版本>.jar`。
2. 将 JAR 放入 Minecraft 游戏目录的 `mods/` 文件夹。
3. 启动 Forge 客户端。首次启动会在游戏目录生成 `mc-net-router.toml`，并将伴生内核解压到 `<游戏目录>/.mcnr-cache/bin/<sha256前16位>/`（回退到 `%LOCALAPPDATA%\mc-net-router\bin\<哈希前16位>/`），避免 Windows 多开时的文件锁冲突。
4. 专用服务端会静默跳过初始化，不产生任何代理行为；客户端侧 Sidecar 启动失败或握手超时（>500 ms）时按 **Fail-Open** 放行直连，并输出中文日志警告。

> 本 Mod 不含 TUN 驱动，也不会修改系统全局代理；仅接管游戏进程内已适配的网络入口：Forge 客户端 HTTP/Netty 连接、Authlib 验证、可选 OkHttp/Apache HttpClient 与 Simple Voice Chat UDP。

## 路由配置

首次启动会自动生成默认配置。常见的单代理配置就是把两个出口都指向同一个本地 SOCKS5 代理客户端；`address` 留空则自动按直连生效：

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

说明：

- 规则按书写顺序**首次命中生效**；`domains` 支持 `*.example.com` 通配，`mods` 匹配 ModId，`traffic_types` 支持 `mc_game_play` / `mc_status_ping` / `asset_download`，`protocols` 支持 `tcp` / `udp`。
- 出站 `type` 支持 `direct`、`socks5`、`reject`；SOCKS5 的 `address` 留空时按 `direct` 生效并如实记日志。
- SOCKS5 的 `udp_mode` 支持 `native`、`uot`（UDP-over-TCP）、`auto`（优先原生、失败回退 UoT）、`direct_fallback`。
- `[server_overrides]` 键为小写服务器地址（`host` 或 `host:port`），值为 `proxy`、`direct` 或 `default`。
- 修改配置后无需重启游戏：伴生内核每 2 秒检查并自动热重载，也可调用本地控制接口 `POST /reload`。

## P0–P4 优先级与流中动态让路

| 优先级 | 典型流量 | 行为 |
| :--- | :--- | :--- |
| **P0** | 游戏主连接、语音 Mod UDP | 无锁直通并强制 `TCP_NODELAY`，不参与限速；活跃期间触发动态让路 |
| **P1** | 登录验证、服务器列表 Ping | 高优先级，不被常规限速阻塞 |
| **P2** | 皮肤与资源包下载 | P0 活跃时按 `p2_limit_kbps_when_p0_active` 流中限速，P0 冷却结束后恢复 |
| **P3** | 默认兜底直连流量 | P0 活跃时按 `p3_limit_kbps_when_p0_active` 限速，并受 `p3_max_concurrent` 并发上限约束 |
| **P4** | 遥测等应拒绝流量 | 命中 `reject` 直接阻断 |

P2/P3 转发循环中**每块实时查询** `p0_busy()`：P0 连接存在或处于 `p0_cooldown_ms` 冷却窗口内时自动让路，冷却结束后平滑恢复，不需要重建连接。全链路回环与 P0/P1/UoT 强制 `TCP_NODELAY`；P0/P1 复用 16 KB 缓冲，P2/P3 复用 32 KB 缓冲。

## 游戏内按钮与本地 Web 面板

安装后无需手动编辑文件，可在游戏内直接管理分流：

- **标题界面 / 暂停界面 / 多人游戏界面**右上角显示 `路由: 开/关` 总开关与 `高级设置面板` 按钮；每次缩放窗口或切换全屏都会按实时窗口宽高重新定位，不会错位。
- **多人游戏界面**额外显示 `本服: 代理/直连/默认` 按钮，按当前选中的服务器地址循环切换并即时写回 `[server_overrides]`。
- 点击 `高级设置面板` **不会直接弹出系统浏览器**，而是切换展开/收起；展开后仅在顶栏下方显示横向并排的两个按钮：
  - `复制面板地址`：把 `http://127.0.0.1:<api_port>/ui?token=<token>` 写入剪贴板并反馈 `已复制地址`；
  - `在浏览器中打开`：仅在明确点击此按钮时才打开默认浏览器。
- 全部游戏内文案随 Minecraft 语言实时切换（EN / ZH），面板地址自动附带 `&lang=zh|en`。
- 伴生内核内嵌提供的 **Web 面板**（`GET /ui?token=<token>`，零磁盘落盘）支持：
  - 切换全局总开关 `[general].enabled`；
  - 选择**统一使用单个出口**或分别配置 `game_socks5` / `download_socks5`（地址留空按直连，非空但格式非法时拒绝保存）；
  - 管理 `[server_overrides]` 逐服覆盖表（代理 / 直连 / 默认）；
  - 28 条 Minecraft 生态常用域名快捷走向与 EN/ZH 双语用途说明；
  - P0–P4 含义与动态让路说明；
  - P2 / P3 限速滑块以 `64 KB/s` 连续步进，点击数值在 `KB/s` 与 `MB/s` 之间切换（保存时发送整数 `KB/s`）；
  - 实时统计卡片、连接日志表（纯内存环形缓冲，最多 100 条）、清空日志与极简诊断复制。

## 本地控制接口与排查方法

伴生内核在 `127.0.0.1` 上监听两个动态端口，端口号由启动握手行告知 Java 层。本地控制接口请求必须携带 `X-MCNR-Token` 请求头（Mod 启动时随机生成的 32 位小写十六进制令牌）；`/ui?token=<hex>` 通过查询参数鉴权。

```bash
# 健康检查：返回 {"status":"ok","active_p0":N}
curl -H "X-MCNR-Token: <你的令牌>" http://127.0.0.1:<api_port>/health

# 统计信息：活跃 P0、总上下行字节、连接日志与按 mod/优先级/出站的分布
curl -H "X-MCNR-Token: <你的令牌>" http://127.0.0.1:<api_port>/stats

# 热重载 mc-net-router.toml 与出站配置
curl -X POST -H "X-MCNR-Token: <你的令牌>" http://127.0.0.1:<api_port>/reload
```

其他路由：`POST /tag-hint`、`GET /watchdog`、`GET /ui`、`GET|POST /api/config`、`POST /api/toggle`、`POST /api/logs/clear`。

手动联调可直接以独立进程启动伴生内核：

```powershell
$env:MCNR_TOKEN = "0123456789abcdef0123456789abcdef"
$env:MCNR_CONFIG = "<mc-net-router.toml 的绝对路径>"
$env:MCNR_LOG_LEVEL = "debug"
.\mc-net-router-core.exe
```

- 日志全部输出到 `stderr`，`stdout` 仅输出唯一一行 JSON 握手：
  `{"version":1,"proxy_port":54321,"api_port":54322}`。
- 若日志出现「Sidecar 未就绪，已按 Fail-Open 放行直连」或「握手超时」，检查 `mc-net-router.toml` 语法、本地 SOCKS5 端口是否可连通，以及安全软件是否拦截了 `.exe`。
- 若语音无声音，确认 `protocols = ["udp"]` 规则与语音出站的 `udp_mode`；可在 `/stats` 的流量类型与连接日志中确认 UDP 隧道是否命中。

## 自动热重载与进程零残留

- 伴生内核每 2 秒检查 `MCNR_CONFIG` 的修改时间与大小，变化即自动热重载并打印中文日志；解析失败时保留旧配置继续运行，不中断已有连接。
- 三层保险彻底避免关闭游戏后 `mc-net-router-core.exe` 残留：
  1. Java `ShutdownHook` 在 JVM 退出时关闭 stdin 并强制清理伴生进程（留 100 ms Windows 句柄释放宽限）；
  2. Rust `stdin` 看门狗读到 EOF（`Ok(0)`）或任意读取错误时立即退出；
  3. 启动成功后维持一条持久 TCP `/watchdog` 连接，JVM 崩溃或被强杀时内核收到 FIN/RST，Rust 立即退出。

## 构建与发版

全部编译与测试均在 GitHub Actions 的 `windows-latest` 云端运行，不需要本地构建。

- `.github/workflows/ci.yml`：执行公开文件禁词门禁、内嵌 JS `node --check`、Rust 测试与 release 构建、Java 17 测试、Forge JAR 打包，并上传 `mc-net-router-forge-windows`。
- `.github/workflows/release.yml`：仅由 `v*` Tag 触发；使用路径重映射与符号剥离构建，生成 `.sha256`，校验不含 `.pdb`，并自动创建带中英双语说明的 GitHub Release。

## 常见问题

- **支持 NeoForge / Fabric 吗？** 不支持，当前仅提供 Forge 版本。
- **会修改系统代理或安装驱动吗？** 不会，全程无 TUN、无系统代理修改，进程退出即清理。
- **中文提示乱码？** 请在启动器中将 JVM 文件编码设置为 UTF-8；Mod 字节码固定 `--release 17`，兼容 1.20.1 至最新版。

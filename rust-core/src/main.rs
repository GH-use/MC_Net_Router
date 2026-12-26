//! MC-Net-Router 伴生内核入口：环境变量校验、双动态端口绑定、`stdout` 单行握手、
//! 单端口多协议分流与 `stdin` 看门狗自毁。

mod api;
mod config;
mod outbound;
mod protocol;
mod qos;
mod router;
mod tag_cache;

use std::io::Write;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tracing_subscriber::EnvFilter;

use crate::config::MatchContext;
use crate::protocol::demux::{self, ProtocolKind};
use crate::protocol::mcnr::{self, McnrStatus, MODE_UDP};
use crate::protocol::sniffer;
use crate::router::Router;

/// MCNR 首包嗅探超时（协议第 5.3 节约定默认 150ms）。
const SNIFF_TIMEOUT: Duration = Duration::from_millis(150);

#[tokio::main]
async fn main() {
    init_logging();

    let token = match read_token() {
        Ok(value) => value,
        Err(message) => {
            tracing::error!("{message}");
            std::process::exit(2);
        }
    };

    let config_path = config_path();
    let config = config::load_or_create(&config_path);
    let watch_path = config_path.clone();

    let proxy_listener = match TcpListener::bind(("127.0.0.1", 0)).await {
        Ok(listener) => listener,
        Err(err) => {
            tracing::error!("数据端口绑定失败：{err}");
            std::process::exit(3);
        }
    };
    let api_listener = match TcpListener::bind(("127.0.0.1", 0)).await {
        Ok(listener) => listener,
        Err(err) => {
            tracing::error!("控制端口绑定失败：{err}");
            std::process::exit(3);
        }
    };
    let proxy_port = match proxy_listener.local_addr() {
        Ok(addr) => addr.port(),
        Err(err) => {
            tracing::error!("数据端口地址读取失败：{err}");
            std::process::exit(3);
        }
    };
    let api_port = match api_listener.local_addr() {
        Ok(addr) => addr.port(),
        Err(err) => {
            tracing::error!("控制端口地址读取失败：{err}");
            std::process::exit(3);
        }
    };

    let router = Router::new(config, token, config_path);

    // 唯一一行 stdout 握手（其余日志全部走 stderr）
    println!("{{\"version\":1,\"proxy_port\":{proxy_port},\"api_port\":{api_port}}}");
    if let Err(err) = std::io::stdout().flush() {
        tracing::warn!("stdout 握手行 flush 失败：{err}");
    }
    tracing::info!("伴生内核已就绪：proxy_port={proxy_port} api_port={api_port}");

    spawn_stdin_watchdog();
    spawn_config_watcher(Arc::clone(&router), watch_path);

    let api_router = Arc::clone(&router);
    tokio::spawn(async move {
        api::serve(api_listener, api_router).await;
    });

    accept_loop(proxy_listener, router).await;
}

/// 每 2 秒检查配置文件修改时间与大小，变化后自动热重载。
fn spawn_config_watcher(router: Arc<Router>, path: PathBuf) {
    tokio::spawn(async move {
        let mut last = config_stamp(&path).await;
        loop {
            tokio::time::sleep(Duration::from_secs(2)).await;
            let current = config_stamp(&path).await;
            if current != last {
                last = current;
                match router.reload().await {
                    Ok(()) => tracing::info!(
                        "检测到配置文件变化，已自动热重载：{}",
                        config::display_file_name(&path)
                    ),
                    Err(err) => tracing::warn!("配置文件热重载失败（保留旧配置）：{err}"),
                }
            }
        }
    });
}

async fn config_stamp(path: &PathBuf) -> Option<(u64, u64)> {
    let meta = tokio::fs::metadata(path).await.ok()?;
    let modified = meta
        .modified()
        .ok()?
        .duration_since(std::time::UNIX_EPOCH)
        .ok()?
        .as_millis() as u64;
    Some((modified, meta.len()))
}

/// 初始化日志：全部输出到 stderr，级别由 `MCNR_LOG_LEVEL` 控制。
fn init_logging() {
    let level = std::env::var("MCNR_LOG_LEVEL").unwrap_or_else(|_| "info".to_string());
    let filter = EnvFilter::try_new(&level).unwrap_or_else(|_| EnvFilter::new("info"));
    let _ = tracing_subscriber::fmt()
        .with_env_filter(filter)
        .with_writer(std::io::stderr)
        .with_ansi(false)
        .try_init();
}

fn read_token() -> Result<[u8; 16], String> {
    let raw = std::env::var("MCNR_TOKEN")
        .map_err(|_| "缺少环境变量 MCNR_TOKEN（需 32 位小写十六进制字符串）".to_string())?;
    let text = raw.trim();
    if text.len() != 32 {
        return Err(format!(
            "MCNR_TOKEN 长度非法：当前 {} 位，要求 32 位小写十六进制",
            text.len()
        ));
    }
    let mut token = [0u8; 16];
    for index in 0..16 {
        let slice = &text[index * 2..index * 2 + 2];
        let byte = u8::from_str_radix(slice, 16)
            .map_err(|_| format!("MCNR_TOKEN 含非十六进制字符：{slice}"))?;
        token[index] = byte;
    }
    Ok(token)
}

fn config_path() -> PathBuf {
    match std::env::var("MCNR_CONFIG") {
        Ok(value) if !value.trim().is_empty() => PathBuf::from(value),
        _ => PathBuf::from("mc-net-router.toml"),
    }
}

/// `stdin` 看门狗：读到 `Ok(0)` 或任意 `Err(_)` 立即退出，杜绝僵尸进程。
fn spawn_stdin_watchdog() {
    tokio::spawn(async move {
        let mut stdin = tokio::io::stdin();
        let mut buf = [0u8; 256];
        loop {
            match stdin.read(&mut buf).await {
                Ok(0) => {
                    tracing::warn!("检测到 stdin EOF（父进程已退出），立即结束进程");
                    std::process::exit(0);
                }
                Ok(_) => continue,
                Err(err) => {
                    tracing::warn!("stdin 读取失败（{err}），立即结束进程");
                    std::process::exit(0);
                }
            }
        }
    });
}

async fn accept_loop(listener: TcpListener, router: Arc<Router>) {
    loop {
        match listener.accept().await {
            Ok((stream, peer)) => {
                if let Err(err) = stream.set_nodelay(true) {
                    tracing::debug!("设置入站连接 TCP_NODELAY 失败（对端 {peer}）：{err}");
                }
                let router = Arc::clone(&router);
                tokio::spawn(async move {
                    if let Err(err) = dispatch(stream, router, peer).await {
                        tracing::debug!("连接处理结束（对端 {peer}）：{err}");
                    }
                });
            }
            Err(err) => {
                tracing::warn!("接收连接失败：{err}");
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
        }
    }
}

async fn dispatch(stream: TcpStream, router: Arc<Router>, peer: SocketAddr) -> std::io::Result<()> {
    let head = match demux::peek_two(&stream, Duration::from_millis(2000)).await {
        Ok(value) => value,
        Err(err) => {
            tracing::debug!("协议嗅探失败（对端 {peer}）：{err}");
            return Ok(());
        }
    };
    match demux::classify(head) {
        Some(ProtocolKind::Mcnr) => handle_mcnr(stream, router, peer).await,
        Some(ProtocolKind::Socks5) => protocol::socks5_in::handle(stream, router, peer).await,
        Some(ProtocolKind::Http) => protocol::http_in::handle(stream, router, peer).await,
        None => {
            tracing::debug!("无法识别的入站协议（对端 {peer}），立即关闭");
            Ok(())
        }
    }
}

async fn handle_mcnr(
    mut stream: TcpStream,
    router: Arc<Router>,
    peer: SocketAddr,
) -> std::io::Result<()> {
    let request = match mcnr::read_request(&mut stream).await {
        Ok(value) => value,
        Err(err) => {
            tracing::warn!("MCNR 握手失败（对端 {peer}）：{err}");
            let _ = stream.write_all(&McnrStatus::ProtocolError.frame()).await;
            return Ok(());
        }
    };
    if !mcnr::token_matches(router.token(), &request.auth_token) {
        tracing::warn!("MCNR 鉴权失败（对端 {peer}）");
        let _ = stream.write_all(&McnrStatus::AuthFailed.frame()).await;
        return Ok(());
    }

    let tag = router.tags().take(&request.host, request.port);
    let mod_id = if !request.meta.mod_id.is_empty() {
        request.meta.mod_id.clone()
    } else {
        match tag {
            Some(entry) => entry.mod_id,
            None => "unknown".to_string(),
        }
    };
    let protocol_name = if request.mode == MODE_UDP { "udp" } else { "tcp" };
    let inbound_name = if request.mode == MODE_UDP { "UDP" } else { "TCP" };

    // 第一阶段（回 0x4D 0x00 之前）：仅按已知的 host / mod / protocol 预检明确 reject 规则
    let pre_plan = router
        .decide(&MatchContext {
            host: Some(request.host.as_str()),
            port: Some(request.port),
            mod_id: mod_id.as_str(),
            traffic_type: None,
            protocol: protocol_name,
            inbound: inbound_name,
            mc_host: None,
        })
        .await;
    if pre_plan.is_reject() {
        router.log_rejected(&pre_plan);
        tracing::warn!("预检命中拒绝规则，阻断 {}:{}（对端 {peer}）", request.host, request.port);
        let _ = stream.write_all(&McnrStatus::RejectedByRule.frame()).await;
        return Ok(());
    }

    if request.is_udp() {
        // UDP 帧流模式无首包嗅探语义，直接建立通道
        let connection = router.begin(pre_plan).await;
        let channel = match connection.open_udp(&request.host, request.port).await {
            Ok(value) => value,
            Err(err) => {
                tracing::warn!("UDP 出站建立失败 {}:{}：{err}", request.host, request.port);
                let _ = stream.write_all(&McnrStatus::UpstreamUnreachable.frame()).await;
                return Ok(());
            }
        };
        stream.write_all(&McnrStatus::Ok.frame()).await?;
        stream.flush().await?;
        return connection.pump_udp(stream, channel).await;
    }

    // 第二阶段（TCP）：先回复 0x4D 0x00 放行客户端缓存的业务首包，再做带 150ms 超时的非破坏嗅探
    stream.write_all(&McnrStatus::Ok.frame()).await?;
    stream.flush().await?;

    let sniff = sniffer::sniff_stream(&stream, 4096, SNIFF_TIMEOUT).await;
    let final_plan = router
        .decide(&MatchContext {
            host: Some(request.host.as_str()),
            port: Some(request.port),
            mod_id: mod_id.as_str(),
            traffic_type: sniff.traffic_type.map(|kind| kind.as_str()),
            protocol: "tcp",
            inbound: "TCP",
            mc_host: sniff.mc_server_address.as_deref(),
        })
        .await;
    if final_plan.is_reject() {
        router.log_rejected(&final_plan);
        tracing::warn!(
            "二次决策命中拒绝规则，断开 {}:{}（对端 {peer}）",
            request.host,
            request.port
        );
        return Ok(());
    }

    let connection = router.begin(final_plan).await;
    let upstream = match connection.connect_tcp(&request.host, request.port).await {
        Ok(value) => value,
        Err(err) => {
            tracing::warn!("TCP 出站建立失败 {}:{}：{err}", request.host, request.port);
            // 已回复 0x00，无法再改状态码，直接断开 TCP 由客户端按 Fail-Open 处理
            return Ok(());
        }
    };
    // 嗅探仅使用 peek，首包字节仍留在套接字缓冲中，由转发循环原样送达上游
    connection
        .pump(stream, upstream, Vec::new(), Vec::new())
        .await
}

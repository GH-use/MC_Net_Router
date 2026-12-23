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

    let api_router = Arc::clone(&router);
    tokio::spawn(async move {
        api::serve(api_listener, api_router).await;
    });

    accept_loop(proxy_listener, router).await;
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

/// `stdin` 看门狗：父进程关闭管道后 1000ms 内退出，杜绝僵尸进程。
fn spawn_stdin_watchdog() {
    tokio::spawn(async move {
        let mut stdin = tokio::io::stdin();
        let mut buf = [0u8; 256];
        loop {
            match stdin.read(&mut buf).await {
                Ok(0) => {
                    tracing::warn!("检测到 stdin EOF（父进程已退出），准备结束进程");
                    break;
                }
                Ok(_) => continue,
                Err(err) => {
                    tracing::warn!("stdin 读取失败（{err}），准备结束进程");
                    break;
                }
            }
        }
        tokio::time::sleep(Duration::from_millis(50)).await;
        std::process::exit(0);
    });
}

async fn accept_loop(listener: TcpListener, router: Arc<Router>) {
    loop {
        match listener.accept().await {
            Ok((stream, peer)) => {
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

    let sniff = sniff_available(&stream).await;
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
    let plan = router
        .decide(&MatchContext {
            host: Some(request.host.as_str()),
            mod_id: mod_id.as_str(),
            traffic_type: sniff.traffic_type.map(|kind| kind.as_str()),
            protocol: protocol_name,
        })
        .await;
    if plan.is_reject() {
        tracing::warn!("命中拒绝规则，阻断 {}:{}（对端 {peer}）", request.host, request.port);
        let _ = stream.write_all(&McnrStatus::RejectedByRule.frame()).await;
        return Ok(());
    }

    let connection = router.begin(plan).await;
    if request.is_udp() {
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
        connection.pump_udp(stream, channel).await
    } else {
        let upstream = match connection.connect_tcp(&request.host, request.port).await {
            Ok(value) => value,
            Err(err) => {
                tracing::warn!("TCP 出站建立失败 {}:{}：{err}", request.host, request.port);
                let _ = stream.write_all(&McnrStatus::UpstreamUnreachable.frame()).await;
                return Ok(());
            }
        };
        stream.write_all(&McnrStatus::Ok.frame()).await?;
        stream.flush().await?;
        connection
            .pump(stream, upstream, Vec::new(), Vec::new())
            .await
    }
}

/// 即刻可得的首包嗅探（不等待、不消费）；无数据时返回空结论以避免人为延迟。
async fn sniff_available(stream: &TcpStream) -> sniffer::SniffResult {
    let mut buf = vec![0u8; 4096];
    match stream.peek(&mut buf).await {
        Ok(read) if read >= 2 => sniffer::sniff_bytes(&buf[..read]),
        _ => sniffer::SniffResult::default(),
    }
}

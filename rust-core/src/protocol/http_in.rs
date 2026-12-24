//! 本地 HTTP 代理入站服务端：支持 `CONNECT` 隧道与普通 HTTP 代理请求。

use std::io;
use std::net::SocketAddr;
use std::sync::Arc;

use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

use crate::config::MatchContext;
use crate::protocol::find_subsequence;
use crate::protocol::sniffer;
use crate::router::Router;

const MAX_HEAD_BYTES: usize = 16 * 1024;

struct HttpRequest {
    method: String,
    target: String,
    version: String,
    host: String,
    port: u16,
    connect: bool,
}

/// 处理一条 HTTP 代理入站连接。
pub async fn handle(mut stream: TcpStream, router: Arc<Router>, peer: SocketAddr) -> io::Result<()> {
    let (head, rest) = match read_headers(&mut stream).await {
        Ok(value) => value,
        Err(err) => {
            tracing::debug!("HTTP 请求头读取失败（对端 {peer}）：{err}");
            return Ok(());
        }
    };
    let request = match parse_request(&head) {
        Some(value) => value,
        None => {
            write_status(&mut stream, "400 Bad Request", "请求格式非法").await?;
            return Ok(());
        }
    };

    if request.connect {
        // CONNECT：目标是主机与端口本身，直接按域名/标签路由，不做等待式首包嗅探
        let plan = router
            .decide(&MatchContext {
                host: Some(request.host.as_str()),
                port: Some(request.port),
                mod_id: "unknown",
                traffic_type: None,
                protocol: "tcp",
                inbound: "HTTP",
                mc_host: None,
            })
            .await;
        if plan.is_reject() {
            router.log_rejected(&plan);
            write_status(&mut stream, "403 Forbidden", "目标被本地规则阻断").await?;
            return Ok(());
        }
        let connection = router.begin(plan).await;
        let upstream = match connection.connect_tcp(&request.host, request.port).await {
            Ok(socket) => socket,
            Err(err) => {
                tracing::warn!(
                    "HTTP CONNECT 上游连接失败 {}:{}（对端 {peer}）：{err}",
                    request.host,
                    request.port
                );
                write_status(&mut stream, "502 Bad Gateway", "上游连接失败").await?;
                return Ok(());
            }
        };
        stream
            .write_all(b"HTTP/1.1 200 Connection Established\r\n\r\n")
            .await?;
        stream.flush().await?;

        // CONNECT 隧道内的首包由对端在隧道建立后才发送，此处不做等待式嗅探以避免人为延迟，
        // 路由依据为标签缓存与目标域名（隧道内流量类型由 Rust 侧嗅探兜底判定）。
        connection
            .pump(stream, upstream, rest, Vec::new())
            .await
    } else {
        let sniff = sniffer::sniff_bytes(&head);
        let tag = router.tags().take(&request.host, request.port);
        let mod_id = match tag {
            Some(entry) => entry.mod_id,
            None => "unknown".to_string(),
        };
        let traffic_type = sniff.traffic_type.map(|kind| kind.as_str());
        let plan = router
            .decide(&MatchContext {
                host: Some(request.host.as_str()),
                port: Some(request.port),
                mod_id: mod_id.as_str(),
                traffic_type,
                protocol: "tcp",
                inbound: "HTTP",
                mc_host: None,
            })
            .await;
        if plan.is_reject() {
            router.log_rejected(&plan);
            write_status(&mut stream, "403 Forbidden", "目标被本地规则阻断").await?;
            return Ok(());
        }

        let connection = router.begin(plan).await;
        let upstream = match connection.connect_tcp(&request.host, request.port).await {
            Ok(socket) => socket,
            Err(err) => {
                tracing::warn!(
                    "HTTP 上游连接失败 {}:{}（对端 {peer}）：{err}",
                    request.host,
                    request.port
                );
                write_status(&mut stream, "502 Bad Gateway", "上游连接失败").await?;
                return Ok(());
            }
        };

        let path = origin_form_path(&request.target);
        let rewritten = rewrite_request_line(&head, &path, &request.method, &request.version);
        let mut early = Vec::with_capacity(rewritten.len() + rest.len());
        early.extend_from_slice(&rewritten);
        early.extend_from_slice(&rest);

        connection
            .pump(stream, upstream, early, Vec::new())
            .await
    }
}

/// 读到请求头结束（`\r\n\r\n`），返回（含结束符的头部, 头部之后的残留字节）。
async fn read_headers(stream: &mut TcpStream) -> io::Result<(Vec<u8>, Vec<u8>)> {
    let mut buf: Vec<u8> = Vec::with_capacity(1024);
    let mut chunk = [0u8; 4096];
    loop {
        let read = stream.read(&mut chunk).await?;
        if read == 0 {
            if buf.is_empty() {
                return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "连接已关闭"));
            }
            return Ok((std::mem::take(&mut buf), Vec::new()));
        }
        buf.extend_from_slice(&chunk[..read]);
        if let Some(index) = find_subsequence(&buf, b"\r\n\r\n") {
            let tail_start = index + 4;
            let rest = buf[tail_start..].to_vec();
            let head = buf[..tail_start].to_vec();
            return Ok((head, rest));
        }
        if buf.len() > MAX_HEAD_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "HTTP 请求头超过 16 KiB 上限",
            ));
        }
    }
}

fn parse_request(head: &[u8]) -> Option<HttpRequest> {
    let text = std::str::from_utf8(head).ok()?;
    let mut lines = text.split("\r\n");
    let request_line = lines.next()?;
    let mut parts = request_line.split(' ');
    let method = parts.next()?.to_string();
    let target = parts.next()?.to_string();
    let version = parts.next().unwrap_or("HTTP/1.1").to_string();
    if method.is_empty() || target.is_empty() {
        return None;
    }
    let connect = method.eq_ignore_ascii_case("CONNECT");

    let mut host_header = String::new();
    for line in lines {
        if line.is_empty() {
            break;
        }
        if line.len() >= 5 && line[..5].eq_ignore_ascii_case("host:") {
            host_header = line[5..].trim().to_string();
            break;
        }
    }

    let (host, port) = if connect {
        let (host, port) = split_host_port(&target, 443)?;
        (host, port)
    } else if let Some(rest) = target
        .strip_prefix("http://")
        .or_else(|| target.strip_prefix("https://"))
    {
        let default_port = if target.starts_with("https://") { 443 } else { 80 };
        let authority_end = rest.find('/').unwrap_or(rest.len());
        split_host_port(&rest[..authority_end], default_port)?
    } else {
        split_host_port(&host_header, 80)?
    };

    Some(HttpRequest {
        method,
        target,
        version,
        host,
        port,
        connect,
    })
}

fn split_host_port(authority: &str, default_port: u16) -> Option<(String, u16)> {
    let trimmed = authority.trim();
    if trimmed.is_empty() {
        return None;
    }
    // IPv6 字面量形如 [::1]:443
    if let Some(rest) = trimmed.strip_prefix('[') {
        if let Some(end) = rest.find(']') {
            let host = rest[..end].to_string();
            let port = match rest[end + 1..].strip_prefix(':') {
                Some(value) => value.parse::<u16>().ok()?,
                None => default_port,
            };
            return Some((host, port));
        }
        return None;
    }
    match trimmed.rsplit_once(':') {
        Some((host, port)) => {
            if let Ok(parsed) = port.parse::<u16>() {
                Some((host.to_string(), parsed))
            } else {
                Some((trimmed.to_string(), default_port))
            }
        }
        None => Some((trimmed.to_string(), default_port)),
    }
}

fn origin_form_path(target: &str) -> String {
    if let Some(rest) = target
        .strip_prefix("http://")
        .or_else(|| target.strip_prefix("https://"))
    {
        return match rest.find('/') {
            Some(index) => rest[index..].to_string(),
            None => "/".to_string(),
        };
    }
    target.to_string()
}

fn rewrite_request_line(head: &[u8], path: &str, method: &str, version: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(head.len() + 16);
    match head.windows(2).position(|window| window == b"\r\n") {
        Some(index) => {
            out.extend_from_slice(format!("{method} {path} {version}").as_bytes());
            out.extend_from_slice(&head[index..]);
        }
        None => out.extend_from_slice(head),
    }
    out
}

async fn write_status(stream: &mut TcpStream, status: &str, message: &str) -> io::Result<()> {
    let body = message.as_bytes();
    let head = format!(
        "HTTP/1.1 {status}\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        body.len()
    );
    stream.write_all(head.as_bytes()).await?;
    stream.write_all(body).await?;
    stream.flush().await?;
    Ok(())
}

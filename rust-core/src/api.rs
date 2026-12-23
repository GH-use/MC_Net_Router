//! 本地监控与控制接口（project-docs 第 4.9 节）：纯原生 `tokio::net::TcpListener` 实现的
//! 极简 HTTP/1.1 服务，不使用 axum / hyper。

use std::sync::Arc;
use std::time::Duration;

use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

use crate::protocol::find_subsequence;
use crate::router::Router;

const MAX_HEAD_BYTES: usize = 8 * 1024;
const MAX_BODY_BYTES: usize = 8 * 1024;

/// 启动控制接口监听循环。
pub async fn serve(listener: TcpListener, router: Arc<Router>) {
    loop {
        match listener.accept().await {
            Ok((stream, _peer)) => {
                let router = Arc::clone(&router);
                tokio::spawn(async move {
                    if let Err(err) = handle(stream, router).await {
                        tracing::debug!("控制接口连接处理结束：{err}");
                    }
                });
            }
            Err(err) => {
                tracing::warn!("控制接口接收连接失败：{err}");
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
        }
    }
}

struct ApiRequest {
    method: String,
    path: String,
    headers: Vec<(String, String)>,
}

impl ApiRequest {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.as_str())
    }
}

async fn handle(mut stream: TcpStream, router: Arc<Router>) -> std::io::Result<()> {
    let (head, mut body) = read_head(&mut stream).await?;
    let request = match parse_request(&head) {
        Some(value) => value,
        None => {
            respond(&mut stream, 400, "{\"error\":\"bad_request\"}").await?;
            return Ok(());
        }
    };

    let token_hex = hex_encode(router.token());
    match request.header("x-mcnr-token") {
        Some(value) if value.trim().eq_ignore_ascii_case(&token_hex) => {}
        _ => {
            respond(&mut stream, 401, "{\"error\":\"unauthorized\"}").await?;
            return Ok(());
        }
    }

    if let Some(length) = request.header("content-length") {
        let wanted: usize = length.trim().parse().unwrap_or(0);
        if wanted > MAX_BODY_BYTES {
            respond(&mut stream, 400, "{\"error\":\"body_too_large\"}").await?;
            return Ok(());
        }
        while body.len() < wanted {
            let mut chunk = vec![0u8; wanted - body.len()];
            let read = stream.read(&mut chunk).await?;
            if read == 0 {
                break;
            }
            body.extend_from_slice(&chunk[..read]);
        }
    }

    let path = request.path.split('?').next().unwrap_or("/").to_string();
    match (request.method.as_str(), path.as_str()) {
        ("GET", "/health") => {
            let payload = serde_json::json!({
                "status": "ok",
                "active_p0": router.p0().active_count(),
            });
            respond(&mut stream, 200, &payload.to_string()).await?;
        }
        ("GET", "/stats") => {
            let payload = router.stats().snapshot(router.p0().active_count());
            respond(&mut stream, 200, &payload.to_string()).await?;
        }
        ("POST", "/tag-hint") => {
            match serde_json::from_slice::<TagHint>(&body) {
                Ok(hint) => {
                    router
                        .tags()
                        .insert(&hint.host, hint.port, &hint.mod_id, &hint.layer);
                    respond(&mut stream, 204, "").await?;
                }
                Err(err) => {
                    tracing::debug!("标签提示解析失败：{err}");
                    respond(&mut stream, 400, "{\"error\":\"bad_hint\"}").await?;
                }
            }
        }
        ("POST", "/reload") => match router.reload().await {
            Ok(()) => respond(&mut stream, 200, "{\"status\":\"reloaded\"}").await?,
            Err(err) => {
                let payload = serde_json::json!({ "error": err });
                respond(&mut stream, 500, &payload.to_string()).await?;
            }
        },
        _ => respond(&mut stream, 404, "{\"error\":\"not_found\"}").await?,
    }
    Ok(())
}

#[derive(serde::Deserialize)]
struct TagHint {
    host: String,
    port: u16,
    #[serde(default, rename = "mod")]
    mod_id: String,
    #[serde(default)]
    layer: String,
}

async fn read_head(stream: &mut TcpStream) -> std::io::Result<(Vec<u8>, Vec<u8>)> {
    let mut buf: Vec<u8> = Vec::with_capacity(512);
    let mut chunk = [0u8; 2048];
    loop {
        let read = stream.read(&mut chunk).await?;
        if read == 0 {
            if buf.is_empty() {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::UnexpectedEof,
                    "控制接口连接已关闭",
                ));
            }
            return Ok((std::mem::take(&mut buf), Vec::new()));
        }
        buf.extend_from_slice(&chunk[..read]);
        if let Some(index) = find_subsequence(&buf, b"\r\n\r\n") {
            let split = index + 4;
            let rest = buf[split..].to_vec();
            let head = buf[..split].to_vec();
            return Ok((head, rest));
        }
        if buf.len() > MAX_HEAD_BYTES {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "控制接口请求头超长",
            ));
        }
    }
}

fn parse_request(head: &[u8]) -> Option<ApiRequest> {
    let text = std::str::from_utf8(head).ok()?;
    let mut lines = text.split("\r\n");
    let request_line = lines.next()?;
    let mut parts = request_line.split(' ');
    let method = parts.next()?.to_string();
    let path = parts.next()?.to_string();
    let mut headers = Vec::new();
    for line in lines {
        if line.is_empty() {
            break;
        }
        if let Some((key, value)) = line.split_once(':') {
            headers.push((key.trim().to_string(), value.trim().to_string()));
        }
    }
    Some(ApiRequest {
        method,
        path,
        headers,
    })
}

async fn respond(stream: &mut TcpStream, code: u16, body: &str) -> std::io::Result<()> {
    let reason = match code {
        200 => "OK",
        204 => "No Content",
        400 => "Bad Request",
        401 => "Unauthorized",
        404 => "Not Found",
        500 => "Internal Server Error",
        _ => "OK",
    };
    let payload = body.as_bytes();
    let head = format!(
        "HTTP/1.1 {code} {reason}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        payload.len()
    );
    stream.write_all(head.as_bytes()).await?;
    if !payload.is_empty() {
        stream.write_all(payload).await?;
    }
    stream.flush().await?;
    Ok(())
}

fn hex_encode(token: &[u8; 16]) -> String {
    let mut text = String::with_capacity(32);
    for byte in token.iter() {
        text.push_str(&format!("{byte:02x}"));
    }
    text
}

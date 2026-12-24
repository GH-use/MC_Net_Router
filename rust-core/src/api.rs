//! 本地监控与控制接口（project-docs 第 4.9 节）：纯原生 `tokio::net::TcpListener` 实现的
//! 极简 HTTP/1.1 服务，不使用 axum / hyper。

use std::sync::Arc;
use std::time::Duration;

use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

use crate::config::Config;
use crate::protocol::find_subsequence;
use crate::router::Router;

const MAX_HEAD_BYTES: usize = 8 * 1024;
const MAX_BODY_BYTES: usize = 64 * 1024;
const WEB_UI_HTML: &str = include_str!("web_ui.html");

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
    let raw_path = request.path.as_str();
    let is_ui_path = raw_path == "/ui" || raw_path.starts_with("/ui?");
    let header_authorized = request
        .header("x-mcnr-token")
        .map(|value| value.trim().eq_ignore_ascii_case(&token_hex))
        .unwrap_or(false);
    let query_authorized = is_ui_path
        && query_param(raw_path, "token")
            .map(|value| value.eq_ignore_ascii_case(&token_hex))
            .unwrap_or(false);
    if !header_authorized && !query_authorized {
        respond(&mut stream, 401, "{\"error\":\"unauthorized\"}").await?;
        return Ok(());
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
        ("POST", "/api/logs/clear") => {
            router.stats().clear_logs();
            respond(&mut stream, 200, "{\"status\":\"cleared\"}").await?;
        }
        ("POST", "/reload") => match router.reload().await {
            Ok(()) => respond(&mut stream, 200, "{\"status\":\"reloaded\"}").await?,
            Err(err) => {
                let payload = serde_json::json!({ "error": err });
                respond(&mut stream, 500, &payload.to_string()).await?;
            }
        },
        ("GET", "/watchdog") => {
            let body = "{\"status\":\"ok\"}";
            let head = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {}\r\nConnection: keep-alive\r\n\r\n",
                body.len()
            );
            stream.write_all(head.as_bytes()).await?;
            stream.write_all(body.as_bytes()).await?;
            stream.flush().await?;
            let mut buf = [0u8; 128];
            loop {
                match stream.read(&mut buf).await {
                    Ok(0) => break,
                    Ok(_) => continue,
                    Err(_) => break,
                }
            }
            tracing::warn!("看门狗连接已断开，伴生内核立即退出");
            std::process::exit(0);
        }
        ("GET", "/ui") => {
            respond_html(&mut stream, WEB_UI_HTML).await?;
        }
        ("GET", "/api/config") => {
            let config = router.config_snapshot().await;
            match serde_json::to_string(&config) {
                Ok(payload) => respond(&mut stream, 200, &payload).await?,
                Err(err) => {
                    let payload = serde_json::json!({ "error": err.to_string() });
                    respond(&mut stream, 500, &payload.to_string()).await?;
                }
            }
        }
        ("POST", "/api/config") => match serde_json::from_slice::<Config>(&body) {
            Ok(config) => match router.apply_config(config).await {
                Ok(()) => {
                    let payload = router.config_snapshot().await;
                    let text = serde_json::to_string(&payload)
                        .unwrap_or_else(|_| "{\"status\":\"saved\"}".to_string());
                    respond(&mut stream, 200, &text).await?;
                }
                Err(err) => {
                    let payload = serde_json::json!({ "error": err });
                    respond(&mut stream, 400, &payload.to_string()).await?;
                }
            },
            Err(err) => {
                let payload = serde_json::json!({ "error": format!("配置 JSON 非法：{err}") });
                respond(&mut stream, 400, &payload.to_string()).await?;
            }
        },
        ("POST", "/api/toggle") => match handle_toggle(&mut stream, &router, &body).await {
            Ok(()) => {}
            Err(message) => {
                let payload = serde_json::json!({ "error": message });
                respond(&mut stream, 400, &payload.to_string()).await?;
            }
        },
        _ => respond(&mut stream, 404, "{\"error\":\"not_found\"}").await?,
    }
    Ok(())
}

/// 处理 `/api/toggle`：支持全局开关与逐服模式切换，原子写回 TOML 并热重载。
async fn handle_toggle(stream: &mut TcpStream, router: &Arc<Router>, body: &[u8]) -> Result<(), String> {
    let value: serde_json::Value =
        serde_json::from_slice(body).map_err(|err| format!("请求 JSON 非法：{err}"))?;
    let mut config = router.config_snapshot().await;
    if let Some(enabled) = value.get("enabled").and_then(|item| item.as_bool()) {
        config.general.enabled = enabled;
    } else if let Some(server) = value.get("server").and_then(|item| item.as_str()) {
        let mode = value
            .get("mode")
            .and_then(|item| item.as_str())
            .unwrap_or("")
            .trim()
            .to_ascii_lowercase();
        let key = server.trim().trim_end_matches('.').to_ascii_lowercase();
        if key.is_empty() {
            return Err("server 不能为空".to_string());
        }
        match mode.as_str() {
            "proxy" | "direct" => {
                config.server_overrides.insert(key, mode);
            }
            "default" => {
                config.server_overrides.remove(&key);
            }
            _ => return Err("mode 仅支持 proxy / direct / default".to_string()),
        }
    } else {
        return Err("缺少 enabled 或 server/mode 字段".to_string());
    }
    router.apply_config(config).await?;
    let payload = serde_json::json!({ "status": "ok" });
    respond(stream, 200, &payload.to_string())
        .await
        .map_err(|err| format!("响应写入失败：{err}"))?;
    Ok(())
}

fn query_param(raw_path: &str, key: &str) -> Option<String> {
    let query = raw_path.split_once('?')?.1;
    for pair in query.split('&') {
        if let Some((name, value)) = pair.split_once('=') {
            if name.eq_ignore_ascii_case(key) {
                return Some(value.to_string());
            }
        }
    }
    None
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

async fn respond_html(stream: &mut TcpStream, body: &str) -> std::io::Result<()> {
    let payload = body.as_bytes();
    let head = format!(
        "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        payload.len()
    );
    stream.write_all(head.as_bytes()).await?;
    stream.write_all(payload).await?;
    stream.flush().await?;
    Ok(())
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

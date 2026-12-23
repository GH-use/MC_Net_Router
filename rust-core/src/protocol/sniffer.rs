//! 非破坏性协议嗅探（project-docs 第 4.5 节）。
//!
//! 全部解析仅基于 `peek` 得到的字节切片，**绝不消费**客户端首包，保证决策完成后首包原样透传。

use std::time::{Duration, Instant};

use tokio::net::TcpStream;

/// 嗅探判定的流量类型。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TrafficType {
    /// Minecraft 游戏主连接（next_state = 2 或 3）。
    McGamePlay,
    /// Minecraft 服务器列表 Ping（next_state = 1）。
    McStatusPing,
    /// 资源包 / 模组文件下载。
    AssetDownload,
}

impl TrafficType {
    /// 与配置文件中 `traffic_types` 对应的字符串。
    pub fn as_str(self) -> &'static str {
        match self {
            TrafficType::McGamePlay => "mc_game_play",
            TrafficType::McStatusPing => "mc_status_ping",
            TrafficType::AssetDownload => "asset_download",
        }
    }
}

/// 嗅探结果。
#[derive(Debug, Clone, Default)]
pub struct SniffResult {
    /// 判定的流量类型。
    pub traffic_type: Option<TrafficType>,
    /// TLS SNI 域名。
    pub tls_sni: Option<String>,
    /// 明文 HTTP 的 Host 请求头。
    pub http_host: Option<String>,
    /// 明文 HTTP 的请求路径。
    pub http_path: Option<String>,
    /// Minecraft 握手中声明的服务器地址。
    pub mc_server_address: Option<String>,
}

impl SniffResult {
    /// 返回本次嗅探可得的最佳域名（TLS SNI 优先，其次 HTTP Host，最后 MC 握手地址）。
    pub fn best_host(&self) -> Option<&str> {
        self.tls_sni
            .as_deref()
            .or(self.http_host.as_deref())
            .or(self.mc_server_address.as_deref())
    }

    /// 是否已经得出可用于路由判定的结论。
    fn settled(&self) -> bool {
        self.traffic_type.is_some()
            || self.tls_sni.is_some()
            || self.http_host.is_some()
            || self.mc_server_address.is_some()
    }
}

/// 对已 `peek` 的字节执行一次性嗅探。
pub fn sniff_bytes(buf: &[u8]) -> SniffResult {
    let mut result = SniffResult::default();
    if buf.is_empty() {
        return result;
    }

    if let Some(kind) = parse_mc_handshake(buf) {
        result.traffic_type = Some(kind);
        result.mc_server_address = parse_mc_server_address(buf);
        return result;
    }

    if buf[0] == 0x16 {
        if let Some(sni) = parse_tls_sni(buf) {
            result.tls_sni = Some(sni);
            return result;
        }
        return result;
    }

    if let Some((host, path)) = parse_http_request(buf) {
        result.http_host = Some(host);
        if is_asset_path(&path) {
            result.traffic_type = Some(TrafficType::AssetDownload);
        }
        result.http_path = Some(path);
    }

    result
}

/// 在有限时间内对连接执行非破坏性嗅探；只读不消费。
pub async fn sniff_stream(stream: &TcpStream, max_bytes: usize, timeout: Duration) -> SniffResult {
    let limit = max_bytes.clamp(2, 8192);
    let mut buf = vec![0u8; limit];
    let deadline = Instant::now() + timeout;

    loop {
        let read = match stream.peek(&mut buf).await {
            Ok(read) => read,
            Err(err) => {
                tracing::debug!("协议嗅探读取失败，按无结论继续：{err}");
                return SniffResult::default();
            }
        };
        if read >= 2 {
            let result = sniff_bytes(&buf[..read]);
            if result.settled() || read >= limit {
                return result;
            }
        }

        if Instant::now() >= deadline {
            return if read == 0 {
                SniffResult::default()
            } else {
                sniff_bytes(&buf[..read])
            };
        }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
}

fn read_varint(buf: &[u8], pos: &mut usize) -> Option<i32> {
    let mut value: u32 = 0;
    let mut shift: u32 = 0;
    loop {
        if *pos >= buf.len() {
            return None;
        }
        let byte = buf[*pos];
        *pos += 1;
        if shift >= 32 {
            return None;
        }
        value |= ((byte & 0x7F) as u32) << shift;
        if byte & 0x80 == 0 {
            break;
        }
        shift += 7;
    }
    Some(value as i32)
}

/// 解析 Minecraft Handshake 包，返回流量类型；任何不精确匹配都返回 `None`。
fn parse_mc_handshake(buf: &[u8]) -> Option<TrafficType> {
    let mut pos = 0usize;
    let packet_len = read_varint(buf, &mut pos)?;
    if !(5..=512).contains(&packet_len) {
        return None;
    }
    let total = pos + packet_len as usize;
    if buf.len() < total {
        return None;
    }
    let packet_id = read_varint(buf, &mut pos)?;
    if packet_id != 0x00 {
        return None;
    }
    let protocol_version = read_varint(buf, &mut pos)?;
    if protocol_version <= 0 {
        return None;
    }
    let addr_len = read_varint(buf, &mut pos)?;
    if !(1..=255).contains(&addr_len) {
        return None;
    }
    let addr_end = pos + addr_len as usize;
    if addr_end + 2 > buf.len() {
        return None;
    }
    pos = addr_end + 2;
    let next_state = read_varint(buf, &mut pos)?;
    if pos != total {
        return None;
    }
    match next_state {
        1 => Some(TrafficType::McStatusPing),
        2 | 3 => Some(TrafficType::McGamePlay),
        _ => None,
    }
}

/// 提取 MC 握手中的 `server_address` 字段。
fn parse_mc_server_address(buf: &[u8]) -> Option<String> {
    let mut pos = 0usize;
    let _packet_len = read_varint(buf, &mut pos)?;
    let _packet_id = read_varint(buf, &mut pos)?;
    let _protocol_version = read_varint(buf, &mut pos)?;
    let addr_len = read_varint(buf, &mut pos)?;
    if !(1..=255).contains(&addr_len) {
        return None;
    }
    let end = pos + addr_len as usize;
    if end > buf.len() {
        return None;
    }
    Some(String::from_utf8_lossy(&buf[pos..end]).to_string())
}

/// 解析 TLS ClientHello 中的 SNI 明文域名。
fn parse_tls_sni(buf: &[u8]) -> Option<String> {
    if buf.len() < 9 {
        return None;
    }
    if buf[0] != 0x16 || buf[1] != 0x03 || buf[2] > 0x04 {
        return None;
    }
    let record_len = u16::from_be_bytes([buf[3], buf[4]]) as usize;
    let record_end = 5 + record_len;
    if buf.len() < record_end {
        return None;
    }
    let record = &buf[5..record_end];
    if record.len() < 4 || record[0] != 0x01 {
        return None;
    }
    let handshake_len = ((record[1] as usize) << 16) | ((record[2] as usize) << 8) | record[3] as usize;
    if record.len() < 4 + handshake_len {
        return None;
    }
    let handshake = &record[4..4 + handshake_len];

    // client_version(2) + random(32)
    if handshake.len() < 35 {
        return None;
    }
    let mut pos = 34usize;
    let session_id_len = handshake[pos] as usize;
    pos += 1;
    if pos + session_id_len + 2 > handshake.len() {
        return None;
    }
    pos += session_id_len;
    let cipher_len = u16::from_be_bytes([handshake[pos], handshake[pos + 1]]) as usize;
    pos += 2;
    if pos + cipher_len + 1 > handshake.len() {
        return None;
    }
    pos += cipher_len;
    let compression_len = handshake[pos] as usize;
    pos += 1;
    if pos + compression_len + 2 > handshake.len() {
        return None;
    }
    pos += compression_len;
    let ext_total = u16::from_be_bytes([handshake[pos], handshake[pos + 1]]) as usize;
    pos += 2;
    let ext_end = std::cmp::min(pos + ext_total, handshake.len());

    while pos + 4 <= ext_end {
        let ext_type = u16::from_be_bytes([handshake[pos], handshake[pos + 1]]);
        let ext_len = u16::from_be_bytes([handshake[pos + 2], handshake[pos + 3]]) as usize;
        pos += 4;
        if pos + ext_len > ext_end {
            return None;
        }
        if ext_type == 0x0000 {
            let ext = &handshake[pos..pos + ext_len];
            if ext.len() < 2 {
                return None;
            }
            let list_len = u16::from_be_bytes([ext[0], ext[1]]) as usize;
            let list_end = std::cmp::min(2 + list_len, ext.len());
            let mut cursor = 2usize;
            while cursor + 3 <= list_end {
                let name_type = ext[cursor];
                let name_len =
                    u16::from_be_bytes([ext[cursor + 1], ext[cursor + 2]]) as usize;
                cursor += 3;
                if cursor + name_len > list_end {
                    return None;
                }
                if name_type == 0 {
                    return Some(
                        String::from_utf8_lossy(&ext[cursor..cursor + name_len]).to_string(),
                    );
                }
                cursor += name_len;
            }
            return None;
        }
        pos += ext_len;
    }
    None
}

/// 解析明文 HTTP 请求，返回 `(Host, 请求路径)`。
fn parse_http_request(buf: &[u8]) -> Option<(String, String)> {
    let head_end = buf
        .windows(4)
        .position(|window| window == b"\r\n\r\n")
        .unwrap_or(buf.len());
    let head = &buf[..head_end];
    let text = std::str::from_utf8(head).ok()?;
    let mut lines = text.split("\r\n");
    let request_line = lines.next()?;
    let mut parts = request_line.split(' ');
    let method = parts.next()?;
    if method.is_empty() || method.len() > 10 {
        return None;
    }
    let target = parts.next()?;

    let mut host = String::new();
    for line in lines {
        if line.len() >= 5 && line[..5].eq_ignore_ascii_case("host:") {
            host = line[5..].trim().to_string();
            break;
        }
    }
    if host.is_empty() {
        if let Some(rest) = target.strip_prefix("http://") {
            let end = rest.find('/').unwrap_or(rest.len());
            host = rest[..end].to_string();
        }
    }
    if host.is_empty() {
        return None;
    }

    let mut path = target.to_string();
    if let Some(rest) = path.strip_prefix("http://") {
        match rest.find('/') {
            Some(index) => path = rest[index..].to_string(),
            None => path = "/".to_string(),
        }
    } else if let Some(rest) = path.strip_prefix("https://") {
        match rest.find('/') {
            Some(index) => path = rest[index..].to_string(),
            None => path = "/".to_string(),
        }
    }

    Some((host, path))
}

/// 判断请求路径是否为资源包 / 模组下载（以 `.zip` 或 `.jar` 结尾）。
fn is_asset_path(path: &str) -> bool {
    let without_query = match path.split_once('?') {
        Some((head, _)) => head,
        None => path,
    };
    let lower = without_query.to_ascii_lowercase();
    lower.ends_with(".zip") || lower.ends_with(".jar")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn varint(mut value: u32, out: &mut Vec<u8>) {
        loop {
            let mut byte = (value & 0x7F) as u8;
            value >>= 7;
            if value != 0 {
                byte |= 0x80;
            }
            out.push(byte);
            if value == 0 {
                break;
            }
        }
    }

    fn build_handshake(host: &str, port: u16, next_state: u32) -> Vec<u8> {
        let mut body = Vec::new();
        varint(0x00, &mut body);
        varint(763, &mut body);
        varint(host.as_bytes().len() as u32, &mut body);
        body.extend_from_slice(host.as_bytes());
        body.extend_from_slice(&port.to_be_bytes());
        varint(next_state, &mut body);

        let mut packet = Vec::new();
        varint(body.len() as u32, &mut packet);
        packet.extend_from_slice(&body);
        packet
    }

    #[test]
    fn test_login_handshake_is_game_play() {
        let packet = build_handshake("mc.example.com", 25565, 2);
        let result = sniff_bytes(&packet);
        assert_eq!(result.traffic_type, Some(TrafficType::McGamePlay));
        assert_eq!(result.best_host(), Some("mc.example.com"));
    }

    #[test]
    fn test_status_ping_handshake_is_status_ping() {
        let packet = build_handshake("mc.example.com", 25565, 1);
        let result = sniff_bytes(&packet);
        assert_eq!(result.traffic_type, Some(TrafficType::McStatusPing));
    }

    #[test]
    fn test_incomplete_handshake_not_classified() {
        let mut packet = build_handshake("mc.example.com", 25565, 2);
        packet.pop();
        assert_eq!(sniff_bytes(&packet).traffic_type, None);
    }

    #[test]
    fn test_trailing_packet_does_not_affect_classification() {
        let mut packet = build_handshake("mc.example.com", 25565, 2);
        packet.extend_from_slice(&[0x01, 0x00]);
        assert_eq!(sniff_bytes(&packet).traffic_type, Some(TrafficType::McGamePlay));
    }

    #[test]
    fn test_plain_http_asset_download() {
        let raw = b"GET /assets/pack.zip HTTP/1.1\r\nHost: resources.example.com\r\n\r\n";
        let result = sniff_bytes(raw);
        assert_eq!(result.http_host.as_deref(), Some("resources.example.com"));
        assert_eq!(result.http_path.as_deref(), Some("/assets/pack.zip"));
        assert_eq!(result.traffic_type, Some(TrafficType::AssetDownload));
    }

    #[test]
    fn test_non_asset_path_not_download() {
        let raw = b"GET /index.html HTTP/1.1\r\nHost: example.com\r\n\r\n";
        let result = sniff_bytes(raw);
        assert_eq!(result.traffic_type, None);
        assert_eq!(result.http_host.as_deref(), Some("example.com"));
    }
}

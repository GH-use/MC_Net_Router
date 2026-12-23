//! 单端口多协议自动分流（project-docs 第 4.2 节）。
//!
//! 通过 `peek` 读取前 2 字节判定协议，绝不消费任何字节，保证后续转发零丢包。

use std::io;
use std::time::{Duration, Instant};

use tokio::net::TcpStream;

/// 入站协议类型。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ProtocolKind {
    /// MCNR v1 二进制帧协议。
    Mcnr,
    /// 标准 SOCKS5（RFC 1928）。
    Socks5,
    /// 标准 HTTP 代理。
    Http,
}

impl ProtocolKind {
    /// 用于日志的中文名称。
    pub fn label(self) -> &'static str {
        match self {
            ProtocolKind::Mcnr => "MCNR",
            ProtocolKind::Socks5 => "SOCKS5",
            ProtocolKind::Http => "HTTP",
        }
    }
}

/// 根据前 2 字节判定协议；无法识别时返回 `None`。
pub fn classify(head: [u8; 2]) -> Option<ProtocolKind> {
    match head {
        [0x4D, 0x43] => Some(ProtocolKind::Mcnr),
        [0x05, _] => Some(ProtocolKind::Socks5),
        [0x43, 0x4F] => Some(ProtocolKind::Http),
        [b1, b2] => {
            let method = [b1, b2];
            let http_prefixes: [[u8; 2]; 7] = [
                *b"GE", // GET
                *b"PO", // POST
                *b"HE", // HEAD
                *b"PU", // PUT
                *b"DE", // DELETE
                *b"OP", // OPTIONS
                *b"PA", // PATCH
            ];
            if http_prefixes.contains(&method) {
                Some(ProtocolKind::Http)
            } else {
                None
            }
        }
    }
}

/// 非破坏性读取前 2 字节；超时或对端提前关闭时返回错误。
pub async fn peek_two(stream: &TcpStream, timeout: Duration) -> io::Result<[u8; 2]> {
    let deadline = Instant::now() + timeout;
    let mut buf = [0u8; 2];
    loop {
        let read = stream.peek(&mut buf).await?;
        if read >= 2 {
            return Ok(buf);
        }
        if Instant::now() >= deadline {
            return Err(io::Error::new(
                io::ErrorKind::TimedOut,
                "协议嗅探超时：2 字节内未收到足够数据",
            ));
        }
        tokio::time::sleep(Duration::from_millis(5)).await;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_protocol_classification() {
        assert_eq!(classify([0x4D, 0x43]), Some(ProtocolKind::Mcnr));
        assert_eq!(classify([0x05, 0x01]), Some(ProtocolKind::Socks5));
        assert_eq!(classify([0x43, 0x4F]), Some(ProtocolKind::Http));
        assert_eq!(classify([b'G', b'E']), Some(ProtocolKind::Http));
        assert_eq!(classify([b'D', b'E']), Some(ProtocolKind::Http));
        assert_eq!(classify([0x00, 0x01]), None);
    }
}

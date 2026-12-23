//! MCNR v1 本地二进制协议编解码（project-docs 第 4.3 节，字节布局冻结）。
//!
//! 请求帧：`[Magic:2B][Version:1B][Mode:1B][AuthToken:16B][AddrType:1B][Addr][Port:2B BE][MetaLen:2B BE][MetaJson]`
//! 响应帧：`[Magic:1B(0x4D)][Status:1B]`

use std::io;

use serde::{Deserialize, Serialize};
use thiserror::Error;
use tokio::io::{AsyncRead, AsyncReadExt};

/// 请求帧魔数 `"MC"`。
pub const MAGIC: [u8; 2] = [0x4D, 0x43];
/// 协议版本固定为 `0x01`。
pub const VERSION: u8 = 0x01;
/// TCP 原生流模式。
pub const MODE_TCP: u8 = 0x01;
/// UDP 帧流模式。
pub const MODE_UDP: u8 = 0x02;
/// 元数据 JSON 最大长度。
pub const MAX_META_LEN: u16 = 1024;
/// 单帧 UDP 载荷上限。
pub const MAX_UDP_PAYLOAD: usize = 65507;

/// MCNR 帧解析错误。
#[derive(Debug, Error)]
pub enum McnrError {
    /// 底层网络读写失败。
    #[error("网络读写失败：{0}")]
    Io(#[from] io::Error),
    /// 魔数不是 `"MC"`。
    #[error("请求帧魔数非法")]
    BadMagic,
    /// 版本号不是 `0x01`。
    #[error("请求帧版本号不支持：0x{0:02X}")]
    BadVersion(u8),
    /// Mode 不是 0x01 或 0x02。
    #[error("工作模式非法：0x{0:02X}")]
    BadMode(u8),
    /// AddrType 非法。
    #[error("地址类型非法：0x{0:02X}")]
    BadAddrType(u8),
    /// 域名长度非法。
    #[error("域名长度非法")]
    BadDomainLength,
    /// MetaLen 超过 1024。
    #[error("元数据长度超限：{0} 字节")]
    MetaTooLong(u16),
    /// UDP 载荷超过 65507。
    #[error("UDP 载荷超长：{0} 字节")]
    UdpTooLong(usize),
}

/// 响应状态码。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum McnrStatus {
    /// 通道就绪。
    Ok = 0x00,
    /// 鉴权失败。
    AuthFailed = 0x01,
    /// 被规则拒绝。
    RejectedByRule = 0x02,
    /// 上游不可达。
    UpstreamUnreachable = 0x03,
    /// 协议错误。
    ProtocolError = 0x04,
}

impl McnrStatus {
    /// 返回固定 2 字节响应帧。
    pub fn frame(self) -> [u8; 2] {
        [0x4D, self as u8]
    }
}

/// `MetaJson` 结构（未知字段被忽略）。
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct MetaJson {
    /// 发起连接的 modId。
    #[serde(default, rename = "mod")]
    pub mod_id: String,
    /// 拦截层次，例如 `netty_tcp`。
    #[serde(default)]
    pub layer: String,
    /// 提示信息。
    #[serde(default)]
    pub hint: String,
}

/// 解析完成的 MCNR 请求。
#[derive(Debug, Clone)]
pub struct McnrRequest {
    /// 工作模式：0x01 TCP 流、0x02 UDP 帧流。
    pub mode: u8,
    /// 16 字节二进制鉴权令牌。
    pub auth_token: [u8; 16],
    /// 原始地址类型。
    pub addr_type: u8,
    /// 目标主机（域名或 IP 字符串）。
    pub host: String,
    /// 目标端口（大端解析）。
    pub port: u16,
    /// 元数据。
    pub meta: MetaJson,
}

impl McnrRequest {
    /// 是否为 UDP 帧流模式。
    pub fn is_udp(&self) -> bool {
        self.mode == MODE_UDP
    }
}

/// 常量时间比对 16 字节令牌：逐字节异或累加，最后判零，避免提前返回泄露时序信息。
pub fn token_matches(expected: &[u8; 16], provided: &[u8; 16]) -> bool {
    let mut diff: u8 = 0;
    let mut index = 0usize;
    while index < 16 {
        diff |= expected[index] ^ provided[index];
        index += 1;
    }
    diff == 0
}

/// 从异步读取器中解析完整请求帧头。
pub async fn read_request<R>(reader: &mut R) -> Result<McnrRequest, McnrError>
where
    R: AsyncRead + Unpin,
{
    let mut head = [0u8; 4];
    reader.read_exact(&mut head).await?;
    if head[0] != MAGIC[0] || head[1] != MAGIC[1] {
        return Err(McnrError::BadMagic);
    }
    if head[2] != VERSION {
        return Err(McnrError::BadVersion(head[2]));
    }
    let mode = head[3];
    if mode != MODE_TCP && mode != MODE_UDP {
        return Err(McnrError::BadMode(mode));
    }

    let mut auth_token = [0u8; 16];
    reader.read_exact(&mut auth_token).await?;

    let mut addr_type_buf = [0u8; 1];
    reader.read_exact(&mut addr_type_buf).await?;
    let addr_type = addr_type_buf[0];
    let host = match addr_type {
        0x01 => {
            let mut buf = [0u8; 4];
            reader.read_exact(&mut buf).await?;
            std::net::Ipv4Addr::from(buf).to_string()
        }
        0x04 => {
            let mut buf = [0u8; 16];
            reader.read_exact(&mut buf).await?;
            std::net::Ipv6Addr::from(buf).to_string()
        }
        0x03 => {
            let mut len_buf = [0u8; 1];
            reader.read_exact(&mut len_buf).await?;
            let len = len_buf[0] as usize;
            if len == 0 {
                return Err(McnrError::BadDomainLength);
            }
            let mut buf = vec![0u8; len];
            reader.read_exact(&mut buf).await?;
            String::from_utf8_lossy(&buf).to_string()
        }
        other => return Err(McnrError::BadAddrType(other)),
    };

    let mut port_buf = [0u8; 2];
    reader.read_exact(&mut port_buf).await?;
    let port = u16::from_be_bytes(port_buf);

    let mut meta_len_buf = [0u8; 2];
    reader.read_exact(&mut meta_len_buf).await?;
    let meta_len = u16::from_be_bytes(meta_len_buf);
    if meta_len > MAX_META_LEN {
        return Err(McnrError::MetaTooLong(meta_len));
    }

    let mut meta = MetaJson::default();
    if meta_len > 0 {
        let mut buf = vec![0u8; meta_len as usize];
        reader.read_exact(&mut buf).await?;
        match serde_json::from_slice::<MetaJson>(&buf) {
            Ok(parsed) => meta = parsed,
            Err(err) => {
                // 元数据仅用于标签融合，解析失败不应阻断连接
                tracing::warn!("MCNR 元数据 JSON 解析失败，按空元数据继续：{err}");
            }
        }
    }

    Ok(McnrRequest {
        mode,
        auth_token,
        addr_type,
        host,
        port,
        meta,
    })
}

/// 编码一帧 UDP 载荷（`[PayloadLen:2B BE][Payload]`）。
pub fn encode_udp_frame(payload: &[u8]) -> Result<Vec<u8>, McnrError> {
    if payload.len() > MAX_UDP_PAYLOAD {
        return Err(McnrError::UdpTooLong(payload.len()));
    }
    let mut out = Vec::with_capacity(payload.len() + 2);
    out.extend_from_slice(&(payload.len() as u16).to_be_bytes());
    out.extend_from_slice(payload);
    Ok(out)
}

/// 读取一帧 UDP 载荷到 `buf`，返回实际长度；超长帧被丢弃并返回 0。
pub async fn read_udp_frame<R>(reader: &mut R, buf: &mut [u8]) -> io::Result<usize>
where
    R: AsyncRead + Unpin,
{
    let mut len_buf = [0u8; 2];
    reader.read_exact(&mut len_buf).await?;
    let len = u16::from_be_bytes(len_buf) as usize;
    if len == 0 {
        return Ok(0);
    }
    if len > buf.len() {
        let mut discarded = vec![0u8; len];
        reader.read_exact(&mut discarded).await?;
        return Ok(0);
    }
    reader.read_exact(&mut buf[..len]).await?;
    Ok(len)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_constant_time_token_compare() {
        let expected = [0x11u8; 16];
        assert!(token_matches(&expected, &expected));
        let mut other = expected;
        other[15] ^= 0x01;
        assert!(!token_matches(&expected, &other));
    }

    #[test]
    fn test_udp_frame_big_endian_encoding() {
        let frame = encode_udp_frame(&[0xAA, 0xBB]).expect("编码应成功");
        assert_eq!(frame, vec![0x00, 0x02, 0xAA, 0xBB]);
        let oversized = vec![0u8; MAX_UDP_PAYLOAD + 1];
        assert!(encode_udp_frame(&oversized).is_err());
    }

    #[test]
    fn test_response_status_frames() {
        assert_eq!(McnrStatus::Ok.frame(), [0x4D, 0x00]);
        assert_eq!(McnrStatus::AuthFailed.frame(), [0x4D, 0x01]);
        assert_eq!(McnrStatus::RejectedByRule.frame(), [0x4D, 0x02]);
        assert_eq!(McnrStatus::UpstreamUnreachable.frame(), [0x4D, 0x03]);
        assert_eq!(McnrStatus::ProtocolError.frame(), [0x4D, 0x04]);
    }
}

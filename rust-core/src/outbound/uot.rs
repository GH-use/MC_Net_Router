//! UDP-over-TCP（UoT）二进制隧道包裹：`[is_connect:1B][AddrType][TargetAddr][TargetPort]`
//! 握手头 + `[PayloadLen:2B BE][Payload]` 数据帧。

use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

use crate::config::OutboundConfig;
use crate::protocol::mcnr::MAX_UDP_PAYLOAD;

use super::socks5_out::{connect_through_proxy, push_addr};
use super::OutboundError;

/// UoT 隧道通道。
pub struct UotChannel {
    stream: TcpStream,
}

impl UotChannel {
    /// 通过上游 SOCKS5 连接到 UoT 魔术域名，并写入隧道握手头。
    pub async fn open(
        config: &OutboundConfig,
        magic_host: &str,
        host: &str,
        port: u16,
    ) -> Result<Self, OutboundError> {
        let mut stream = connect_through_proxy(config, magic_host, 0).await?;
        if let Err(err) = stream.set_nodelay(true) {
            tracing::debug!("UoT 承载 TCP 设置 TCP_NODELAY 失败（{magic_host}）：{err}");
        }
        let mut handshake = Vec::with_capacity(4 + host.len());
        handshake.push(0x01);
        push_addr(&mut handshake, host, port)?;
        stream.write_all(&handshake).await?;
        stream.flush().await?;
        Ok(UotChannel { stream })
    }

    /// 发送一个 UDP 载荷（自动加 2 字节大端长度前缀）。
    pub async fn send(&mut self, payload: &[u8]) -> Result<(), OutboundError> {
        if payload.len() > MAX_UDP_PAYLOAD {
            return Err(OutboundError::TooLarge(format!(
                "UoT 载荷 {} 字节超过上限 {} 字节",
                payload.len(),
                MAX_UDP_PAYLOAD
            )));
        }
        let mut frame = Vec::with_capacity(payload.len() + 2);
        frame.extend_from_slice(&(payload.len() as u16).to_be_bytes());
        frame.extend_from_slice(payload);
        self.stream.write_all(&frame).await?;
        self.stream.flush().await?;
        Ok(())
    }

    /// 接收一个 UDP 载荷，返回实际字节数。
    pub async fn recv(&mut self, buf: &mut [u8]) -> Result<usize, OutboundError> {
        let mut len_buf = [0u8; 2];
        self.stream.read_exact(&mut len_buf).await?;
        let len = u16::from_be_bytes(len_buf) as usize;
        if len == 0 {
            return Ok(0);
        }
        if len > buf.len() {
            let mut discarded = vec![0u8; len];
            self.stream.read_exact(&mut discarded).await?;
            return Ok(0);
        }
        self.stream.read_exact(&mut buf[..len]).await?;
        Ok(len)
    }
}

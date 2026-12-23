//! 外部出站传输（project-docs 第 4.6 节）：`OutboundTransport` Trait 与统一 UDP 通道。

pub mod direct;
pub mod socks5_out;
pub mod uot;

use std::future::Future;
use std::net::SocketAddr;
use std::pin::Pin;
use std::sync::Arc;

use thiserror::Error;
use tokio::net::{TcpStream, UdpSocket};

use crate::config::OutboundConfig;

/// 装箱后的异步 Future 别名，用于让 Trait 保持 `dyn` 兼容。
pub type OutFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

/// 出站错误。
#[derive(Debug, Error)]
pub enum OutboundError {
    /// 底层网络错误。
    #[error("网络错误：{0}")]
    Io(#[from] std::io::Error),
    /// 上游代理拒绝连接。
    #[error("上游代理拒绝连接：{0}")]
    Rejected(String),
    /// 上游代理不支持该命令。
    #[error("上游代理不支持该命令：{0}")]
    Unsupported(String),
    /// 目标地址非法。
    #[error("目标地址非法：{0}")]
    BadAddress(String),
    /// 载荷超长。
    #[error("载荷超长：{0}")]
    TooLarge(String),
}

/// 统一 UDP 通道抽象：直连、SOCKS5 原生中继、UoT 隧道三种形态。
pub enum UdpChannel {
    /// 本地直连 UDP。
    Direct(UdpSocket),
    /// 通过 SOCKS5 `UDP ASSOCIATE` 中继。
    Socks5Native(socks5_out::Socks5UdpChannel),
    /// 通过 `UDP-over-TCP` 隧道包裹。
    Uot(uot::UotChannel),
}

impl UdpChannel {
    /// 发送一个 UDP 载荷。
    pub async fn send(&mut self, payload: &[u8]) -> Result<(), OutboundError> {
        match self {
            UdpChannel::Direct(socket) => {
                socket.send(payload).await?;
                Ok(())
            }
            UdpChannel::Socks5Native(channel) => channel.send(payload).await,
            UdpChannel::Uot(channel) => channel.send(payload).await,
        }
    }

    /// 接收一个 UDP 载荷，返回实际字节数。
    pub async fn recv(&mut self, buf: &mut [u8]) -> Result<usize, OutboundError> {
        match self {
            UdpChannel::Direct(socket) => Ok(socket.recv(buf).await?),
            UdpChannel::Socks5Native(channel) => channel.recv(buf).await,
            UdpChannel::Uot(channel) => channel.recv(buf).await,
        }
    }
}

/// 出站传输统一接口。
pub trait OutboundTransport: Send + Sync {
    /// 建立到目标的 TCP 连接。
    fn connect_tcp<'a>(
        &'a self,
        host: &'a str,
        port: u16,
    ) -> OutFuture<'a, Result<TcpStream, OutboundError>>;

    /// 打开到目标的 UDP 通道。
    fn open_udp<'a>(
        &'a self,
        host: &'a str,
        port: u16,
    ) -> OutFuture<'a, Result<UdpChannel, OutboundError>>;

    /// 出站类型名称（用于日志与统计）。
    fn name(&self) -> &'static str;
}

/// 拒绝型出站：直接拒绝所有连接（MCNR 返回 `0x02`，SOCKS5 返回 `0x02`，HTTP 返回 `403`）。
pub struct RejectOutbound;

impl OutboundTransport for RejectOutbound {
    fn connect_tcp<'a>(
        &'a self,
        host: &'a str,
        port: u16,
    ) -> OutFuture<'a, Result<TcpStream, OutboundError>> {
        Box::pin(async move {
            Err::<TcpStream, OutboundError>(OutboundError::Rejected(format!(
                "命中拒绝规则，已阻断 {host}:{port}"
            )))
        })
    }

    fn open_udp<'a>(
        &'a self,
        host: &'a str,
        port: u16,
    ) -> OutFuture<'a, Result<UdpChannel, OutboundError>> {
        Box::pin(async move {
            Err::<UdpChannel, OutboundError>(OutboundError::Rejected(format!(
                "命中拒绝规则，已阻断 UDP {host}:{port}"
            )))
        })
    }

    fn name(&self) -> &'static str {
        "reject"
    }
}

/// 按配置构建出站实现。
pub fn build(config: &OutboundConfig) -> Arc<dyn OutboundTransport> {
    match config.kind.to_ascii_lowercase().as_str() {
        "socks5" => Arc::new(socks5_out::Socks5Outbound::new(config.clone())),
        "reject" => Arc::new(RejectOutbound),
        _ => Arc::new(direct::DirectOutbound),
    }
}

/// 本地直连 UDP 的公共实现。
pub(crate) async fn open_direct_udp(
    host: &str,
    port: u16,
) -> Result<UdpChannel, OutboundError> {
    let mut resolved: Vec<SocketAddr> = tokio::net::lookup_host((host, port)).await?.collect();
    let target = resolved
        .pop()
        .ok_or_else(|| OutboundError::BadAddress(format!("{host}:{port}")))?;
    let socket = UdpSocket::bind(("0.0.0.0", 0)).await?;
    socket.connect(target).await?;
    Ok(UdpChannel::Direct(socket))
}

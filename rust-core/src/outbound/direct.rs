//! 直连出站：系统 TCP / UDP 直连。

use tokio::net::TcpStream;

use super::{
    open_direct_udp, OutFuture, OutboundError, OutboundTransport, UdpChannel,
};

/// 直连出站实现。
pub struct DirectOutbound;

impl OutboundTransport for DirectOutbound {
    fn connect_tcp<'a>(
        &'a self,
        host: &'a str,
        port: u16,
    ) -> OutFuture<'a, Result<TcpStream, OutboundError>> {
        Box::pin(async move {
            let stream = TcpStream::connect((host, port)).await?;
            if let Err(err) = stream.set_nodelay(true) {
                tracing::debug!("直连出站设置 TCP_NODELAY 失败（{host}:{port}）：{err}");
            }
            Ok(stream)
        })
    }

    fn open_udp<'a>(
        &'a self,
        host: &'a str,
        port: u16,
    ) -> OutFuture<'a, Result<UdpChannel, OutboundError>> {
        Box::pin(async move { open_direct_udp(host, port).await })
    }

    fn name(&self) -> &'static str {
        "direct"
    }
}

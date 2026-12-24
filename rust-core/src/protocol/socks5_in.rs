//! 本地 SOCKS5 入站服务端（RFC 1928，仅无认证 + `CONNECT`）。

use std::io;
use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;

use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

use crate::config::MatchContext;
use crate::protocol::sniffer;
use crate::router::Router;

// 纯 IP 目标放宽至 350ms：客户端首包到达即返回，仅覆盖冷启动首次 TLS 初始化耗时。
const SNIFF_TIMEOUT: Duration = Duration::from_millis(350);

/// 处理一条 SOCKS5 入站连接。
pub async fn handle(mut stream: TcpStream, router: Arc<Router>, peer: SocketAddr) -> io::Result<()> {
    let mut head = [0u8; 2];
    stream.read_exact(&mut head).await?;
    if head[0] != 0x05 {
        tracing::debug!("SOCKS5 版本非法（对端 {peer}），关闭连接");
        return Ok(());
    }
    let method_count = head[1] as usize;
    if method_count == 0 {
        stream.write_all(&[0x05, 0xFF]).await?;
        return Ok(());
    }
    let mut methods = vec![0u8; method_count];
    stream.read_exact(&mut methods).await?;
    if !methods.contains(&0x00) {
        stream.write_all(&[0x05, 0xFF]).await?;
        stream.flush().await?;
        return Ok(());
    }
    stream.write_all(&[0x05, 0x00]).await?;
    stream.flush().await?;

    let mut request = [0u8; 4];
    stream.read_exact(&mut request).await?;
    if request[0] != 0x05 {
        return Ok(());
    }
    let command = request[1];
    let (host, port) = match read_target(&mut stream, request[3]).await {
        Ok(value) => value,
        Err(err) => {
            tracing::warn!("SOCKS5 目标地址解析失败（对端 {peer}）：{err}");
            reply(&mut stream, 0x08, 0).await?;
            return Ok(());
        }
    };
    if command != 0x01 {
        tracing::warn!("SOCKS5 仅支持 CONNECT 命令，收到 0x{command:02X}（对端 {peer}）");
        reply(&mut stream, 0x07, 0).await?;
        return Ok(());
    }

    let is_ip_target = host.parse::<IpAddr>().is_ok();
    let tag = router.tags().take(&host, port);
    let mod_id = match tag {
        Some(entry) => entry.mod_id,
        None => "unknown".to_string(),
    };
    if is_ip_target {
        // 纯 IP 目标：先确认未命中显式 reject，再回复成功以便嗅探首包域名
        let pre_plan = router
            .decide(&MatchContext {
                host: Some(host.as_str()),
                port: Some(port),
                mod_id: mod_id.as_str(),
                traffic_type: None,
                protocol: "tcp",
                inbound: "SOCKS5",
                mc_host: None,
            })
            .await;
        if pre_plan.is_reject() {
            router.log_rejected(&pre_plan);
            reply(&mut stream, 0x02, 0).await?;
            return Ok(());
        }
    }
    // 先应答成功：客户端收到应答后才会发送首包，随后我们才能做非破坏嗅探
    reply(&mut stream, 0x00, 0).await?;

    let sniff = sniffer::sniff_stream(&stream, 4096, SNIFF_TIMEOUT).await;
    let sniffed_host = if is_ip_target {
        sniff.best_host().map(str::to_string)
    } else {
        None
    };
    let traffic_type = sniff.traffic_type.map(|kind| kind.as_str());
    let plan = router
        .decide(&MatchContext {
            host: Some(host.as_str()),
            port: Some(port),
            mod_id: mod_id.as_str(),
            traffic_type,
            protocol: "tcp",
            inbound: "SOCKS5",
            mc_host: sniffed_host.as_deref(),
        })
        .await;
    if plan.is_reject() {
        router.log_rejected(&plan);
        return Ok(());
    }

    let connection = router.begin(plan).await;
    let upstream = match connection.connect_tcp(&host, port).await {
        Ok(socket) => socket,
        Err(err) => {
            tracing::warn!("SOCKS5 上游连接失败 {host}:{port}（对端 {peer}）：{err}");
            return Ok(());
        }
    };
    connection
        .pump(stream, upstream, Vec::new(), Vec::new())
        .await
}

/// 读取 `[ATYP][ADDR][PORT]` 目标地址。
async fn read_target(stream: &mut TcpStream, atyp: u8) -> io::Result<(String, u16)> {
    let host = match atyp {
        0x01 => {
            let mut buf = [0u8; 4];
            stream.read_exact(&mut buf).await?;
            std::net::Ipv4Addr::from(buf).to_string()
        }
        0x04 => {
            let mut buf = [0u8; 16];
            stream.read_exact(&mut buf).await?;
            std::net::Ipv6Addr::from(buf).to_string()
        }
        0x03 => {
            let mut len_buf = [0u8; 1];
            stream.read_exact(&mut len_buf).await?;
            let mut buf = vec![0u8; len_buf[0] as usize];
            stream.read_exact(&mut buf).await?;
            String::from_utf8_lossy(&buf).to_string()
        }
        other => {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("SOCKS5 地址类型非法 0x{other:02X}"),
            ))
        }
    };
    let mut port_buf = [0u8; 2];
    stream.read_exact(&mut port_buf).await?;
    Ok((host, u16::from_be_bytes(port_buf)))
}

/// 发送 SOCKS5 应答，绑定地址固定使用 `0.0.0.0:0`。
async fn reply(stream: &mut TcpStream, code: u8, port: u16) -> io::Result<()> {
    let mut frame = vec![0x05, code, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00];
    frame.extend_from_slice(&port.to_be_bytes());
    stream.write_all(&frame).await?;
    stream.flush().await?;
    Ok(())
}

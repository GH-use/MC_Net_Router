//! 上游 SOCKS5 出站：RFC 1928 `CONNECT` / `UDP ASSOCIATE` + RFC 1929 鉴权。

use std::net::{IpAddr, SocketAddr};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpStream, UdpSocket};

use crate::config::OutboundConfig;

use super::uot;
use super::{open_direct_udp, OutFuture, OutboundError, OutboundTransport, UdpChannel};

/// SOCKS5 出站实现；`auto` 模式下若上游不支持 UDP ASSOCIATE 会缓存降级结论。
pub struct Socks5Outbound {
    config: OutboundConfig,
    udp_associate_disabled: Arc<AtomicBool>,
}

impl Socks5Outbound {
    /// 依据出站配置创建。
    pub fn new(config: OutboundConfig) -> Self {
        Socks5Outbound {
            config,
            udp_associate_disabled: Arc::new(AtomicBool::new(false)),
        }
    }

    async fn associate(&self, host: &str, port: u16) -> Result<Socks5UdpChannel, OutboundError> {
        let mut control = open_control(&self.config).await?;
        let mut request = vec![0x05, 0x03, 0x00];
        push_addr(&mut request, "0.0.0.0", 0)?;
        control.write_all(&request).await?;
        control.flush().await?;

        let mut head = [0u8; 4];
        control.read_exact(&mut head).await?;
        if head[0] != 0x05 {
            return Err(OutboundError::Rejected(format!(
                "UDP ASSOCIATE 应答版本非法 0x{:02X}",
                head[0]
            )));
        }
        if head[1] != 0x00 {
            return Err(OutboundError::Unsupported(format!(
                "UDP ASSOCIATE 返回状态码 0x{:02X}",
                head[1]
            )));
        }
        let (bind_host, bind_port) = read_addr(&mut control, head[3]).await?;

        let peer_ip = control.peer_addr()?.ip();
        let parsed = bind_host.parse::<IpAddr>().unwrap_or(peer_ip);
        let relay_ip = if parsed.is_unspecified() { peer_ip } else { parsed };
        let relay = SocketAddr::new(relay_ip, bind_port);

        let socket = UdpSocket::bind(("0.0.0.0", 0)).await?;
        socket.connect(relay).await?;

        let mut target = Vec::new();
        push_addr(&mut target, host, port)?;

        Ok(Socks5UdpChannel {
            _control: control,
            socket,
            relay,
            target,
        })
    }
}

impl OutboundTransport for Socks5Outbound {
    fn connect_tcp<'a>(
        &'a self,
        host: &'a str,
        port: u16,
    ) -> OutFuture<'a, Result<TcpStream, OutboundError>> {
        Box::pin(async move { connect_through_proxy(&self.config, host, port).await })
    }

    fn open_udp<'a>(
        &'a self,
        host: &'a str,
        port: u16,
    ) -> OutFuture<'a, Result<UdpChannel, OutboundError>> {
        Box::pin(async move {
            let mode = self.config.udp_mode_or_default().to_ascii_lowercase();
            match mode.as_str() {
                "direct_fallback" => open_direct_udp(host, port).await,
                "uot" => {
                    let magic = self.config.uot_magic_host_or_default().to_string();
                    let channel = uot::UotChannel::open(&self.config, &magic, host, port).await?;
                    Ok(UdpChannel::Uot(channel))
                }
                "native" => {
                    let channel = self.associate(host, port).await?;
                    Ok(UdpChannel::Socks5Native(channel))
                }
                _ => {
                    // auto：先试原生 UDP，失败则缓存降级结论并改走 UoT
                    if !self.udp_associate_disabled.load(Ordering::Relaxed) {
                        match self.associate(host, port).await {
                            Ok(channel) => return Ok(UdpChannel::Socks5Native(channel)),
                            Err(err) => {
                                tracing::warn!("上游 SOCKS5 不支持 UDP ASSOCIATE（{err}），自动降级为 UoT 隧道");
                                self.udp_associate_disabled.store(true, Ordering::Relaxed);
                            }
                        }
                    }
                    let magic = self.config.uot_magic_host_or_default().to_string();
                    let channel = uot::UotChannel::open(&self.config, &magic, host, port).await?;
                    Ok(UdpChannel::Uot(channel))
                }
            }
        })
    }

    fn name(&self) -> &'static str {
        "socks5"
    }
}

/// 通过 SOCKS5 建立 TCP 隧道（方法协商 → 可选 RFC 1929 鉴权 → `CONNECT`）。
pub async fn connect_through_proxy(
    config: &OutboundConfig,
    host: &str,
    port: u16,
) -> Result<TcpStream, OutboundError> {
    let mut stream = open_control(config).await?;
    let mut request = vec![0x05, 0x01, 0x00];
    push_addr(&mut request, host, port)?;
    stream.write_all(&request).await?;
    stream.flush().await?;

    let mut head = [0u8; 4];
    stream.read_exact(&mut head).await?;
    if head[0] != 0x05 {
        return Err(OutboundError::Rejected(format!(
            "CONNECT 应答版本非法 0x{:02X}",
            head[0]
        )));
    }
    if head[1] != 0x00 {
        return Err(OutboundError::Rejected(format!(
            "CONNECT 返回状态码 0x{:02X}",
            head[1]
        )));
    }
    let _ = read_addr(&mut stream, head[3]).await?;
    Ok(stream)
}

/// 与上游完成方法协商（含可选用户名密码鉴权），返回已就绪的控制连接。
async fn open_control(config: &OutboundConfig) -> Result<TcpStream, OutboundError> {
    let mut stream = TcpStream::connect(&config.address).await?;
    if let Err(err) = stream.set_nodelay(true) {
        tracing::debug!("SOCKS5 出站设置 TCP_NODELAY 失败（{}）：{err}", config.address);
    }
    stream.write_all(&[0x05, 0x01, 0x00]).await?;
    stream.flush().await?;

    let mut reply = [0u8; 2];
    stream.read_exact(&mut reply).await?;
    if reply[0] != 0x05 {
        return Err(OutboundError::Rejected(format!(
            "SOCKS5 应答版本非法 0x{:02X}",
            reply[0]
        )));
    }
    match reply[1] {
        0x00 => Ok(stream),
        0x02 => {
            let user = config.username.as_bytes();
            let pass = config.password.as_bytes();
            if user.len() > 255 || pass.len() > 255 {
                return Err(OutboundError::BadAddress(
                    "SOCKS5 用户名或密码超过 255 字节".to_string(),
                ));
            }
            let mut auth = Vec::with_capacity(3 + user.len() + pass.len());
            auth.push(0x01);
            auth.push(user.len() as u8);
            auth.extend_from_slice(user);
            auth.push(pass.len() as u8);
            auth.extend_from_slice(pass);
            stream.write_all(&auth).await?;
            stream.flush().await?;
            let mut auth_reply = [0u8; 2];
            stream.read_exact(&mut auth_reply).await?;
            if auth_reply[1] != 0x00 {
                return Err(OutboundError::Rejected(format!(
                    "SOCKS5 用户名密码鉴权失败，状态码 0x{:02X}",
                    auth_reply[1]
                )));
            }
            Ok(stream)
        }
        0xFF => Err(OutboundError::Unsupported(
            "上游 SOCKS5 无可接受的认证方式".to_string(),
        )),
        other => Err(OutboundError::Rejected(format!(
            "上游 SOCKS5 认证方式不可用 0x{other:02X}"
        ))),
    }
}

/// 追加 SOCKS5 地址字段：`[ATYP][ADDR][PORT:2B BE]`。
pub fn push_addr(buf: &mut Vec<u8>, host: &str, port: u16) -> Result<(), OutboundError> {
    match host.parse::<IpAddr>() {
        Ok(IpAddr::V4(v4)) => {
            buf.push(0x01);
            buf.extend_from_slice(&v4.octets());
        }
        Ok(IpAddr::V6(v6)) => {
            buf.push(0x04);
            buf.extend_from_slice(&v6.octets());
        }
        Err(_) => {
            let bytes = host.as_bytes();
            if bytes.is_empty() || bytes.len() > 255 {
                return Err(OutboundError::BadAddress(host.to_string()));
            }
            buf.push(0x03);
            buf.push(bytes.len() as u8);
            buf.extend_from_slice(bytes);
        }
    }
    buf.extend_from_slice(&port.to_be_bytes());
    Ok(())
}

/// 读取 SOCKS5 应答中的地址字段，返回 `(主机字符串, 端口)`。
async fn read_addr<S>(stream: &mut S, atyp: u8) -> Result<(String, u16), OutboundError>
where
    S: tokio::io::AsyncRead + Unpin,
{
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
            return Err(OutboundError::Rejected(format!(
                "SOCKS5 地址类型非法 0x{other:02X}"
            )))
        }
    };
    let mut port_buf = [0u8; 2];
    stream.read_exact(&mut port_buf).await?;
    Ok((host, u16::from_be_bytes(port_buf)))
}

/// SOCKS5 `UDP ASSOCIATE` 通道：通过中继端口收发标准 SOCKS5 UDP 数据报。
pub struct Socks5UdpChannel {
    _control: TcpStream,
    socket: UdpSocket,
    relay: SocketAddr,
    target: Vec<u8>,
}

impl Socks5UdpChannel {
    /// 发送一个 UDP 载荷。
    pub async fn send(&mut self, payload: &[u8]) -> Result<(), OutboundError> {
        let mut frame = Vec::with_capacity(3 + self.target.len() + payload.len());
        frame.extend_from_slice(&[0x00, 0x00, 0x00]);
        frame.extend_from_slice(&self.target);
        frame.extend_from_slice(payload);
        self.socket.send(&frame).await?;
        Ok(())
    }

    /// 接收一个 UDP 载荷，剥离标准 SOCKS5 UDP 头。
    pub async fn recv(&mut self, buf: &mut [u8]) -> Result<usize, OutboundError> {
        let mut frame = vec![0u8; 65535 + 32];
        let read = self.socket.recv(&mut frame).await?;
        if read < 10 {
            return Ok(0);
        }
        let atyp = frame[3];
        let mut pos = 4usize;
        match atyp {
            0x01 => pos += 4,
            0x04 => pos += 16,
            0x03 => {
                if pos >= read {
                    return Ok(0);
                }
                let len = frame[pos] as usize;
                pos += 1 + len;
            }
            other => {
                tracing::debug!(relay = %self.relay, "SOCKS5 UDP 帧地址类型非法 0x{other:02X}，已丢弃");
                return Ok(0);
            }
        }
        pos += 2;
        if pos > read {
            return Ok(0);
        }
        let payload = &frame[pos..read];
        let len = payload.len().min(buf.len());
        buf[..len].copy_from_slice(&payload[..len]);
        Ok(len)
    }
}

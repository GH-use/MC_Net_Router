//! Phase 1 端到端集成测试：全部使用 `127.0.0.1:0` 动态端口与本地 Mock 服务，零外网依赖。

use std::io::{BufRead, BufReader, Read, Write};
use std::net::{SocketAddr, TcpListener as StdTcpListener, TcpStream as StdTcpStream, UdpSocket};
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::mpsc;
use std::time::{Duration, Instant};

const TOKEN: &str = "0123456789abcdef0123456789abcdef";
const META: &str = "{\"mod\":\"minecraft\",\"layer\":\"netty_tcp\",\"hint\":\"unknown\"}";

static CONFIG_COUNTER: AtomicU32 = AtomicU32::new(0);

// ---------------------------------------------------------------------------
// 通用工具
// ---------------------------------------------------------------------------

fn base_config(extra_rules: &str) -> String {
    format!(
        "[general]\nfail_open = true\nlog_level = \"warn\"\n\n\
[qos]\np2_limit_kbps_when_p0_active = 2048\np3_limit_kbps_when_p0_active = 512\n\
p3_max_concurrent = 4\np0_cooldown_ms = 200\n\n\
[outbounds.direct]\ntype = \"direct\"\n\n{extra_rules}"
    )
}

fn temp_dir() -> PathBuf {
    let unique = CONFIG_COUNTER.fetch_add(1, Ordering::SeqCst);
    let dir = std::env::temp_dir().join(format!("mcnr-it-{}-{}", std::process::id(), unique));
    std::fs::create_dir_all(&dir).expect("创建临时配置目录失败");
    dir
}

struct Sidecar {
    child: Child,
    proxy_port: u16,
    api_port: u16,
    token: String,
}

impl Drop for Sidecar {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

fn start_sidecar(config_body: &str) -> Sidecar {
    let dir = temp_dir();
    let config_path = dir.join("mc-net-router.toml");
    std::fs::write(&config_path, config_body).expect("写入测试配置失败");

    let mut child = Command::new(env!("CARGO_BIN_EXE_mc-net-router-core"))
        .env("MCNR_TOKEN", TOKEN)
        .env("MCNR_CONFIG", &config_path)
        .env("MCNR_LOG_LEVEL", "warn")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .expect("启动伴生内核失败");

    let stdout = child.stdout.take().expect("子进程缺少 stdout");
    let line = read_handshake(stdout).expect("未在超时内收到 stdout 握手行");
    let proxy_port = json_field(&line, "proxy_port").expect("握手行缺少 proxy_port");
    let api_port = json_field(&line, "api_port").expect("握手行缺少 api_port");
    Sidecar {
        child,
        proxy_port,
        api_port,
        token: TOKEN.to_string(),
    }
}

/// 在独立线程读取首行握手，随后持续读空管道以免子进程写 stdout 失败。
fn read_handshake(stdout: std::process::ChildStdout) -> Option<String> {
    let (tx, rx) = mpsc::channel();
    std::thread::spawn(move || {
        let mut reader = BufReader::new(stdout);
        let mut line = String::new();
        let first = reader.read_line(&mut line).map(|_| line.clone());
        let _ = tx.send(first);
        let mut sink = String::new();
        loop {
            sink.clear();
            match reader.read_line(&mut sink) {
                Ok(0) => break,
                Ok(_) => continue,
                Err(_) => break,
            }
        }
    });
    match rx.recv_timeout(Duration::from_secs(15)) {
        Ok(Ok(line)) if !line.trim().is_empty() => Some(line),
        _ => None,
    }
}

fn json_field(line: &str, key: &str) -> Option<u16> {
    let pattern = format!("\"{key}\":");
    let start = line.find(&pattern)? + pattern.len();
    let rest = &line[start..];
    let end = rest
        .find(|ch: char| !ch.is_ascii_digit())
        .unwrap_or(rest.len());
    rest[..end].parse::<u16>().ok()
}

fn api_request(port: u16, token: &str, method: &str, path: &str, body: &str) -> Option<String> {
    let mut stream = StdTcpStream::connect(("127.0.0.1", port)).ok()?;
    stream.set_read_timeout(Some(Duration::from_secs(10))).ok()?;
    let request = format!(
        "{method} {path} HTTP/1.1\r\nHost: 127.0.0.1\r\nX-MCNR-Token: {token}\r\nContent-Length: {}\r\n\r\n{body}",
        body.len()
    );
    stream.write_all(request.as_bytes()).ok()?;
    let mut response = String::new();
    stream.read_to_string(&mut response).ok()?;
    Some(response)
}

fn hex_to_16(text: &str) -> [u8; 16] {
    let mut out = [0u8; 16];
    for index in 0..16 {
        out[index] = u8::from_str_radix(&text[index * 2..index * 2 + 2], 16).expect("十六进制非法");
    }
    out
}

fn build_mcnr_request(token: &str, mode: u8, host: &str, port: u16, meta: &str) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(&[0x4D, 0x43, 0x01, mode]);
    out.extend_from_slice(&hex_to_16(token));
    let host_bytes = host.as_bytes();
    out.push(0x03);
    out.push(host_bytes.len() as u8);
    out.extend_from_slice(host_bytes);
    out.extend_from_slice(&port.to_be_bytes());
    let meta_bytes = meta.as_bytes();
    out.extend_from_slice(&(meta_bytes.len() as u16).to_be_bytes());
    out.extend_from_slice(meta_bytes);
    out
}

fn push_varint(mut value: u32, out: &mut Vec<u8>) {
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

/// 构造真实的 Minecraft Handshake 包（next_state = 1 为 Ping，2 为 Login）。
fn build_mc_handshake(host: &str, port: u16, next_state: u32) -> Vec<u8> {
    let mut body = Vec::new();
    push_varint(0x00, &mut body);
    push_varint(763, &mut body);
    push_varint(host.as_bytes().len() as u32, &mut body);
    body.extend_from_slice(host.as_bytes());
    body.extend_from_slice(&port.to_be_bytes());
    push_varint(next_state, &mut body);

    let mut packet = Vec::new();
    push_varint(body.len() as u32, &mut packet);
    packet.extend_from_slice(&body);
    packet
}

fn connect_proxy(port: u16) -> StdTcpStream {
    let stream = StdTcpStream::connect(("127.0.0.1", port)).expect("连接本地代理失败");
    stream
        .set_read_timeout(Some(Duration::from_secs(10)))
        .expect("设置读超时失败");
    stream
        .set_write_timeout(Some(Duration::from_secs(10)))
        .expect("设置写超时失败");
    stream.set_nodelay(true).expect("设置 TCP_NODELAY 失败");
    stream
}

fn read_exact_or_panic(stream: &mut StdTcpStream, len: usize) -> Vec<u8> {
    let mut buf = vec![0u8; len];
    stream.read_exact(&mut buf).expect("读取期望字节失败");
    buf
}

fn read_mcnr_status(stream: &mut StdTcpStream) -> [u8; 2] {
    let buf = read_exact_or_panic(stream, 2);
    [buf[0], buf[1]]
}

fn spawn_echo_server() -> SocketAddr {
    let listener = StdTcpListener::bind(("127.0.0.1", 0)).expect("绑定回显服务失败");
    let addr = listener.local_addr().expect("读取回显地址失败");
    std::thread::spawn(move || {
        for incoming in listener.incoming() {
            let mut stream = match incoming {
                Ok(stream) => stream,
                Err(_) => break,
            };
            std::thread::spawn(move || {
                let mut buf = vec![0u8; 16 * 1024];
                loop {
                    match stream.read(&mut buf) {
                        Ok(0) => break,
                        Ok(len) => {
                            if stream.write_all(&buf[..len]).is_err() {
                                break;
                            }
                        }
                        Err(_) => break,
                    }
                }
            });
        }
    });
    addr
}

// ---------------------------------------------------------------------------
// 场景 1：MCNR 鉴权成功 / 失败 / 规则拦截 与 TCP 回显
// ---------------------------------------------------------------------------

#[test]
fn scenario_1_mcnr_auth_rule_reject_tcp_echo() {
    let echo = spawn_echo_server();
    let rules = "[[rules]]\nname = \"阻断目标\"\ndomains = [\"blocked.invalid\"]\npriority = \"P4\"\noutbound = \"reject\"\n\n\
[[rules]]\nname = \"兜底直连\"\npriority = \"P3\"\noutbound = \"direct\"\n";
    let sidecar = start_sidecar(&base_config(rules));

    // 1) 错误令牌 → 0x4D 0x01
    let mut stream = connect_proxy(sidecar.proxy_port);
    let bad_token = "ffffffffffffffffffffffffffffffff";
    stream
        .write_all(&build_mcnr_request(bad_token, 0x01, "127.0.0.1", echo.port(), META))
        .expect("写出鉴权失败请求");
    assert_eq!(read_mcnr_status(&mut stream), [0x4D, 0x01], "错误令牌必须返回 AUTH_FAILED");

    // 2) 正确令牌 → 0x4D 0x00 并完成回显
    let mut stream = connect_proxy(sidecar.proxy_port);
    stream
        .write_all(&build_mcnr_request(&sidecar.token, 0x01, "127.0.0.1", echo.port(), META))
        .expect("写出正常请求");
    assert_eq!(read_mcnr_status(&mut stream), [0x4D, 0x00], "合法令牌必须返回 OK");
    stream.write_all(b"mcnr-echo").expect("写出回显数据");
    assert_eq!(read_exact_or_panic(&mut stream, 9), b"mcnr-echo".to_vec(), "回显数据必须一致");

    // 3) 命中拒绝规则 → 0x4D 0x02
    let mut stream = connect_proxy(sidecar.proxy_port);
    stream
        .write_all(&build_mcnr_request(
            &sidecar.token,
            0x01,
            "blocked.invalid",
            80,
            META,
        ))
        .expect("写出阻断请求");
    assert_eq!(
        read_mcnr_status(&mut stream),
        [0x4D, 0x02],
        "命中拒绝规则必须返回 REJECTED_BY_RULE"
    );
}

// ---------------------------------------------------------------------------
// 场景 2：MC 握手嗅探分类（Ping / Login）且首包零丢字节
// ---------------------------------------------------------------------------

#[test]
fn scenario_2_handshake_sniff_and_zero_byte_loss() {
    let echo = spawn_echo_server();
    let rules = "[[rules]]\nname = \"列表Ping\"\ntraffic_types = [\"mc_status_ping\"]\npriority = \"P1\"\noutbound = \"direct\"\n\n\
[[rules]]\nname = \"游戏主连接\"\ntraffic_types = [\"mc_game_play\"]\npriority = \"P0\"\noutbound = \"direct\"\n\n\
[[rules]]\nname = \"兜底直连\"\npriority = \"P3\"\noutbound = \"direct\"\n";
    let sidecar = start_sidecar(&base_config(rules));

    // 用例 A：MCNR 帧头与业务首包同包发出（模拟客户端抢跑），应答前即可完成非破坏嗅探
    let ping = build_mc_handshake("mc.example.com", 25565, 1);
    let mut request = build_mcnr_request(&sidecar.token, 0x01, "127.0.0.1", echo.port(), META);
    request.extend_from_slice(&ping);
    let mut stream = connect_proxy(sidecar.proxy_port);
    stream.write_all(&request).expect("写出握手指令与首包");
    assert_eq!(read_mcnr_status(&mut stream), [0x4D, 0x00], "Ping 握手应被接受");
    let echoed = read_exact_or_panic(&mut stream, ping.len());
    assert_eq!(echoed, ping, "Ping 首包必须原样透传，零丢字节");

    // 用例 B：先收 0x4D 0x00 再发业务首包（协议 5.3 的标准时序），仍须准确归类并原样透传
    let login = build_mc_handshake("mc.example.com", 25565, 2);
    let mut stream = connect_proxy(sidecar.proxy_port);
    stream
        .write_all(&build_mcnr_request(
            &sidecar.token,
            0x01,
            "127.0.0.1",
            echo.port(),
            META,
        ))
        .expect("写出 MCNR 帧头");
    assert_eq!(
        read_mcnr_status(&mut stream),
        [0x4D, 0x00],
        "收到放行应答后应允许客户端发送首包"
    );
    stream.write_all(&login).expect("写出 Login 首包");
    let echoed = read_exact_or_panic(&mut stream, login.len());
    assert_eq!(echoed, login, "Login 首包必须原样透传，零丢字节");

    let stats = api_request(sidecar.api_port, &sidecar.token, "GET", "/stats", "").expect("读取统计失败");
    assert!(
        stats.contains("\"mc_status_ping\":1"),
        "统计应记录 1 次 mc_status_ping，实际响应：{stats}"
    );
    assert!(
        stats.contains("\"mc_game_play\":1"),
        "统计应记录 1 次 mc_game_play，实际响应：{stats}"
    );
}

// ---------------------------------------------------------------------------
// 场景 3：内存 Mock 上游 SOCKS5（TCP 透传 / UDP ASSOCIATE / 0x07 降级 UoT）
// ---------------------------------------------------------------------------

fn read_mock_addr(stream: &mut StdTcpStream, atyp: u8) -> std::io::Result<(String, u16)> {
    let host = match atyp {
        0x01 => {
            let mut buf = [0u8; 4];
            stream.read_exact(&mut buf)?;
            std::net::Ipv4Addr::from(buf).to_string()
        }
        0x04 => {
            let mut buf = [0u8; 16];
            stream.read_exact(&mut buf)?;
            std::net::Ipv6Addr::from(buf).to_string()
        }
        0x03 => {
            let mut len_buf = [0u8; 1];
            stream.read_exact(&mut len_buf)?;
            let mut buf = vec![0u8; len_buf[0] as usize];
            stream.read_exact(&mut buf)?;
            String::from_utf8_lossy(&buf).to_string()
        }
        other => {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                format!("地址类型非法 0x{other:02X}"),
            ))
        }
    };
    let mut port_buf = [0u8; 2];
    stream.read_exact(&mut port_buf)?;
    Ok((host, u16::from_be_bytes(port_buf)))
}

fn handle_mock_connection(
    stream: &mut StdTcpStream,
    udp_echo: bool,
    magic_host: &str,
) -> std::io::Result<()> {
    let mut head = [0u8; 2];
    stream.read_exact(&mut head)?;
    let mut methods = vec![0u8; head[1] as usize];
    stream.read_exact(&mut methods)?;
    stream.write_all(&[0x05, 0x00])?;

    let mut request = [0u8; 4];
    stream.read_exact(&mut request)?;
    let command = request[1];
    let (host, _port) = read_mock_addr(stream, request[3])?;

    match command {
        0x01 => {
            stream.write_all(&[0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0])?;
            if host == magic_host {
                // UoT：读取隧道握手头后按帧回显
                let mut tag = [0u8; 2];
                stream.read_exact(&mut tag)?;
                let _ = read_mock_addr(stream, tag[1])?;
                loop {
                    let mut len_buf = [0u8; 2];
                    if stream.read_exact(&mut len_buf).is_err() {
                        break;
                    }
                    let len = u16::from_be_bytes(len_buf) as usize;
                    let mut payload = vec![0u8; len];
                    stream.read_exact(&mut payload)?;
                    stream.write_all(&len_buf)?;
                    stream.write_all(&payload)?;
                }
            } else {
                let mut buf = vec![0u8; 8192];
                loop {
                    match stream.read(&mut buf) {
                        Ok(0) => break,
                        Ok(len) => {
                            if stream.write_all(&buf[..len]).is_err() {
                                break;
                            }
                        }
                        Err(_) => break,
                    }
                }
            }
        }
        0x03 => {
            if udp_echo {
                let relay = UdpSocket::bind(("127.0.0.1", 0))?;
                relay.set_read_timeout(Some(Duration::from_millis(100)))?;
                let relay_port = relay.local_addr()?.port();
                let mut reply = vec![0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1];
                reply.extend_from_slice(&relay_port.to_be_bytes());
                stream.write_all(&reply)?;
                std::thread::spawn(move || {
                    let deadline = Instant::now() + Duration::from_secs(5);
                    let mut buf = vec![0u8; 70_000];
                    while Instant::now() < deadline {
                        match relay.recv_from(&mut buf) {
                            Ok((len, source)) => {
                                let _ = relay.send_to(&buf[..len], source);
                            }
                            Err(ref err)
                                if err.kind() == std::io::ErrorKind::WouldBlock
                                    || err.kind() == std::io::ErrorKind::TimedOut => {}
                            Err(_) => break,
                        }
                    }
                });
                let mut sink = [0u8; 64];
                let _ = stream.read(&mut sink);
            } else {
                stream.write_all(&[0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0])?;
            }
        }
        _ => {
            stream.write_all(&[0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0])?;
        }
    }
    Ok(())
}

fn spawn_mock_socks5(udp_echo: bool, magic_host: String) -> SocketAddr {
    let listener = StdTcpListener::bind(("127.0.0.1", 0)).expect("绑定 Mock SOCKS5 失败");
    let addr = listener.local_addr().expect("读取 Mock SOCKS5 地址失败");
    std::thread::spawn(move || {
        for incoming in listener.incoming() {
            let mut stream = match incoming {
                Ok(stream) => stream,
                Err(_) => break,
            };
            let magic = magic_host.clone();
            std::thread::spawn(move || {
                let _ = handle_mock_connection(&mut stream, udp_echo, &magic);
            });
        }
    });
    addr
}

fn socks5_outbound_config(mock: SocketAddr, udp_mode: &str) -> String {
    format!(
        "[[rules]]\nname = \"全部走上游\"\npriority = \"P3\"\noutbound = \"upstream\"\n\n\
[outbounds.upstream]\ntype = \"socks5\"\naddress = \"{}\"\nudp_mode = \"{}\"\nuot_magic_host = \"sp.v2.udp-over-tcp.arpa\"\n",
        mock, udp_mode
    )
}

fn mcnr_udp_roundtrip(sidecar: &Sidecar, target_host: &str, target_port: u16, payload: &[u8]) {
    let mut stream = connect_proxy(sidecar.proxy_port);
    stream
        .write_all(&build_mcnr_request(
            &sidecar.token,
            0x02,
            target_host,
            target_port,
            META,
        ))
        .expect("写出 UDP 模式请求");
    assert_eq!(read_mcnr_status(&mut stream), [0x4D, 0x00], "UDP 通道应建立成功");

    let mut frame = Vec::new();
    frame.extend_from_slice(&(payload.len() as u16).to_be_bytes());
    frame.extend_from_slice(payload);
    stream.write_all(&frame).expect("写出 UDP 帧");

    let header = read_exact_or_panic(&mut stream, 2);
    let len = u16::from_be_bytes([header[0], header[1]]) as usize;
    let echoed = read_exact_or_panic(&mut stream, len);
    assert_eq!(echoed, payload.to_vec(), "UDP 载荷必须原样回显");
}

#[test]
fn scenario_3_socks5_passthrough_and_udp_uot_fallback() {
    let echo = spawn_echo_server();
    let magic = "sp.v2.udp-over-tcp.arpa".to_string();

    // 3a) TCP 透传
    let mock_tcp = spawn_mock_socks5(false, magic.clone());
    let sidecar = start_sidecar(&base_config(&socks5_outbound_config(mock_tcp, "auto")));
    let mut stream = connect_proxy(sidecar.proxy_port);
    stream
        .write_all(&build_mcnr_request(&sidecar.token, 0x01, "127.0.0.1", echo.port(), META))
        .expect("写出 SOCKS5 透传请求");
    assert_eq!(read_mcnr_status(&mut stream), [0x4D, 0x00], "上游 SOCKS5 CONNECT 应成功");
    stream.write_all(b"socks-passthrough").expect("写出透传数据");
    assert_eq!(
        read_exact_or_panic(&mut stream, 17),
        b"socks-passthrough".to_vec(),
        "上游 SOCKS5 TCP 必须原样透传"
    );
    drop(sidecar);

    // 3b) UDP ASSOCIATE 原生中继
    let mock_udp = spawn_mock_socks5(true, magic.clone());
    let sidecar = start_sidecar(&base_config(&socks5_outbound_config(mock_udp, "native")));
    mcnr_udp_roundtrip(&sidecar, "udp.example.com", 2456, b"voice-frame-native");
    drop(sidecar);

    // 3c) 上游返回 0x07 时自动降级 UoT
    let mock_reject = spawn_mock_socks5(false, magic);
    let sidecar = start_sidecar(&base_config(&socks5_outbound_config(mock_reject, "auto")));
    mcnr_udp_roundtrip(&sidecar, "udp.example.com", 2456, b"voice-frame-uot");
}

// ---------------------------------------------------------------------------
// 场景 4：P0 活跃时 P2 限速生效，冷却期后解除
// ---------------------------------------------------------------------------

fn p2_config() -> String {
    format!(
        "[general]\nfail_open = true\nlog_level = \"warn\"\n\n\
[qos]\np2_limit_kbps_when_p0_active = 128\np3_limit_kbps_when_p0_active = 512\n\
p3_max_concurrent = 4\np0_cooldown_ms = 300\n\n\
[outbounds.direct]\ntype = \"direct\"\n\n\
[[rules]]\nname = \"资源下载\"\ntraffic_types = [\"asset_download\"]\npriority = \"P2\"\noutbound = \"direct\"\n\n\
[[rules]]\nname = \"游戏主连接\"\ntraffic_types = [\"mc_game_play\"]\npriority = \"P0\"\noutbound = \"direct\"\n\n\
[[rules]]\nname = \"兜底直连\"\npriority = \"P3\"\noutbound = \"direct\"\n"
    )
}

/// 通过 HTTP 代理发起 P2 资源包下载（请求头与 512 KiB 载荷一次写出），返回连接。
fn start_http_download(proxy_port: u16, target: SocketAddr, payload_len: usize) -> StdTcpStream {
    let head = format!(
        "GET http://127.0.0.1:{}/pack.zip HTTP/1.1\r\nHost: 127.0.0.1:{}\r\n\r\n",
        target.port(),
        target.port()
    );
    let mut stream = connect_proxy(proxy_port);
    let mut request = head.into_bytes();
    request.extend(std::iter::repeat(0x41u8).take(payload_len));
    stream.write_all(&request).expect("写出下载请求");
    stream
}

/// 从代理连接读取指定字节数并返回耗时。
fn read_bytes_elapsed(stream: &mut StdTcpStream, want: usize) -> Duration {
    let started = Instant::now();
    let mut received = 0usize;
    let mut buf = vec![0u8; 16 * 1024];
    while received < want {
        let cap = (want - received).min(buf.len());
        match stream.read(&mut buf[..cap]) {
            Ok(0) => break,
            Ok(len) => received += len,
            Err(err) => panic!("读取下载数据失败：{err}"),
        }
    }
    started.elapsed()
}

#[test]
fn scenario_4_p2_throttle_while_p0_active() {
    let echo = spawn_echo_server();
    let sidecar = start_sidecar(&p2_config());

    // 建立 P0 连接：MCNR 帧头 → 收到 0x4D 0x00 → 发送 Login 握手完成 P0 归类
    let handshake = build_mc_handshake("mc.example.com", 25565, 2);
    let mut p0_stream = connect_proxy(sidecar.proxy_port);
    p0_stream
        .write_all(&build_mcnr_request(
            &sidecar.token,
            0x01,
            "127.0.0.1",
            echo.port(),
            META,
        ))
        .expect("写出 P0 帧头");
    assert_eq!(read_mcnr_status(&mut p0_stream), [0x4D, 0x00], "P0 连接应放行");
    p0_stream.write_all(&handshake).expect("写出 Login 握手");
    let echoed_handshake = read_exact_or_panic(&mut p0_stream, handshake.len());
    assert_eq!(echoed_handshake, handshake, "P0 握手必须原样到达回显服务器");

    // P0 活跃期间建立 P2 资源包下载连接（总计 512 KiB）
    let total = 512 * 1024;
    let mut download = start_http_download(sidecar.proxy_port, echo, total);

    // 阶段一：P0 活跃，P2 以 128 KB/s 实时让路，读取 64 KiB 至少约 0.5s
    let limited = read_bytes_elapsed(&mut download, 64 * 1024);
    assert!(
        limited >= Duration::from_millis(300),
        "P0 活跃时 P2 流应被实时限速，实际耗时 {limited:?}"
    );

    // 断开 P0 并越过冷却窗口（p0_cooldown_ms = 300ms）
    drop(p0_stream);
    std::thread::sleep(Duration::from_millis(600));

    // 阶段二：同一连接剩余 448 KiB 应立刻恢复满速
    let remaining = total - 64 * 1024;
    let unlimited = read_bytes_elapsed(&mut download, remaining);
    assert!(
        unlimited < Duration::from_millis(800),
        "冷却窗口结束后同一连接应恢复满速，实际耗时 {unlimited:?}"
    );
}

// ---------------------------------------------------------------------------
// 场景 5：同一 proxy_port 同时接入 MCNR / SOCKS5 / HTTP CONNECT
// ---------------------------------------------------------------------------

#[test]
fn scenario_5_single_port_multiprotocol() {
    let echo = spawn_echo_server();
    let rules = "[[rules]]\nname = \"兜底直连\"\npriority = \"P3\"\noutbound = \"direct\"\n";
    let sidecar = start_sidecar(&base_config(rules));

    // 5a) MCNR
    let mut mcnr = connect_proxy(sidecar.proxy_port);
    mcnr.write_all(&build_mcnr_request(
        &sidecar.token,
        0x01,
        "127.0.0.1",
        echo.port(),
        META,
    ))
    .expect("写出 MCNR 请求");
    assert_eq!(read_mcnr_status(&mut mcnr), [0x4D, 0x00]);
    mcnr.write_all(b"proto-mcnr").expect("写出 MCNR 数据");
    assert_eq!(read_exact_or_panic(&mut mcnr, 10), b"proto-mcnr".to_vec());

    // 5b) SOCKS5
    let mut socks = connect_proxy(sidecar.proxy_port);
    socks.write_all(&[0x05, 0x01, 0x00]).expect("写出 SOCKS5 问候");
    assert_eq!(read_exact_or_panic(&mut socks, 2), vec![0x05, 0x00]);
    let mut connect_request = vec![0x05, 0x01, 0x00, 0x01, 127, 0, 0, 1];
    connect_request.extend_from_slice(&echo.port().to_be_bytes());
    socks.write_all(&connect_request).expect("写出 SOCKS5 CONNECT");
    let socks_reply = read_exact_or_panic(&mut socks, 10);
    assert_eq!(socks_reply[1], 0x00, "SOCKS5 CONNECT 应成功");
    socks.write_all(b"proto-socks5").expect("写出 SOCKS5 数据");
    assert_eq!(read_exact_or_panic(&mut socks, 12), b"proto-socks5".to_vec());

    // 5c) HTTP CONNECT
    let mut http = connect_proxy(sidecar.proxy_port);
    let connect_head = format!(
        "CONNECT 127.0.0.1:{} HTTP/1.1\r\nHost: 127.0.0.1:{}\r\n\r\n",
        echo.port(),
        echo.port()
    );
    http.write_all(connect_head.as_bytes()).expect("写出 HTTP CONNECT");
    let mut head_buf = Vec::new();
    let mut byte = [0u8; 1];
    while !head_buf.ends_with(b"\r\n\r\n") {
        http.read_exact(&mut byte).expect("读取 HTTP 应答头失败");
        head_buf.push(byte[0]);
        assert!(head_buf.len() < 4096, "HTTP 应答头超长");
    }
    let head_text = String::from_utf8_lossy(&head_buf).to_string();
    assert!(head_text.contains("200"), "HTTP CONNECT 应返回 200，实际：{head_text}");
    http.write_all(b"proto-http").expect("写出 HTTP 数据");
    assert_eq!(read_exact_or_panic(&mut http, 10), b"proto-http".to_vec());
}

// ---------------------------------------------------------------------------
// 场景 6：真实子进程关闭 stdin 后 1000ms 内自动退出
// ---------------------------------------------------------------------------

#[test]
fn scenario_6_exit_after_stdin_close() {
    let dir = temp_dir();
    let config_path = dir.join("mc-net-router.toml");
    std::fs::write(&config_path, base_config("")).expect("写入退出测试配置失败");

    let mut child = Command::new(env!("CARGO_BIN_EXE_mc-net-router-core"))
        .env("MCNR_TOKEN", TOKEN)
        .env("MCNR_CONFIG", &config_path)
        .env("MCNR_LOG_LEVEL", "warn")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .expect("启动退出测试子进程失败");

    let stdout = child.stdout.take().expect("子进程缺少 stdout");
    read_handshake(stdout).expect("未收到 stdout 握手行");

    drop(child.stdin.take());
    let started = Instant::now();
    let mut exited = None;
    while started.elapsed() < Duration::from_millis(1000) {
        match child.try_wait() {
            Ok(Some(status)) => {
                exited = Some(status);
                break;
            }
            Ok(None) => std::thread::sleep(Duration::from_millis(20)),
            Err(err) => panic!("查询子进程状态失败：{err}"),
        }
    }
    if exited.is_none() {
        let _ = child.kill();
        let _ = child.wait();
    }
    assert!(
        exited.is_some(),
        "关闭 stdin 后子进程必须在 1000ms 内退出"
    );
}

// ---------------------------------------------------------------------------
// 场景 7：/watchdog 断开后伴生内核 1000ms 内自动退出
// ---------------------------------------------------------------------------

#[test]
fn scenario_7_watchdog_disconnect_exits_process() {
    let mut sidecar = start_sidecar(&base_config(""));
    let mut stream = StdTcpStream::connect(("127.0.0.1", sidecar.api_port)).expect("连接控制接口失败");
    stream
        .set_read_timeout(Some(Duration::from_secs(5)))
        .expect("设置读超时失败");
    let request = format!(
        "GET /watchdog HTTP/1.1\r\nHost: 127.0.0.1\r\nX-MCNR-Token: {}\r\nConnection: keep-alive\r\n\r\n",
        sidecar.token
    );
    stream.write_all(request.as_bytes()).expect("写入看门狗请求失败");
    let mut head = [0u8; 128];
    let read = stream.read(&mut head).expect("读取看门狗响应失败");
    let response = String::from_utf8_lossy(&head[..read]);
    assert!(
        response.starts_with("HTTP/1.1 200"),
        "看门狗接口应返回 200，实际：{response}"
    );

    // 主动关闭看门狗连接，模拟 javaw.exe 崩溃后内核收到 FIN/RST
    drop(stream);
    let started = Instant::now();
    let mut exited = None;
    while started.elapsed() < Duration::from_millis(1000) {
        match sidecar.child.try_wait() {
            Ok(Some(status)) => {
                exited = Some(status);
                break;
            }
            Ok(None) => std::thread::sleep(Duration::from_millis(20)),
            Err(err) => panic!("查询子进程状态失败：{err}"),
        }
    }
    if exited.is_none() {
        let _ = sidecar.child.kill();
        let _ = sidecar.child.wait();
    }
    assert!(
        exited.is_some(),
        "关闭 /watchdog 连接后伴生内核必须在 1000ms 内退出"
    );
}

// ---------------------------------------------------------------------------
// 场景 8：内嵌 Web 配置页、/api/config、/api/toggle 与 2 秒文件热重载
// ---------------------------------------------------------------------------

fn http_get_without_token(port: u16, path: &str) -> Option<String> {
    let mut stream = StdTcpStream::connect(("127.0.0.1", port)).ok()?;
    stream.set_read_timeout(Some(Duration::from_secs(10))).ok()?;
    let request = format!("GET {path} HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n");
    stream.write_all(request.as_bytes()).ok()?;
    let mut response = String::new();
    stream.read_to_string(&mut response).ok()?;
    Some(response)
}

#[test]
fn scenario_8_web_ui_config_toggle_and_file_hot_reload() {
    let dir = temp_dir();
    let config_path = dir.join("mc-net-router.toml");
    std::fs::write(&config_path, base_config("")).expect("写入测试配置失败");
    let mut child = Command::new(env!("CARGO_BIN_EXE_mc-net-router-core"))
        .env("MCNR_TOKEN", TOKEN)
        .env("MCNR_CONFIG", &config_path)
        .env("MCNR_LOG_LEVEL", "warn")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .expect("启动配置测试子进程失败");
    let stdout = child.stdout.take().expect("子进程缺少 stdout");
    let line = read_handshake(stdout).expect("未收到 stdout 握手行");
    let api_port = json_field(&line, "api_port").expect("握手行缺少 api_port");
    let _sidecar = Sidecar {
        child,
        proxy_port: 0,
        api_port,
        token: TOKEN.to_string(),
    };

    // /ui 允许通过 URL 查询参数 token 鉴权，并返回内嵌单页
    let ui = http_get_without_token(api_port, &format!("/ui?token={TOKEN}")).expect("请求 /ui 失败");
    assert!(ui.starts_with("HTTP/1.1 200"), "/ui 应返回 200：{ui}");
    assert!(ui.contains("MC-NET-ROUTER"), "/ui 应返回内嵌配置面板页面");
    assert!(ui.contains("text/html"), "/ui 应返回 HTML Content-Type");

    // /ui 无有效令牌必须拒绝
    let denied = http_get_without_token(api_port, "/ui?token=deadbeef").expect("请求 /ui 失败");
    assert!(denied.starts_with("HTTP/1.1 401"), "错误令牌访问 /ui 应返回 401");

    // GET /api/config 返回完整 JSON 视图
    let body = api_request(api_port, TOKEN, "GET", "/api/config", "").expect("请求 /api/config 失败");
    assert!(body.starts_with("HTTP/1.1 200"), "GET /api/config 应返回 200：{body}");
    assert!(body.contains("\"enabled\":true"), "默认配置应包含 enabled=true");
    assert!(body.contains("\"outbounds\""), "配置视图应包含出站表");
    assert!(body.contains("\"rules\""), "配置视图应包含规则表");

    // POST /api/toggle 关闭全局开关并验证自动写回
    let toggled = api_request(
        api_port,
        TOKEN,
        "POST",
        "/api/toggle",
        "{\"enabled\":false}",
    )
    .expect("请求 /api/toggle 失败");
    assert!(toggled.starts_with("HTTP/1.1 200"), "全局开关接口应返回 200：{toggled}");
    let after_toggle = api_request(api_port, TOKEN, "GET", "/api/config", "").expect("读取配置失败");
    assert!(after_toggle.contains("\"enabled\":false"), "全局开关应已关闭：{after_toggle}");
    let file_text = std::fs::read_to_string(&config_path).expect("读取写回配置文件失败");
    assert!(file_text.contains("enabled = false"), "开关必须写回 TOML 文件");

    // POST /api/toggle 写入逐服覆盖
    let override_resp = api_request(
        api_port,
        TOKEN,
        "POST",
        "/api/toggle",
        "{\"server\":\"MC.Example.COM:25565\",\"mode\":\"proxy\"}",
    )
    .expect("请求逐服切换失败");
    assert!(override_resp.starts_with("HTTP/1.1 200"), "逐服开关接口应返回 200：{override_resp}");
    let after_override = api_request(api_port, TOKEN, "GET", "/api/config", "").expect("读取配置失败");
    assert!(
        after_override.contains("mc.example.com:25565"),
        "逐服覆盖键应小写归一化：{after_override}"
    );

    // 外部直接修改 TOML，等待 2 秒文件监听自动热重载
    let next_text = "[general]\nfail_open = true\nlog_level = \"warn\"\nenabled = true\n\n\
[qos]\np2_limit_kbps_when_p0_active = 1024\np3_limit_kbps_when_p0_active = 256\n\
p3_max_concurrent = 4\np0_cooldown_ms = 200\n\n\
[outbounds.direct]\ntype = \"direct\"\n\n\
[server_overrides]\n\"hot.example.com\" = \"direct\"\n";
    std::fs::write(&config_path, next_text).expect("写入热重载测试配置失败");
    let deadline = Instant::now() + Duration::from_secs(5);
    let mut reloaded = false;
    while Instant::now() < deadline {
        if let Some(resp) = api_request(api_port, TOKEN, "GET", "/api/config", "") {
            if resp.contains("hot.example.com") && resp.contains("1024") {
                reloaded = true;
                break;
            }
        }
        std::thread::sleep(Duration::from_millis(200));
    }
    assert!(reloaded, "修改 MCNR_CONFIG 后 2 秒监听任务应自动热重载");
}

// ---------------------------------------------------------------------------
// 场景 9：出口地址置空走直连 + 长连接未断开前实时字节统计与连接日志
// ---------------------------------------------------------------------------

fn extract_json_u64_after(text: &str, anchor: &str, key: &str) -> Option<u64> {
    let anchor_pos = text.find(anchor)?;
    let object_start = text[..anchor_pos].rfind('{')?;
    let object_end = text[anchor_pos..].find('}')? + anchor_pos;
    let object = &text[object_start..=object_end];
    let key_index = object.find(key)? + key.len();
    let rest = object[key_index..].trim_start_matches(':');
    let digits: String = rest.chars().take_while(|ch| ch.is_ascii_digit()).collect();
    digits.parse::<u64>().ok()
}

#[test]
fn scenario_9_empty_outbound_direct_and_realtime_stats_logs() {
    let echo = spawn_echo_server();
    let rules = "[[rules]]\nname = \"游戏直连出口\"\npriority = \"P0\"\noutbound = \"game_socks5\"\n";
    let config = format!(
        "[general]\nfail_open = true\nlog_level = \"warn\"\n\n\
[rules_placeholder]\n\
[outbounds.game_socks5]\ntype = \"socks5\"\naddress = \"\"\n\n{rules}"
    )
    .replace("[rules_placeholder]\n", "");
    let sidecar = start_sidecar(&config);

    let mut stream = connect_proxy(sidecar.proxy_port);
    stream
        .write_all(&build_mcnr_request(&sidecar.token, 0x01, "127.0.0.1", echo.port(), META))
        .expect("写出 MCNR 请求失败");
    assert_eq!(read_mcnr_status(&mut stream), [0x4D, 0x00], "空地址出口应按直连放行");

    stream.write_all(b"live-stats").expect("写出实时统计测试数据");
    assert_eq!(
        read_exact_or_panic(&mut stream, 10),
        b"live-stats".to_vec(),
        "直连回显必须一致"
    );
    std::thread::sleep(Duration::from_millis(120));

    let stats = api_request(sidecar.api_port, &sidecar.token, "GET", "/stats", "")
        .expect("读取统计失败");
    assert!(stats.contains("\"logs\":["), "统计应包含连接日志数组：{stats}");
    let anchor = format!("\"target\":\"127.0.0.1:{}\"", echo.port());
    assert!(stats.contains(&anchor), "连接日志应包含本次目标：{stats}");
    assert!(stats.contains("\"via_proxy\":false"), "空地址出口日志应标记直连：{stats}");
    assert!(stats.contains("\"outbound\":\"direct\""), "空地址出口日志应标记 direct：{stats}");
    assert!(stats.contains("\"status\":\"active\""), "连接未断开前日志应为 active：{stats}");
    let up = extract_json_u64_after(&stats, &anchor, "\"up_bytes\"").unwrap_or(0);
    let down = extract_json_u64_after(&stats, &anchor, "\"down_bytes\"").unwrap_or(0);
    assert!(up >= 10, "未断开前日志上行字节应实时累加，实际 {up}");
    assert!(down >= 10, "未断开前日志下行字节应实时累加，实际 {down}");
    assert!(
        !stats.contains("\"total_up_bytes\":0"),
        "总上行字节应实时增长：{stats}"
    );

    drop(stream);
    std::thread::sleep(Duration::from_millis(120));
    let stats_closed = api_request(sidecar.api_port, &sidecar.token, "GET", "/stats", "")
        .expect("读取关闭后的统计失败");
    assert!(
        stats_closed.contains(&anchor),
        "关闭后日志仍应保留：{stats_closed}"
    );
}

// ---------------------------------------------------------------------------
// 场景 10：MC Handshake server_address 匹配逐服覆盖与 mc_status_ping P1 日志
// ---------------------------------------------------------------------------

#[test]
fn scenario_10_mc_host_override_and_ping_priority_logs() {
    let echo = spawn_echo_server();
    let config = format!(
        "[general]\nfail_open = true\nlog_level = \"warn\"\n\n\
[qos]\np2_limit_kbps_when_p0_active = 2048\np3_limit_kbps_when_p0_active = 512\n\
p3_max_concurrent = 4\np0_cooldown_ms = 200\n\n\
[outbounds.direct]\ntype = \"direct\"\n\n\
[outbounds.game_socks5]\ntype = \"socks5\"\naddress = \"127.0.0.1:1\"\n\n\
[server_overrides]\n\"mc.example.com\" = \"direct\"\n\n\
[[rules]]\nname = \"列表Ping\"\ntraffic_types = [\"mc_status_ping\"]\npriority = \"P1\"\noutbound = \"game_socks5\"\n\n\
[[rules]]\nname = \"兜底\"\npriority = \"P3\"\noutbound = \"game_socks5\"\n"
    );
    let sidecar = start_sidecar(&config);

    // 1) 目标为 IP 的握手，server_address 经清洗为 mc.example.com 后命中逐服覆盖 direct
    let ping = build_mc_handshake("MC.Example.COM.\0FML3", echo.port(), 1);
    let mut stream = connect_proxy(sidecar.proxy_port);
    stream
        .write_all(&build_mcnr_request(&sidecar.token, 0x01, "127.0.0.1", echo.port(), META))
        .expect("写出 MCNR 请求失败");
    assert_eq!(read_mcnr_status(&mut stream), [0x4D, 0x00], "握手应被接受");
    stream.write_all(&ping).expect("写出 MC 握手包");
    let echoed = read_exact_or_panic(&mut stream, ping.len());
    assert_eq!(echoed, ping, "命中逐服直连后握手应原样回显");

    // 2) 未命中逐服覆盖的 Ping 命中 P1 规则（上游不可达，日志标记 failed）
    let other = build_mc_handshake("other.example.com", echo.port(), 1);
    let mut second = connect_proxy(sidecar.proxy_port);
    second
        .write_all(&build_mcnr_request(&sidecar.token, 0x01, "127.0.0.1", echo.port(), META))
        .expect("写出第二个 MCNR 请求失败");
    assert_eq!(read_mcnr_status(&mut second), [0x4D, 0x00], "第二次握手应被接受");
    second.write_all(&other).expect("写出第二个握手包");
    std::thread::sleep(Duration::from_millis(350));

    let stats = api_request(sidecar.api_port, &sidecar.token, "GET", "/stats", "")
        .expect("读取统计失败");
    let override_anchor = format!("\"target\":\"mc.example.com:{}\"", echo.port());
    assert!(stats.contains(&override_anchor), "嗅探域名命中逐服覆盖并展示域名目标：{stats}");
    let ping_anchor = format!("\"target\":\"127.0.0.1:{}\"", echo.port());
    assert!(
        stats.contains(&ping_anchor),
        "纯 IP 且未命中域名规则/逐服覆盖时日志应展示原始 IP:port：{stats}"
    );
    assert!(stats.contains("\"priority\":\"P1\""), "未命中逐服覆盖的 Ping 应标记 P1：{stats}");
    assert!(stats.contains("\"protocol\":\"TCP\""), "连接日志应保留 TCP 协议标签：{stats}");
    drop(stream);
    drop(second);
}

// ---------------------------------------------------------------------------
// 场景 11：登录验证域名规则与服务器列表 Ping 规则可独立命中
// ---------------------------------------------------------------------------

#[test]
fn scenario_11_login_domain_and_ping_rules_match_independently() {
    let echo = spawn_echo_server();
    let config = "[general]\nfail_open = true\nlog_level = \"warn\"\n\n\
[qos]\np2_limit_kbps_when_p0_active = 2048\np3_limit_kbps_when_p0_active = 512\n\
p3_max_concurrent = 4\np0_cooldown_ms = 200\n\n\
[outbounds.direct]\ntype = \"direct\"\n\n\
[outbounds.game_socks5]\ntype = \"socks5\"\naddress = \"127.0.0.1:1\"\n\n\
[[rules]]\nname = \"登录验证服务\"\ndomains = [\"sessionserver.mojang.com\", \"api.minecraftservices.com\", \"authserver.mojang.com\"]\npriority = \"P1\"\noutbound = \"game_socks5\"\n\n\
[[rules]]\nname = \"服务器列表Ping\"\ntraffic_types = [\"mc_status_ping\"]\npriority = \"P1\"\noutbound = \"game_socks5\"\n\n\
[[rules]]\nname = \"兜底\"\npriority = \"P3\"\noutbound = \"direct\"\n";
    let sidecar = start_sidecar(config);

    // 1) 仅命中登录验证域名规则（无 traffic_type）
    let mut login = connect_proxy(sidecar.proxy_port);
    login
        .write_all(&build_mcnr_request(
            &sidecar.token,
            0x01,
            "sessionserver.mojang.com",
            25565,
            META,
        ))
        .expect("写出登录域名请求失败");
    assert_eq!(read_mcnr_status(&mut login), [0x4D, 0x00], "登录域名连接应进入转发阶段");
    let _ = login.write_all(b"x");
    std::thread::sleep(Duration::from_millis(260));

    // 2) 仅命中服务器列表 Ping 规则（域名不匹配登录验证规则）
    let ping = build_mc_handshake("ping.example.com", echo.port(), 1);
    let mut pinger = connect_proxy(sidecar.proxy_port);
    pinger
        .write_all(&build_mcnr_request(&sidecar.token, 0x01, "127.0.0.1", echo.port(), META))
        .expect("写出 Ping 请求失败");
    assert_eq!(read_mcnr_status(&mut pinger), [0x4D, 0x00], "Ping 握手应被接受");
    pinger.write_all(&ping).expect("写出列表 Ping 握手包");
    std::thread::sleep(Duration::from_millis(320));

    let stats = api_request(sidecar.api_port, &sidecar.token, "GET", "/stats", "")
        .expect("读取统计失败");
    assert!(
        stats.contains("\"target\":\"sessionserver.mojang.com:25565\""),
        "登录验证域名规则应独立命中：{stats}"
    );
    assert!(
        stats.contains(&format!("\"target\":\"127.0.0.1:{}\"", echo.port())),
        "Ping 规则应独立命中且纯 IP 未命中域名规则时展示原始 IP:port：{stats}"
    );
    assert!(
        stats.matches("\"priority\":\"P1\"").count() >= 2,
        "两条规则均应记录 P1 优先级：{stats}"
    );
    drop(login);
    drop(pinger);
}

// ---------------------------------------------------------------------------
// 场景 12：SOCKS5 纯 IP 目标两阶段 TLS SNI 嗅探命中域名规则
// ---------------------------------------------------------------------------

fn build_tls_client_hello(sni: &str) -> Vec<u8> {
    let host = sni.as_bytes();
    let mut sni_entry = Vec::new();
    sni_entry.push(0x00);
    sni_entry.extend_from_slice(&(host.len() as u16).to_be_bytes());
    sni_entry.extend_from_slice(host);
    let mut server_name_list = Vec::new();
    server_name_list.extend_from_slice(&(sni_entry.len() as u16).to_be_bytes());
    server_name_list.extend_from_slice(&sni_entry);
    let mut ext = Vec::new();
    ext.extend_from_slice(&0x0000u16.to_be_bytes());
    ext.extend_from_slice(&(server_name_list.len() as u16).to_be_bytes());
    ext.extend_from_slice(&server_name_list);
    let mut extensions = Vec::new();
    extensions.extend_from_slice(&(ext.len() as u16).to_be_bytes());
    extensions.extend_from_slice(&ext);

    let mut body = Vec::new();
    body.extend_from_slice(&[0x03, 0x03]);
    body.extend_from_slice(&[0u8; 32]);
    body.push(0);
    body.extend_from_slice(&0x0002u16.to_be_bytes());
    body.extend_from_slice(&[0x13, 0x01]);
    body.push(1);
    body.push(0);
    body.extend_from_slice(&extensions);

    let mut handshake = Vec::new();
    handshake.push(0x01);
    handshake.push(((body.len() >> 16) & 0xFF) as u8);
    handshake.push(((body.len() >> 8) & 0xFF) as u8);
    handshake.push((body.len() & 0xFF) as u8);
    handshake.extend_from_slice(&body);

    let mut record = Vec::new();
    record.push(0x16);
    record.extend_from_slice(&[0x03, 0x01]);
    record.extend_from_slice(&(handshake.len() as u16).to_be_bytes());
    record.extend_from_slice(&handshake);
    record
}

#[test]
fn scenario_12_socks5_pure_ip_sni_rule_and_log_target() {
    let echo = spawn_echo_server();
    let config = "[general]\nfail_open = true\nlog_level = \"warn\"\n\n\
[qos]\np2_limit_kbps_when_p0_active = 2048\np3_limit_kbps_when_p0_active = 512\n\
p3_max_concurrent = 4\np0_cooldown_ms = 200\n\n\
[outbounds.direct]\ntype = \"direct\"\n\n\
[outbounds.game_socks5]\ntype = \"socks5\"\naddress = \"127.0.0.1:1\"\n\n\
[[rules]]\nname = \"Mojang 登录域名\"\ndomains = [\"api.minecraftservices.com\"]\npriority = \"P1\"\noutbound = \"game_socks5\"\n\n\
[[rules]]\nname = \"兜底\"\npriority = \"P3\"\noutbound = \"direct\"\n";
    let sidecar = start_sidecar(config);

    let mut stream = connect_proxy(sidecar.proxy_port);
    stream.write_all(&[0x05, 0x01, 0x00]).expect("写出 SOCKS5 握手失败");
    assert_eq!(read_exact_or_panic(&mut stream, 2), vec![0x05, 0x00], "SOCKS5 方法协商应通过");
    let mut connect = vec![0x05, 0x01, 0x00, 0x01];
    connect.extend_from_slice(&[127, 0, 0, 1]);
    connect.extend_from_slice(&echo.port().to_be_bytes());
    stream.write_all(&connect).expect("写出 SOCKS5 CONNECT 失败");
    let response = read_exact_or_panic(&mut stream, 10);
    assert_eq!(response[0], 0x05, "应返回 SOCKS5 应答版本 5");
    assert_eq!(response[1], 0x00, "两阶段策略应先回复成功以接收首包");

    let hello = build_tls_client_hello("api.minecraftservices.com");
    stream.write_all(&hello).expect("写出 TLS ClientHello 失败");
    std::thread::sleep(Duration::from_millis(320));

    let stats = api_request(sidecar.api_port, &sidecar.token, "GET", "/stats", "")
        .expect("读取统计失败");
    let anchor = format!("\"target\":\"api.minecraftservices.com:{}\"", echo.port());
    assert!(stats.contains(&anchor), "纯 IP SOCKS5 嗅探 SNI 后日志应展示域名目标：{stats}");
    assert!(stats.contains("\"priority\":\"P1\""), "应命中 P1 域名规则：{stats}");
    assert!(stats.contains("\"protocol\":\"SOCKS5\""), "连接日志协议应为 SOCKS5：{stats}");
    assert!(stats.contains("\"via_proxy\":true"), "命中代理规则应标记 via_proxy=true：{stats}");
    drop(stream);
}

// ---------------------------------------------------------------------------
// 场景 13：纯 IP SOCKS5 未命中域名规则的 TLS SNI 仍展示真实域名
// ---------------------------------------------------------------------------

#[test]
fn scenario_13_socks5_pure_ip_unlisted_sni_direct_log_target() {
    let echo = spawn_echo_server();
    let rules = "[[rules]]\nname = \"兜底直连\"\npriority = \"P3\"\noutbound = \"direct\"\n";
    let sidecar = start_sidecar(&base_config(rules));

    let mut stream = connect_proxy(sidecar.proxy_port);
    stream.write_all(&[0x05, 0x01, 0x00]).expect("写出 SOCKS5 握手失败");
    assert_eq!(read_exact_or_panic(&mut stream, 2), vec![0x05, 0x00], "SOCKS5 方法协商应通过");
    let mut connect = vec![0x05, 0x01, 0x00, 0x01];
    connect.extend_from_slice(&[127, 0, 0, 1]);
    connect.extend_from_slice(&echo.port().to_be_bytes());
    stream.write_all(&connect).expect("写出 SOCKS5 CONNECT 失败");
    let response = read_exact_or_panic(&mut stream, 10);
    assert_eq!(response[1], 0x00, "两阶段策略应先回复成功以接收首包");

    let hello = build_tls_client_hello("unlisted.example.org");
    stream.write_all(&hello).expect("写出 TLS ClientHello 失败");
    std::thread::sleep(Duration::from_millis(400));

    let stats = api_request(sidecar.api_port, &sidecar.token, "GET", "/stats", "")
        .expect("读取统计失败");
    let anchor = format!("\"target\":\"unlisted.example.org:{}\"", echo.port());
    assert!(
        stats.contains(&anchor),
        "未命中域名规则的 TLS SNI 日志目标仍应展示真实域名：{stats}"
    );
    assert!(stats.contains("\"priority\":\"P3\""), "未命中规则应走默认 P3：{stats}");
    assert!(stats.contains("\"outbound\":\"direct\""), "默认出口应为 direct：{stats}");
    assert!(stats.contains("\"via_proxy\":false"), "直连日志应标记 via_proxy=false：{stats}");
    drop(stream);
}

// ---------------------------------------------------------------------------
// 场景 14：回环入站大载荷经分级缓冲转发后数据完整
// ---------------------------------------------------------------------------

#[test]
fn scenario_14_loopback_large_payload_integrity() {
    let echo = spawn_echo_server();
    let rules = "[[rules]]\nname = \"兜底直连\"\npriority = \"P3\"\noutbound = \"direct\"\n";
    let sidecar = start_sidecar(&base_config(rules));

    let mut stream = connect_proxy(sidecar.proxy_port);
    stream
        .write_all(&build_mcnr_request(&sidecar.token, 0x01, "127.0.0.1", echo.port(), META))
        .expect("写出 MCNR 请求失败");
    assert_eq!(read_mcnr_status(&mut stream), [0x4D, 0x00], "回环连接应被接受");

    let payload = (0..(64 * 1024)).map(|index| (index % 251) as u8).collect::<Vec<u8>>();
    stream.write_all(&payload).expect("写出大载荷失败");
    let echoed = read_exact_or_panic(&mut stream, payload.len());
    assert_eq!(echoed, payload, "回环大载荷经转发后必须逐字节一致");
    drop(stream);
}

// ---------------------------------------------------------------------------
// Web UI 双语标记静态门禁
// ---------------------------------------------------------------------------

#[test]
fn test_web_ui_bilingual_markers_present() {
    let html = include_str!("../src/web_ui.html");
    assert!(html.contains("const I18N = {"), "Web 面板必须内置 I18N 字典");
    assert!(html.contains("mcnr_lang"), "Web 面板必须支持 localStorage 语言记忆");
    assert!(html.contains("get('lang')"), "Web 面板必须支持 ?lang= 查询参数");
    assert!(html.contains("id=\"langToggle\""), "Web 面板必须提供语言切换按钮");
    assert!(html.contains("currentLang = detectInitialLang()"), "Web 面板必须按优先级初始化语言");
}

//! 路由决策、连接会话统计与双向转发调度。

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;

use dashmap::DashMap;
use tokio::io::AsyncWriteExt;
use tokio::net::TcpStream;
use tokio::sync::{Mutex, OwnedSemaphorePermit, RwLock, Semaphore};

use crate::config::{Config, MatchContext, Priority, ServerOverride};
use crate::outbound::{self, OutboundError, OutboundTransport, UdpChannel};
use crate::protocol::mcnr;
use crate::protocol::sniffer::TrafficType;
use crate::qos::{self, P0Guard, P0Tracker, QosManager};
use crate::tag_cache::TagCache;

/// 单条会话计数器。
#[derive(Default)]
pub struct ConnCounters {
    active: AtomicU64,
    up_bytes: AtomicU64,
    down_bytes: AtomicU64,
}

/// 会话守卫：析构时自动递减活跃连接数。
pub struct ConnSession {
    counters: Arc<ConnCounters>,
    key: String,
}

impl ConnSession {
    /// 累计上行字节。
    pub fn add_up(&self, bytes: u64) {
        self.counters.up_bytes.fetch_add(bytes, Ordering::Relaxed);
    }

    /// 累计下行字节。
    pub fn add_down(&self, bytes: u64) {
        self.counters.down_bytes.fetch_add(bytes, Ordering::Relaxed);
    }
}

impl Drop for ConnSession {
    fn drop(&mut self) {
        self.counters.active.fetch_sub(1, Ordering::SeqCst);
        tracing::trace!(connection = %self.key, "连接会话结束");
    }
}

/// 全局统计聚合器。
#[derive(Default)]
pub struct Stats {
    conns: DashMap<String, Arc<ConnCounters>>,
    traffic: DashMap<String, u64>,
}

impl Stats {
    /// 开启一条会话并累加活跃计数。
    pub fn open(&self, mod_id: &str, priority: Priority, outbound: &str) -> Arc<ConnSession> {
        let key = format!("{mod_id}|{}|{outbound}", priority.as_str());
        let counters = {
            let entry = self
                .conns
                .entry(key.clone())
                .or_insert_with(|| Arc::new(ConnCounters::default()));
            Arc::clone(entry.value())
        };
        counters.active.fetch_add(1, Ordering::SeqCst);
        Arc::new(ConnSession { counters, key })
    }

    /// 记录一次流量类型判定。
    pub fn record_traffic(&self, traffic_type: &str) {
        let mut entry = self.traffic.entry(traffic_type.to_string()).or_insert(0);
        *entry += 1;
    }

    /// 生成 `/stats` 的 JSON 快照。
    pub fn snapshot(&self, active_p0: usize) -> serde_json::Value {
        let mut connections = Vec::new();
        let mut total_up: u64 = 0;
        let mut total_down: u64 = 0;
        for entry in self.conns.iter() {
            let up = entry.value().up_bytes.load(Ordering::Relaxed);
            let down = entry.value().down_bytes.load(Ordering::Relaxed);
            total_up += up;
            total_down += down;
            let mut parts = entry.key().splitn(3, '|');
            let mod_id = parts.next().unwrap_or("unknown").to_string();
            let priority = parts.next().unwrap_or("P3").to_string();
            let outbound = parts.next().unwrap_or("direct").to_string();
            connections.push(serde_json::json!({
                "mod": mod_id,
                "priority": priority,
                "outbound": outbound,
                "active": entry.value().active.load(Ordering::Relaxed),
                "up_bytes": up,
                "down_bytes": down,
            }));
        }
        let mut traffic_types = serde_json::Map::new();
        for entry in self.traffic.iter() {
            traffic_types.insert(entry.key().clone(), serde_json::json!(*entry.value()));
        }
        serde_json::json!({
            "active_p0": active_p0,
            "total_up_bytes": total_up,
            "total_down_bytes": total_down,
            "connections": connections,
            "traffic_types": traffic_types,
        })
    }
}

/// 单次连接的路由决策结果。
#[derive(Debug, Clone)]
pub struct ConnectionPlan {
    /// 发起流量的 modId。
    pub mod_id: String,
    /// 命中规则的优先级。
    pub priority: Priority,
    /// 出站名称（`reject` 表示阻断）。
    pub outbound: String,
    /// 嗅探得到的流量类型。
    pub traffic_type: Option<TrafficType>,
}

impl ConnectionPlan {
    /// 是否命中拒绝规则。
    pub fn is_reject(&self) -> bool {
        self.outbound.eq_ignore_ascii_case("reject")
    }
}

struct P3State {
    limit: usize,
    semaphore: Arc<Semaphore>,
}

/// 路由核心：持有配置、出站表、统计、标签缓存与 QoS 组件。
pub struct Router {
    config: Arc<RwLock<Config>>,
    transports: Arc<RwLock<HashMap<String, Arc<dyn OutboundTransport>>>>,
    stats: Arc<Stats>,
    tags: Arc<TagCache>,
    p0: Arc<P0Tracker>,
    qos: Arc<QosManager>,
    p3: Arc<Mutex<P3State>>,
    config_path: PathBuf,
    token: [u8; 16],
}

impl Router {
    /// 创建路由核心。
    pub fn new(config: Config, token: [u8; 16], config_path: PathBuf) -> Arc<Self> {
        let cooldown = Duration::from_millis(config.qos.p0_cooldown_ms);
        let limit = config.qos.p3_max_concurrent.max(1);
        let transports = build_transports(&config);
        let p0 = Arc::new(P0Tracker::new(cooldown));
        let qos = QosManager::new(
            Arc::clone(&p0),
            config.qos.p2_limit_kbps_when_p0_active,
            config.qos.p3_limit_kbps_when_p0_active,
        );
        Arc::new(Router {
            config: Arc::new(RwLock::new(config)),
            transports: Arc::new(RwLock::new(transports)),
            stats: Arc::new(Stats::default()),
            tags: Arc::new(TagCache::new(Duration::from_secs(5))),
            p0,
            qos,
            p3: Arc::new(Mutex::new(P3State {
                limit,
                semaphore: Arc::new(Semaphore::new(limit)),
            })),
            config_path,
            token,
        })
    }

    /// 16 字节鉴权令牌。
    pub fn token(&self) -> &[u8; 16] {
        &self.token
    }

    /// 统计聚合器。
    pub fn stats(&self) -> &Arc<Stats> {
        &self.stats
    }

    /// 标签缓存。
    pub fn tags(&self) -> &Arc<TagCache> {
        &self.tags
    }

    /// P0 计数器。
    pub fn p0(&self) -> &Arc<P0Tracker> {
        &self.p0
    }

    /// 依据上下文匹配规则并生成连接计划；全局关闭与逐服覆盖优先于普通规则。
    pub async fn decide(&self, ctx: &MatchContext<'_>) -> ConnectionPlan {
        let config = self.config.read().await;
        let mod_id = if ctx.mod_id.is_empty() {
            "unknown".to_string()
        } else {
            ctx.mod_id.to_string()
        };
        let traffic_type = ctx.traffic_type.and_then(traffic_type_from_str);
        if !config.general.enabled {
            return ConnectionPlan {
                mod_id,
                priority: Priority::P3,
                outbound: "direct".to_string(),
                traffic_type,
            };
        }
        if let (Some(host), Some(port)) = (ctx.host, ctx.port) {
            match config.server_override(host, port) {
                Some(ServerOverride::Proxy) => {
                    return ConnectionPlan {
                        mod_id,
                        priority: Priority::P0,
                        outbound: "game_socks5".to_string(),
                        traffic_type,
                    };
                }
                Some(ServerOverride::Direct) => {
                    return ConnectionPlan {
                        mod_id,
                        priority: Priority::P0,
                        outbound: "direct".to_string(),
                        traffic_type,
                    };
                }
                None => {}
            }
        }
        match config.match_rule(ctx) {
            Some(rule) => ConnectionPlan {
                mod_id,
                priority: rule.priority,
                outbound: if rule.outbound.is_empty() {
                    "direct".to_string()
                } else {
                    rule.outbound.clone()
                },
                traffic_type,
            },
            None => ConnectionPlan {
                mod_id,
                priority: Priority::P3,
                outbound: "direct".to_string(),
                traffic_type,
            },
        }
    }

    /// 读取当前配置快照（供本地控制接口返回完整 JSON）。
    pub async fn config_snapshot(&self) -> Config {
        self.config.read().await.clone()
    }

    /// 校验并原子写回新配置，随后立即热重载生效。
    pub async fn apply_config(&self, fresh: Config) -> Result<(), String> {
        let path = self.config_path.clone();
        fresh.save_atomic(&path)?;
        self.reload().await
    }

    /// 取出指定名称的出站实现，未知名回退为直连。
    pub async fn transport(&self, name: &str) -> Arc<dyn OutboundTransport> {
        let guards = self.transports.read().await;
        if let Some(found) = guards.get(name) {
            return Arc::clone(found);
        }
        drop(guards);
        match name.to_ascii_lowercase().as_str() {
            "reject" => Arc::new(outbound::RejectOutbound),
            _ => Arc::new(outbound::direct::DirectOutbound),
        }
    }

    /// 热重载配置文件与出站表（不中断已建立的连接）。
    pub async fn reload(&self) -> Result<(), String> {
        let path = self.config_path.clone();
        if path.as_os_str().is_empty() {
            return Err("配置热重载失败：未记录配置文件路径".to_string());
        }
        let fresh = crate::config::load_or_create(&path);
        let transports = build_transports(&fresh);
        // 限速参数即时生效：已在转发中的连接会在下一个数据块前读到新值
        self.qos.update_limits(
            fresh.qos.p2_limit_kbps_when_p0_active,
            fresh.qos.p3_limit_kbps_when_p0_active,
        );
        {
            let mut config = self.config.write().await;
            *config = fresh;
        }
        {
            let mut table = self.transports.write().await;
            *table = transports;
        }
        tracing::info!("配置热重载完成");
        Ok(())
    }

    async fn acquire_p3(&self) -> Option<OwnedSemaphorePermit> {
        let wanted = {
            let config = self.config.read().await;
            config.qos.p3_max_concurrent.max(1)
        };
        let semaphore = {
            let mut state = self.p3.lock().await;
            if state.limit != wanted {
                state.limit = wanted;
                state.semaphore = Arc::new(Semaphore::new(wanted));
                tracing::info!("P3 并发上限已调整为 {wanted}");
            }
            Arc::clone(&state.semaphore)
        };
        semaphore.acquire_owned().await.ok()
    }

    /// 开始一次连接：登记统计、按优先级占用 P0/P3 配额并计算限速器。
    pub async fn begin(self: &Arc<Self>, plan: ConnectionPlan) -> ProxyConnection {
        let permit = if plan.priority == Priority::P3 {
            self.acquire_p3().await
        } else {
            None
        };
        let p0_guard = if plan.priority == Priority::P0 {
            Some(self.p0.enter())
        } else {
            None
        };
        if let Some(kind) = plan.traffic_type {
            self.stats.record_traffic(kind.as_str());
        }
        let session = self.stats.open(&plan.mod_id, plan.priority, &plan.outbound);
        ProxyConnection {
            router: Arc::clone(self),
            plan,
            session,
            permit,
            p0_guard,
            qos: Arc::clone(&self.qos),
        }
    }
}

/// 单条连接的生命周期载体。
pub struct ProxyConnection {
    router: Arc<Router>,
    plan: ConnectionPlan,
    session: Arc<ConnSession>,
    permit: Option<OwnedSemaphorePermit>,
    p0_guard: Option<P0Guard>,
    qos: Arc<QosManager>,
}

impl ProxyConnection {
    /// 建立上游 TCP 连接并开启 `TCP_NODELAY`。
    pub async fn connect_tcp(&self, host: &str, port: u16) -> Result<TcpStream, OutboundError> {
        let transport = self.router.transport(&self.plan.outbound).await;
        let stream = transport.connect_tcp(host, port).await?;
        if let Err(err) = qos::apply_tcp_nodelay(&stream) {
            tracing::debug!("设置 TCP_NODELAY 失败：{err}");
        }
        Ok(stream)
    }

    /// 打开上游 UDP 通道。
    pub async fn open_udp(&self, host: &str, port: u16) -> Result<UdpChannel, OutboundError> {
        let transport = self.router.transport(&self.plan.outbound).await;
        transport.open_udp(host, port).await
    }

    /// 双向字节流转发；`early_c2s` / `early_s2c` 为已缓冲但尚未发出的首批字节。
    pub async fn pump(
        self,
        client: TcpStream,
        upstream: TcpStream,
        early_c2s: Vec<u8>,
        early_s2c: Vec<u8>,
    ) -> std::io::Result<()> {
        let _permit = self.permit;
        let _p0_guard = self.p0_guard;
        let session = Arc::clone(&self.session);
        let qos = Arc::clone(&self.qos);
        let priority = self.plan.priority;

        let (client_reader, mut client_writer) = client.into_split();
        let (upstream_reader, mut upstream_writer) = upstream.into_split();

        if !early_c2s.is_empty() {
            upstream_writer.write_all(&early_c2s).await?;
            upstream_writer.flush().await?;
            session.add_up(early_c2s.len() as u64);
        }
        if !early_s2c.is_empty() {
            client_writer.write_all(&early_s2c).await?;
            client_writer.flush().await?;
            session.add_down(early_s2c.len() as u64);
        }

        let up_session = Arc::clone(&session);
        let down_session = Arc::clone(&session);
        let down_qos = Arc::clone(&qos);
        let client_to_upstream = tokio::spawn(async move {
            // 上行方向不参与让路限速，仅 P2/P3 的下行带宽需要为 P0 让路
            let result = qos::copy_with_limit(client_reader, upstream_writer, None, priority).await;
            if let Ok(bytes) = result {
                up_session.add_up(bytes);
            }
            result
        });
        let upstream_to_client = tokio::spawn(async move {
            let result =
                qos::copy_with_limit(upstream_reader, client_writer, Some(down_qos), priority).await;
            if let Ok(bytes) = result {
                down_session.add_down(bytes);
            }
            result
        });

        let mut failure: Option<std::io::Error> = None;
        match client_to_upstream.await {
            Ok(Ok(_)) => {}
            Ok(Err(err)) => failure = Some(err),
            Err(err) => tracing::debug!("上行转发任务异常：{err}"),
        }
        match upstream_to_client.await {
            Ok(Ok(_)) => {}
            Ok(Err(err)) => {
                if failure.is_none() {
                    failure = Some(err);
                }
            }
            Err(err) => tracing::debug!("下行转发任务异常：{err}"),
        }
        match failure {
            Some(err) => Err(err),
            None => Ok(()),
        }
    }

    /// UDP 帧流双向转发（MCNR `Mode == 0x02`）。
    pub async fn pump_udp(self, client: TcpStream, channel: UdpChannel) -> std::io::Result<()> {
        let _permit = self.permit;
        let _p0_guard = self.p0_guard;
        let session = Arc::clone(&self.session);

        let (mut client_reader, mut client_writer) = client.into_split();
        let (to_upstream_tx, mut to_upstream_rx) = tokio::sync::mpsc::channel::<Vec<u8>>(64);
        let (from_upstream_tx, mut from_upstream_rx) = tokio::sync::mpsc::channel::<Vec<u8>>(64);

        let relay_session = Arc::clone(&session);
        let relay = tokio::spawn(async move {
            let mut channel = channel;
            let mut pending: Option<Vec<u8>> = None;
            let mut shutdown = false;
            while !shutdown {
                if let Some(payload) = pending.take() {
                    if let Err(err) = channel.send(&payload).await {
                        tracing::warn!("UDP 发送失败：{err}");
                        shutdown = true;
                    } else {
                        relay_session.add_up(payload.len() as u64);
                    }
                }
                if shutdown {
                    break;
                }
                tokio::select! {
                    incoming = to_upstream_rx.recv() => {
                        match incoming {
                            Some(payload) => pending = Some(payload),
                            None => shutdown = true,
                        }
                    }
                    received = async {
                        let mut buf = vec![0u8; mcnr::MAX_UDP_PAYLOAD + 1];
                        match channel.recv(&mut buf).await {
                            Ok(len) => {
                                buf.truncate(len);
                                Ok::<Vec<u8>, OutboundError>(buf)
                            }
                            Err(err) => Err(err),
                        }
                    } => {
                        match received {
                            Ok(payload) => {
                                if payload.is_empty() {
                                    // 空载荷或超长丢弃帧，继续等待下一帧
                                } else {
                                    relay_session.add_down(payload.len() as u64);
                                    if from_upstream_tx.send(payload).await.is_err() {
                                        shutdown = true;
                                    }
                                }
                            }
                            Err(err) => {
                                tracing::warn!("UDP 接收失败：{err}");
                                shutdown = true;
                            }
                        }
                    }
                }
            }
        });

        let reader_task = tokio::spawn(async move {
            let mut buf = vec![0u8; mcnr::MAX_UDP_PAYLOAD + 1];
            loop {
                match mcnr::read_udp_frame(&mut client_reader, &mut buf).await {
                    Ok(0) => {}
                    Ok(len) => {
                        if to_upstream_tx.send(buf[..len].to_vec()).await.is_err() {
                            break;
                        }
                    }
                    Err(_) => break,
                }
            }
        });

        let writer_task = tokio::spawn(async move {
            while let Some(payload) = from_upstream_rx.recv().await {
                // 显式标注帧类型，避免解构时被推断为未定长切片 [u8]
                let frame: Vec<u8> = match mcnr::encode_udp_frame(payload.as_slice()) {
                    Ok(encoded) => encoded,
                    Err(err) => {
                        tracing::warn!("UDP 回包编码失败：{err}");
                        break;
                    }
                };
                if client_writer.write_all(&frame).await.is_err() {
                    break;
                }
                if client_writer.flush().await.is_err() {
                    break;
                }
            }
        });

        let _ = relay.await;
        reader_task.abort();
        writer_task.abort();
        Ok(())
    }
}

fn traffic_type_from_str(value: &str) -> Option<TrafficType> {
    match value {
        "mc_game_play" => Some(TrafficType::McGamePlay),
        "mc_status_ping" => Some(TrafficType::McStatusPing),
        "asset_download" => Some(TrafficType::AssetDownload),
        _ => None,
    }
}

fn build_transports(config: &Config) -> HashMap<String, Arc<dyn OutboundTransport>> {
    let mut table: HashMap<String, Arc<dyn OutboundTransport>> = HashMap::new();
    table.insert(
        "direct".to_string(),
        Arc::new(outbound::direct::DirectOutbound),
    );
    table.insert("reject".to_string(), Arc::new(outbound::RejectOutbound));
    for (name, outbound_config) in config.outbounds.iter() {
        table.insert(name.clone(), outbound::build(outbound_config));
    }
    table
}

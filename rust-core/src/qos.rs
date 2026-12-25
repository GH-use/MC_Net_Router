//! QoS 组件（project-docs 第 5.7 节）：
//! P0 原子计数与冷却窗口、`QosManager` 统一状态、P2/P3 流中动态令牌桶限速。

use std::io;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::sync::Mutex as AsyncMutex;

use crate::config::Priority;

/// P0/P1 低延迟转发的分片大小（16 KiB）。
const COPY_CHUNK_FAST: usize = 16 * 1024;
/// P2/P3 批量下载转发的分片大小（32 KiB）。
const COPY_CHUNK_BULK: usize = 32 * 1024;

fn copy_chunk_size(priority: Priority) -> usize {
    match priority {
        Priority::P0 | Priority::P1 => COPY_CHUNK_FAST,
        _ => COPY_CHUNK_BULK,
    }
}

struct BucketState {
    tokens: f64,
    last: Instant,
}

/// 异步令牌桶限速器：按字节速率平滑放行。
pub struct RateLimiter {
    rate_bytes_per_sec: f64,
    capacity: f64,
    state: AsyncMutex<BucketState>,
}

impl RateLimiter {
    /// 以 KB/s 创建限速器；`kbps` 为 0 时按 1 KB/s 处理，避免除零。
    pub fn new(kbps: u32) -> Self {
        let rate = (kbps.max(1) as f64) * 1024.0;
        RateLimiter {
            rate_bytes_per_sec: rate,
            capacity: (rate / 8.0).max(COPY_CHUNK_BULK as f64),
            state: AsyncMutex::new(BucketState {
                tokens: 0.0,
                last: Instant::now(),
            }),
        }
    }

    /// 申请 `bytes` 个字节的发送许可，不足时按速率休眠等待。
    pub async fn acquire(&self, bytes: usize) {
        let need = bytes.max(1) as f64;
        loop {
            let wait_seconds = {
                let mut state = self.state.lock().await;
                let now = Instant::now();
                let elapsed = now.duration_since(state.last).as_secs_f64();
                state.last = now;
                state.tokens = (state.tokens + elapsed * self.rate_bytes_per_sec).min(self.capacity);
                if state.tokens >= need {
                    state.tokens -= need;
                    return;
                }
                (need - state.tokens) / self.rate_bytes_per_sec
            };
            let sleep_for = Duration::from_secs_f64(wait_seconds.max(0.001));
            tokio::time::sleep(sleep_for).await;
        }
    }
}

/// P0 活跃计数与冷却窗口。
pub struct P0Tracker {
    active: AtomicUsize,
    zero_since: Mutex<Option<Instant>>,
    cooldown: Duration,
}

impl P0Tracker {
    /// 创建计数器，`cooldown` 为 P0 归零后的限速保持窗口。
    pub fn new(cooldown: Duration) -> Self {
        P0Tracker {
            active: AtomicUsize::new(0),
            zero_since: Mutex::new(None),
            cooldown,
        }
    }

    /// 进入 P0 作用域，返回的守卫析构时自动减计数。
    pub fn enter(self: &Arc<Self>) -> P0Guard {
        self.active.fetch_add(1, Ordering::Relaxed);
        if let Ok(mut guard) = self.zero_since.lock() {
            *guard = None;
        }
        P0Guard {
            tracker: Arc::clone(self),
            active: true,
        }
    }

    /// 当前活跃 P0 连接数。
    pub fn active_count(&self) -> usize {
        self.active.load(Ordering::Relaxed)
    }

    /// P0 是否处于活跃或冷却窗口内（决定 P2/P3 是否限速）。
    pub fn p0_busy(&self) -> bool {
        if self.active.load(Ordering::Relaxed) > 0 {
            return true;
        }
        match self.zero_since.lock() {
            Ok(guard) => match *guard {
                Some(stamp) => stamp.elapsed() < self.cooldown,
                None => false,
            },
            Err(_) => false,
        }
    }
}

/// P0 守卫：析构时递减活跃计数，归零时记录冷却起点。
pub struct P0Guard {
    tracker: Arc<P0Tracker>,
    active: bool,
}

impl Drop for P0Guard {
    fn drop(&mut self) {
        if !self.active {
            return;
        }
        self.active = false;
        let previous = self.tracker.active.fetch_sub(1, Ordering::Relaxed);
        if previous <= 1 {
            if let Ok(mut guard) = self.tracker.zero_since.lock() {
                *guard = Some(Instant::now());
            }
        }
    }
}

/// 统一 QoS 管理器：持有 P0 状态与 P2/P3 限速参数，供转发流在每个数据块前实时查询。
pub struct QosManager {
    p0: Arc<P0Tracker>,
    p2_kbps: AtomicU64,
    p3_kbps: AtomicU64,
}

impl QosManager {
    /// 创建管理器并接管 P0 计数器。
    pub fn new(p0: Arc<P0Tracker>, p2_kbps: u32, p3_kbps: u32) -> Arc<Self> {
        Arc::new(QosManager {
            p0,
            p2_kbps: AtomicU64::new(p2_kbps as u64),
            p3_kbps: AtomicU64::new(p3_kbps as u64),
        })
    }

    /// P0 当前是否活跃（含冷却窗口）。
    pub fn p0_busy(&self) -> bool {
        self.p0.p0_busy()
    }

    /// 暴露底层 P0 计数器（供控制接口读取活跃数）。
    pub fn p0_tracker(&self) -> &Arc<P0Tracker> {
        &self.p0
    }

    /// 配置热重载后刷新 P2/P3 限速值。
    pub fn update_limits(&self, p2_kbps: u32, p3_kbps: u32) {
        self.p2_kbps.store(p2_kbps as u64, Ordering::Relaxed);
        self.p3_kbps.store(p3_kbps as u64, Ordering::Relaxed);
    }

    /// 按优先级构造令牌桶；P0 / P1 / P4 不参与限速，返回 `None`。
    pub fn limiter_for(&self, priority: Priority) -> Option<Arc<RateLimiter>> {
        match priority {
            Priority::P2 => Some(Arc::new(RateLimiter::new(
                self.p2_kbps.load(Ordering::Relaxed) as u32,
            ))),
            Priority::P3 => Some(Arc::new(RateLimiter::new(
                self.p3_kbps.load(Ordering::Relaxed) as u32,
            ))),
            _ => None,
        }
    }
}

/// 实时字节计数目标：主计数器为聚合统计，镜像计数器为连接日志条目。
pub struct ByteCounter<'a> {
    primary: &'a AtomicU64,
    mirror: Option<&'a AtomicU64>,
}

impl<'a> ByteCounter<'a> {
    /// 创建双向计数目标。
    pub fn new(primary: &'a AtomicU64, mirror: Option<&'a AtomicU64>) -> Self {
        ByteCounter { primary, mirror }
    }

    /// 立即累加一块已写入的字节数。
    pub fn add(&self, bytes: u64) {
        self.primary.fetch_add(bytes, Ordering::Relaxed);
        if let Some(mirror) = self.mirror {
            mirror.fetch_add(bytes, Ordering::Relaxed);
        }
    }
}

/// 为 TCP 连接开启 `TCP_NODELAY`。
///
/// 直接调用 tokio 原生接口，避免 `socket2::SockRef` 在 Windows 上的 trait 兼容问题。
pub fn apply_tcp_nodelay(stream: &TcpStream) -> io::Result<()> {
    stream.set_nodelay(true)
}

/// 带流中动态让路的单向复制：
/// 每搬运一个数据块前实时读取共享 `QosManager::p0_busy()`；P0 活跃（含冷却窗）时按优先级令牌桶限速，
/// P0 归零并过冷却窗后立刻恢复全速。结束时关闭写半端以传播 EOF。
pub async fn copy_with_limit<R, W>(
    mut reader: R,
    mut writer: W,
    qos: Option<Arc<QosManager>>,
    priority: Priority,
    counter: Option<ByteCounter<'_>>,
) -> io::Result<u64>
where
    R: AsyncRead + Unpin,
    W: AsyncWrite + Unpin,
{
    let bucket = qos.as_ref().and_then(|manager| manager.limiter_for(priority));
    let mut buf = vec![0u8; copy_chunk_size(priority)];
    let mut total: u64 = 0;
    loop {
        let read = reader.read(&mut buf).await?;
        if read == 0 {
            break;
        }
        if let (Some(manager), Some(limiter)) = (qos.as_ref(), bucket.as_ref()) {
            if manager.p0_busy() {
                limiter.acquire(read).await;
            }
        }
        writer.write_all(&buf[..read]).await?;
        writer.flush().await?;
        total += read as u64;
        if let Some(counter) = counter.as_ref() {
            counter.add(read as u64);
        }
    }
    let _ = writer.shutdown().await;
    Ok(total)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_p0_counter_and_cooldown() {
        let tracker = Arc::new(P0Tracker::new(Duration::from_millis(50)));
        assert!(!tracker.p0_busy());
        let guard = tracker.enter();
        assert!(tracker.p0_busy());
        assert_eq!(tracker.active_count(), 1);
        drop(guard);
        assert_eq!(tracker.active_count(), 0);
        // 冷却窗口内仍视为 P0 活跃
        assert!(tracker.p0_busy());
        std::thread::sleep(Duration::from_millis(80));
        assert!(!tracker.p0_busy());
    }

    #[test]
    fn test_limiter_only_for_p2_p3() {
        let p0 = Arc::new(P0Tracker::new(Duration::from_millis(50)));
        let manager = QosManager::new(Arc::clone(&p0), 128, 64);
        assert!(manager.limiter_for(Priority::P2).is_some());
        assert!(manager.limiter_for(Priority::P3).is_some());
        assert!(manager.limiter_for(Priority::P0).is_none());
        assert!(manager.limiter_for(Priority::P1).is_none());
        assert!(manager.limiter_for(Priority::P4).is_none());
    }

    #[tokio::test]
    async fn test_token_bucket_delay() {
        let limiter = RateLimiter::new(64);
        let start = Instant::now();
        limiter.acquire(16 * 1024).await;
        // 64 KB/s 下发送 16 KiB 至少需要约 250ms
        assert!(start.elapsed() >= Duration::from_millis(150));
    }

    #[tokio::test]
    async fn test_copy_without_limit_preserves_bytes() {
        let payload = vec![0x5Au8; 40 * 1024];
        let (mut client, server) = tokio::io::duplex(8 * 1024);
        let data = payload.clone();
        tokio::spawn(async move {
            let _ = client.write_all(&data).await;
        });
        let mut out = Vec::new();
        let copied = copy_with_limit(server, &mut out, None, Priority::P2, None)
            .await
            .expect("复制应成功");
        assert_eq!(copied, payload.len() as u64);
        assert_eq!(out, payload);
    }

    #[tokio::test]
    async fn test_p2_full_speed_when_p0_idle() {
        let p0 = Arc::new(P0Tracker::new(Duration::from_millis(50)));
        let manager = QosManager::new(Arc::clone(&p0), 8, 8);
        let payload = vec![0x11u8; 64 * 1024];
        let (mut client, server) = tokio::io::duplex(8 * 1024);
        let data = payload.clone();
        tokio::spawn(async move {
            let _ = client.write_all(&data).await;
        });
        let started = Instant::now();
        let mut out = Vec::new();
        let copied = copy_with_limit(server, &mut out, Some(manager), Priority::P2, None)
            .await
            .expect("复制应成功");
        assert_eq!(copied, payload.len() as u64);
        assert!(started.elapsed() < Duration::from_millis(200));
    }

    #[test]
    fn test_copy_chunk_sizes_by_priority() {
        assert_eq!(copy_chunk_size(Priority::P0), 16 * 1024);
        assert_eq!(copy_chunk_size(Priority::P1), 16 * 1024);
        assert_eq!(copy_chunk_size(Priority::P2), 32 * 1024);
        assert_eq!(copy_chunk_size(Priority::P3), 32 * 1024);
    }

    #[tokio::test]
    async fn test_tiered_buffers_preserve_large_payloads() {
        let payload = (0..(96 * 1024)).map(|index| (index % 251) as u8).collect::<Vec<u8>>();
        for priority in [Priority::P0, Priority::P3] {
            let (mut client, server) = tokio::io::duplex(8 * 1024);
            let data = payload.clone();
            tokio::spawn(async move {
                let _ = client.write_all(&data).await;
            });
            let mut out = Vec::new();
            let copied = copy_with_limit(server, &mut out, None, priority, None)
                .await
                .expect("大载荷复制应成功");
            assert_eq!(copied, payload.len() as u64);
            assert_eq!(out, payload, "16KB/32KB 分级缓冲不得破坏数据完整性");
        }
    }
}

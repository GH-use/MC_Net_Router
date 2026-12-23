//! Java `RouterProxySelector` 预注册标签的旁路缓存（TTL 5 秒，访问时惰性清理）。

use std::collections::VecDeque;
use std::time::{Duration, Instant};

use dashmap::DashMap;

/// 单条标签记录。
#[derive(Debug, Clone)]
pub struct TagEntry {
    /// 发起连接的 modId。
    pub mod_id: String,
    /// 拦截层次，例如 `jdk_http`。
    pub layer: String,
    /// 写入时间，用于惰性过期。
    pub inserted_at: Instant,
}

/// 以 `(host, port)` 为键的标签缓存，同一键可排队多条记录。
pub struct TagCache {
    map: DashMap<(String, u16), VecDeque<TagEntry>>,
    ttl: Duration,
}

impl TagCache {
    /// 创建缓存，`ttl` 为记录存活时间（协议约定 5 秒）。
    pub fn new(ttl: Duration) -> Self {
        TagCache {
            map: DashMap::new(),
            ttl,
        }
    }

    /// 写入一条标签记录（域名统一转小写）。
    pub fn insert(&self, host: &str, port: u16, mod_id: &str, layer: &str) {
        let key = (host.trim().to_ascii_lowercase(), port);
        let entry = TagEntry {
            mod_id: mod_id.to_string(),
            layer: layer.to_string(),
            inserted_at: Instant::now(),
        };
        self.map.entry(key).or_default().push_back(entry);
    }

    /// 取出并移除队首未过期记录；命中时同时清理该键下的过期项。
    pub fn take(&self, host: &str, port: u16) -> Option<TagEntry> {
        let key = (host.trim().to_ascii_lowercase(), port);
        let mut queue = self.map.get_mut(&key)?;
        let now = Instant::now();
        loop {
            let expired = match queue.front() {
                Some(front) => now.duration_since(front.inserted_at) > self.ttl,
                None => false,
            };
            if !expired {
                break;
            }
            queue.pop_front();
        }
        let entry = queue.pop_front();
        let empty = queue.is_empty();
        drop(queue);
        if empty {
            self.map.remove(&key);
        }
        entry
    }

    /// 当前缓存键数量（仅用于统计与日志）。
    pub fn len(&self) -> usize {
        self.map.len()
    }

    /// 缓存是否为空。
    pub fn is_empty(&self) -> bool {
        self.map.is_empty()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_tag_fifo() {
        let cache = TagCache::new(Duration::from_secs(5));
        cache.insert("Textures.Minecraft.NET", 443, "minecraft", "jdk_http");
        cache.insert("textures.minecraft.net", 443, "optifine", "jdk_http");
        let first = cache.take("textures.minecraft.net", 443).expect("首条应命中");
        assert_eq!(first.mod_id, "minecraft");
        let second = cache.take("textures.minecraft.net", 443).expect("次条应命中");
        assert_eq!(second.mod_id, "optifine");
        assert!(cache.take("textures.minecraft.net", 443).is_none());
        assert!(cache.is_empty());
    }

    #[test]
    fn test_expired_tag_lazy_cleanup() {
        let cache = TagCache::new(Duration::from_millis(1));
        cache.insert("example.com", 80, "mod", "jdk_http");
        std::thread::sleep(Duration::from_millis(5));
        assert!(cache.take("example.com", 80).is_none());
    }
}

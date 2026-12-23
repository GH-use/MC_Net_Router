//! 配置加载、默认配置自动落盘与规则匹配。
//!
//! 对应 project-docs 第 4.8 节的配置 Schema：`[general]`、`[qos]`、`[outbounds.*]` 与 `[[rules]]`。

use std::collections::HashMap;
use std::path::Path;

use serde::{Deserialize, Serialize};

/// 流量优先级：P0 最高、P4 最低。
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
pub enum Priority {
    P0,
    P1,
    P2,
    P3,
    P4,
}

impl Priority {
    /// 返回用于日志与统计的字符串形式。
    pub fn as_str(self) -> &'static str {
        match self {
            Priority::P0 => "P0",
            Priority::P1 => "P1",
            Priority::P2 => "P2",
            Priority::P3 => "P3",
            Priority::P4 => "P4",
        }
    }
}

impl Default for Priority {
    fn default() -> Self {
        Priority::P3
    }
}

/// `[general]` 段。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GeneralConfig {
    /// 侧车异常时是否放行直连（Fail-Open）。
    pub fail_open: bool,
    /// 日志级别：info / debug / warn。
    pub log_level: String,
}

impl Default for GeneralConfig {
    fn default() -> Self {
        GeneralConfig {
            fail_open: true,
            log_level: "info".to_string(),
        }
    }
}

/// `[qos]` 段。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct QosConfig {
    /// P0 活跃时 P2 的限速值（KB/s）。
    pub p2_limit_kbps_when_p0_active: u32,
    /// P0 活跃时 P3 的限速值（KB/s）。
    pub p3_limit_kbps_when_p0_active: u32,
    /// P3 最大并发连接数。
    pub p3_max_concurrent: usize,
    /// P0 计数归零后的冷却窗口（毫秒）。
    pub p0_cooldown_ms: u64,
}

impl Default for QosConfig {
    fn default() -> Self {
        QosConfig {
            p2_limit_kbps_when_p0_active: 2048,
            p3_limit_kbps_when_p0_active: 512,
            p3_max_concurrent: 2,
            p0_cooldown_ms: 2000,
        }
    }
}

/// 单个出站配置项（`[outbounds.<名称>]`）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct OutboundConfig {
    /// 出站类型：`direct` / `socks5` / `reject`。
    #[serde(rename = "type")]
    pub kind: String,
    /// SOCKS5 上游地址，例如 `127.0.0.1:1080`。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub address: String,
    /// SOCKS5 用户名（可选）。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub username: String,
    /// SOCKS5 密码（可选）。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub password: String,
    /// UDP 策略：`native` / `uot` / `auto` / `direct_fallback`。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub udp_mode: String,
    /// UoT 魔术域名，默认 `sp.v2.udp-over-tcp.arpa`。
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub uot_magic_host: String,
}

impl Default for OutboundConfig {
    fn default() -> Self {
        OutboundConfig {
            kind: "direct".to_string(),
            address: String::new(),
            username: String::new(),
            password: String::new(),
            udp_mode: String::new(),
            uot_magic_host: String::new(),
        }
    }
}

impl OutboundConfig {
    /// UDP 策略，缺省时按 `auto` 处理。
    pub fn udp_mode_or_default(&self) -> &str {
        if self.udp_mode.is_empty() {
            "auto"
        } else {
            self.udp_mode.as_str()
        }
    }

    /// UoT 魔术域名，缺省时使用协议默认值。
    pub fn uot_magic_host_or_default(&self) -> &str {
        if self.uot_magic_host.is_empty() {
            "sp.v2.udp-over-tcp.arpa"
        } else {
            self.uot_magic_host.as_str()
        }
    }
}

/// 单条路由规则（`[[rules]]`）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RuleConfig {
    /// 规则名称（仅用于日志）。
    #[serde(default)]
    pub name: String,
    /// 域名匹配列表，支持 `*.example.com` 通配符。
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub domains: Vec<String>,
    /// modId 匹配列表。
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub mods: Vec<String>,
    /// 流量类型匹配列表（`mc_game_play` / `mc_status_ping` / `asset_download`）。
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub traffic_types: Vec<String>,
    /// 传输层协议匹配列表（`tcp` / `udp`）。
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub protocols: Vec<String>,
    /// 命中后的优先级。
    #[serde(default)]
    pub priority: Priority,
    /// 命中后使用的出站名称（或 `reject`）。
    #[serde(default)]
    pub outbound: String,
}

impl RuleConfig {
    /// 判断本规则是否命中给定上下文：已声明的条件之间为「与」关系。
    pub fn matches(&self, ctx: &MatchContext<'_>) -> bool {
        if !self.domains.is_empty() {
            let host = match ctx.host {
                Some(host) => host,
                None => return false,
            };
            if !self.domains.iter().any(|pattern| domain_matches(pattern, host)) {
                return false;
            }
        }
        if !self.mods.is_empty() {
            if !self.mods.iter().any(|item| item.eq_ignore_ascii_case(ctx.mod_id)) {
                return false;
            }
        }
        if !self.traffic_types.is_empty() {
            let traffic_type = match ctx.traffic_type {
                Some(value) => value,
                None => return false,
            };
            if !self
                .traffic_types
                .iter()
                .any(|item| item.eq_ignore_ascii_case(traffic_type))
            {
                return false;
            }
        }
        if !self.protocols.is_empty() {
            if !self
                .protocols
                .iter()
                .any(|item| item.eq_ignore_ascii_case(ctx.protocol))
            {
                return false;
            }
        }
        true
    }
}

/// 规则匹配上下文。
#[derive(Debug, Clone)]
pub struct MatchContext<'a> {
    /// 目标域名或 IP（域名优先用于通配符匹配）。
    pub host: Option<&'a str>,
    /// 发起流量的 modId。
    pub mod_id: &'a str,
    /// 协议嗅探得到的流量类型。
    pub traffic_type: Option<&'a str>,
    /// 传输层协议：`tcp` 或 `udp`。
    pub protocol: &'a str,
}

/// 判断域名是否命中模式：精确匹配或 `*.example.com` 通配匹配（大小写不敏感）。
pub fn domain_matches(pattern: &str, host: &str) -> bool {
    let pattern = pattern.trim().to_ascii_lowercase();
    let host = host.trim().trim_end_matches('.').to_ascii_lowercase();
    if pattern == "*" {
        return true;
    }
    if let Some(suffix) = pattern.strip_prefix("*.") {
        if suffix.is_empty() {
            return true;
        }
        return host == suffix || host.ends_with(&format!(".{suffix}"));
    }
    pattern == host
}

/// 顶层配置对象。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Config {
    /// 通用配置。
    #[serde(default)]
    pub general: GeneralConfig,
    /// QoS 配置。
    #[serde(default)]
    pub qos: QosConfig,
    /// 出站表。
    #[serde(default)]
    pub outbounds: HashMap<String, OutboundConfig>,
    /// 规则表，按书写顺序首次命中生效。
    #[serde(default)]
    pub rules: Vec<RuleConfig>,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            general: GeneralConfig::default(),
            qos: QosConfig::default(),
            outbounds: default_outbounds(),
            rules: default_rules(),
        }
    }
}

impl Config {
    /// 返回按书写顺序首条命中的规则；无命中时返回 `None`。
    pub fn match_rule(&self, ctx: &MatchContext<'_>) -> Option<&RuleConfig> {
        self.rules.iter().find(|rule| rule.matches(ctx))
    }

    /// 序列化为 TOML 文本（用于首次启动时落盘默认配置）。
    pub fn to_toml_string(&self) -> Result<String, toml::ser::Error> {
        toml::to_string_pretty(self)
    }
}

/// 读取配置；文件不存在时自动创建父目录与默认配置并继续启动，任何失败都不阻断进程。
pub fn load_or_create(path: &Path) -> Config {
    if path.exists() {
        match std::fs::read_to_string(path) {
            Ok(text) => match toml::from_str::<Config>(&text) {
                Ok(config) => {
                    tracing::info!(path = %path.display(), "配置加载成功");
                    return config;
                }
                Err(err) => {
                    tracing::warn!("配置文件解析失败，本次改用默认配置：{err}");
                    return Config::default();
                }
            },
            Err(err) => {
                tracing::warn!("配置文件读取失败，本次改用默认配置：{err}");
                return Config::default();
            }
        }
    }

    let config = Config::default();
    if let Some(parent) = path.parent() {
        if !parent.as_os_str().is_empty() {
            if let Err(err) = std::fs::create_dir_all(parent) {
                tracing::warn!("配置文件父目录创建失败：{err}");
            }
        }
    }
    match config.to_toml_string() {
        Ok(text) => {
            if let Err(err) = std::fs::write(path, text) {
                tracing::warn!("默认配置文件写入失败：{err}");
            } else {
                tracing::info!(path = %path.display(), "已生成默认配置文件");
            }
        }
        Err(err) => tracing::warn!("默认配置序列化失败：{err}"),
    }
    config
}

fn default_outbounds() -> HashMap<String, OutboundConfig> {
    let mut map = HashMap::new();
    map.insert(
        "direct".to_string(),
        OutboundConfig {
            kind: "direct".to_string(),
            ..OutboundConfig::default()
        },
    );
    map.insert(
        "game_socks5".to_string(),
        OutboundConfig {
            kind: "socks5".to_string(),
            address: "127.0.0.1:1080".to_string(),
            udp_mode: "auto".to_string(),
            uot_magic_host: "sp.v2.udp-over-tcp.arpa".to_string(),
            ..OutboundConfig::default()
        },
    );
    map.insert(
        "download_socks5".to_string(),
        OutboundConfig {
            kind: "socks5".to_string(),
            address: "127.0.0.1:1081".to_string(),
            udp_mode: "direct_fallback".to_string(),
            ..OutboundConfig::default()
        },
    );
    map
}

fn default_rules() -> Vec<RuleConfig> {
    vec![
        RuleConfig {
            name: "拦截遥测流量".to_string(),
            domains: vec![
                "*.telemetry.minecraft.net".to_string(),
                "snoop.minecraft.net".to_string(),
            ],
            mods: Vec::new(),
            traffic_types: Vec::new(),
            protocols: Vec::new(),
            priority: Priority::P4,
            outbound: "reject".to_string(),
        },
        RuleConfig {
            name: "游戏主连接".to_string(),
            domains: Vec::new(),
            mods: Vec::new(),
            traffic_types: vec!["mc_game_play".to_string()],
            protocols: Vec::new(),
            priority: Priority::P0,
            outbound: "game_socks5".to_string(),
        },
        RuleConfig {
            name: "语音Mod流量".to_string(),
            domains: Vec::new(),
            mods: vec!["voicechat".to_string(), "plasmovoice".to_string()],
            traffic_types: Vec::new(),
            protocols: vec!["udp".to_string()],
            priority: Priority::P0,
            outbound: "game_socks5".to_string(),
        },
        RuleConfig {
            name: "登录验证与列表Ping".to_string(),
            domains: vec![
                "sessionserver.mojang.com".to_string(),
                "api.minecraftservices.com".to_string(),
                "authserver.mojang.com".to_string(),
            ],
            mods: Vec::new(),
            traffic_types: vec!["mc_status_ping".to_string()],
            protocols: Vec::new(),
            priority: Priority::P1,
            outbound: "game_socks5".to_string(),
        },
        RuleConfig {
            name: "皮肤与资源包资产".to_string(),
            domains: vec![
                "textures.minecraft.net".to_string(),
                "resources.download.minecraft.net".to_string(),
            ],
            mods: Vec::new(),
            traffic_types: Vec::new(),
            protocols: Vec::new(),
            priority: Priority::P2,
            outbound: "download_socks5".to_string(),
        },
        RuleConfig {
            name: "默认兜底规则".to_string(),
            domains: Vec::new(),
            mods: Vec::new(),
            traffic_types: Vec::new(),
            protocols: Vec::new(),
            priority: Priority::P3,
            outbound: "direct".to_string(),
        },
    ]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_wildcard_domain_matching() {
        assert!(domain_matches("*.telemetry.minecraft.net", "a.telemetry.minecraft.net"));
        assert!(domain_matches("*.telemetry.minecraft.net", "telemetry.minecraft.net"));
        assert!(!domain_matches("*.telemetry.minecraft.net", "evil-telemetry.minecraft.net"));
        assert!(domain_matches("Example.COM", "example.com."));
        assert!(domain_matches("*", "任意域名"));
    }

    #[test]
    fn test_rule_first_match_in_order() {
        let config = Config::default();
        let ctx = MatchContext {
            host: Some("snoop.minecraft.net"),
            mod_id: "minecraft",
            traffic_type: None,
            protocol: "tcp",
        };
        let rule = config.match_rule(&ctx).expect("应命中遥测拒绝规则");
        assert_eq!(rule.outbound, "reject");
        assert_eq!(rule.priority, Priority::P4);

        let ctx2 = MatchContext {
            host: Some("unknown.example.com"),
            mod_id: "some_mod",
            traffic_type: None,
            protocol: "tcp",
        };
        let rule2 = config.match_rule(&ctx2).expect("应命中默认兜底规则");
        assert_eq!(rule2.outbound, "direct");
        assert_eq!(rule2.priority, Priority::P3);
    }

    #[test]
    fn test_default_config_roundtrip() {
        let config = Config::default();
        let text = config.to_toml_string().expect("默认配置必须可序列化");
        let parsed: Config = toml::from_str(&text).expect("序列化结果必须可回读");
        assert_eq!(parsed.qos.p3_max_concurrent, 2);
        assert_eq!(parsed.rules.len(), config.rules.len());
        assert_eq!(
            parsed.outbounds.get("game_socks5").map(|item| item.kind.as_str()),
            Some("socks5")
        );
    }
}

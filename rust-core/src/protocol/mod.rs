//! 本地入站协议实现：单端口自动分流、MCNR v1、SOCKS5、HTTP 与协议嗅探。

pub mod demux;
pub mod http_in;
pub mod mcnr;
pub mod sniffer;
pub mod socks5_in;

/// 从字节缓冲中查找子序列，返回首个匹配位置。
pub(crate) fn find_subsequence(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() || haystack.len() < needle.len() {
        return None;
    }
    haystack
        .windows(needle.len())
        .position(|window| window == needle)
}

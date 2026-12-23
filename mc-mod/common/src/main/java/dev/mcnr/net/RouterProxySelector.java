package dev.mcnr.net;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.mcnr.tagging.StackTagResolver;

/**
 * 全局 {@link ProxySelector}：系统标准代理入站（SOCKS5 / HTTP）的统一入口。
 * 回环地址与非就绪状态（Fail-Open）直接返回 {@link Proxy#NO_PROXY}；
 * {@code http/https} 返回 HTTP 代理、{@code socket} 返回 SOCKS 代理，均指向本地 Sidecar。
 */
public final class RouterProxySelector extends ProxySelector {

    private static final Logger LOGGER = LoggerFactory.getLogger(RouterProxySelector.class);
    private static final List<Proxy> NO_PROXY_LIST = List.of(Proxy.NO_PROXY);
    private static final String LOOPBACK_ADDRESS = "127.0.0.1";

    private final int proxyPort;
    private final TagHintClient tagHintClient;
    private final StackTagResolver tagResolver;
    private final BooleanSupplier readyCheck;

    /** 使用默认标签解析器与就绪检查（始终可用）构建选择器。 */
    public RouterProxySelector(int proxyPort, int apiPort, String tokenHex) {
        this(proxyPort, new TagHintClient(apiPort, tokenHex), new StackTagResolver(), () -> true);
    }

    /** 使用外部注入的标签客户端、解析器与就绪检查构建选择器。 */
    public RouterProxySelector(
            int proxyPort,
            TagHintClient tagHintClient,
            StackTagResolver tagResolver,
            BooleanSupplier readyCheck) {
        this.proxyPort = proxyPort;
        this.tagHintClient = tagHintClient;
        this.tagResolver = tagResolver != null ? tagResolver : new StackTagResolver();
        this.readyCheck = readyCheck != null ? readyCheck : () -> true;
    }

    @Override
    public List<Proxy> select(URI uri) {
        if (uri == null) {
            return NO_PROXY_LIST;
        }
        String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            return NO_PROXY_LIST;
        }
        // 第一行回环旁路检查：本机地址与 Sidecar 端口必须直接放行
        if (LoopbackGuard.shouldBypass(host, uri.getPort(), proxyPort)) {
            return NO_PROXY_LIST;
        }
        if (!readyCheck.getAsBoolean() || proxyPort <= 0 || proxyPort > 65535) {
            return NO_PROXY_LIST;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        int port = uri.getPort() > 0 ? uri.getPort() : defaultPort(scheme);
        try {
            String modId = tagResolver.resolveModId();
            tagHintClient.submit(host, port, modId, "proxy_selector");
        } catch (RuntimeException err) {
            LOGGER.debug("标签上报异常（忽略）：{}", err.getMessage());
        }
        if ("socket".equals(scheme)) {
            return List.of(new Proxy(Proxy.Type.SOCKS, new InetSocketAddress(LOOPBACK_ADDRESS, proxyPort)));
        }
        if ("http".equals(scheme) || "https".equals(scheme)) {
            return List.of(new Proxy(Proxy.Type.HTTP, new InetSocketAddress(LOOPBACK_ADDRESS, proxyPort)));
        }
        return NO_PROXY_LIST;
    }

    @Override
    public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
        LOGGER.warn("代理连接失败：{}（{}）", uri, ioe == null ? "未知原因" : ioe.getMessage());
    }

    public int getProxyPort() {
        return proxyPort;
    }

    /** 释放标签上报线程池。 */
    public void close() {
        tagHintClient.close();
    }

    private static int defaultPort(String scheme) {
        if ("https".equals(scheme)) {
            return 443;
        }
        if ("http".equals(scheme)) {
            return 80;
        }
        return -1;
    }
}

package dev.mcnr;

import java.net.ProxySelector;
import java.nio.file.Path;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.mcnr.net.RouterProxySelector;
import dev.mcnr.net.TagHintClient;
import dev.mcnr.sidecar.SidecarConfig;
import dev.mcnr.sidecar.SidecarManager;
import dev.mcnr.tagging.StackTagResolver;

/**
 * MC-Net-Router 通用核心入口：负责 Sidecar 初始化、Fail-Open 降级与全局组件暴露。
 * 专用服务端环境静默跳过初始化；非 Windows 平台或启动失败时统一按 Fail-Open 放行直连。
 */
public final class McNetRouter {

    private static final Logger LOGGER = LoggerFactory.getLogger(McNetRouter.class);
    private static final McNetRouter INSTANCE = new McNetRouter();

    private final StackTagResolver tagResolver = new StackTagResolver();
    private volatile SidecarManager sidecarManager;
    private volatile RouterProxySelector proxySelector;
    private volatile ProxySelector previousProxySelector;
    private volatile boolean initialized;
    private volatile boolean bypassAll;

    private McNetRouter() {
    }

    /** 获取全局单例。 */
    public static McNetRouter getInstance() {
        return INSTANCE;
    }

    /** 使用默认游戏目录初始化（Forge 装配层反射取得真实游戏目录后优先调用带参版本）。 */
    public boolean init() {
        return initialize(null);
    }

    /** 使用指定游戏目录初始化；返回 Sidecar 是否就绪。 */
    public boolean init(Path gameDir) {
        return initialize(gameDir);
    }

    /**
     * 初始化 Router；重复调用安全。返回 Sidecar 是否就绪。
     */
    public synchronized boolean initialize(Path gameDir) {
        if (initialized) {
            return isReady();
        }
        if (isDedicatedServer()) {
            // 专用服务端环境静默跳过初始化，不产生任何代理行为
            bypassAll = true;
            initialized = true;
            return false;
        }
        if (!isWindows()) {
            LOGGER.warn("当前平台不是 Windows x86_64，Sidecar 不可用，已按 Fail-Open 放行直连");
            bypassAll = true;
            initialized = true;
            return false;
        }
        try {
            SidecarConfig config = SidecarConfig.builder().gameDir(gameDir).build();
            SidecarManager manager = new SidecarManager(config);
            boolean started = manager.start();
            this.sidecarManager = manager;
            if (started) {
                this.proxySelector = new RouterProxySelector(
                        manager.getProxyPort(),
                        new TagHintClient(manager.getApiPort(), config.getTokenHex()),
                        tagResolver,
                        manager::isReady);
                this.previousProxySelector = ProxySelector.getDefault();
                ProxySelector.setDefault(this.proxySelector);
                LOGGER.info("已注册全局默认 ProxySelector：127.0.0.1:{}；MC-Net-Router 初始化完成：proxy_port={} api_port={}",
                        manager.getProxyPort(), manager.getProxyPort(), manager.getApiPort());
            } else {
                LOGGER.warn("Sidecar 未就绪，已按 Fail-Open 放行直连");
            }
        } catch (RuntimeException err) {
            LOGGER.warn("MC-Net-Router 初始化异常（{}），已按 Fail-Open 放行直连", err.getMessage());
            bypassAll = true;
        }
        initialized = true;
        return isReady();
    }

    /** Sidecar 是否已就绪；未就绪时所有拦截入口必须放行直连。 */
    public boolean isReady() {
        SidecarManager manager = sidecarManager;
        return manager != null && manager.isReady();
    }

    /** 是否应整体旁路（Fail-Open 或专用服务端）。 */
    public boolean shouldBypass() {
        return bypassAll || !isReady();
    }

    /** 是否已初始化。 */
    public boolean isInitialized() {
        return initialized;
    }

    /** 是否处于专用服务端环境（系统属性 mcnr.server_mode 或环境变量 MCNR_SERVER_MODE）。 */
    public boolean isDedicatedServer() {
        String value = System.getProperty("mcnr.server_mode");
        if (value == null || value.isBlank()) {
            value = System.getenv("MCNR_SERVER_MODE");
        }
        if (value == null) {
            return false;
        }
        return "true".equalsIgnoreCase(value.trim()) || "1".equals(value.trim());
    }

    public int proxyPort() {
        SidecarManager manager = sidecarManager;
        return manager == null ? -1 : manager.getProxyPort();
    }

    public int apiPort() {
        SidecarManager manager = sidecarManager;
        return manager == null ? -1 : manager.getApiPort();
    }

    public String tokenHex() {
        SidecarManager manager = sidecarManager;
        return manager == null ? "" : manager.getTokenHex();
    }

    /** 返回 MCNR 鉴权令牌原始字节；未初始化时返回全零占位（调用方须先校验 isReady）。 */
    public byte[] tokenBytes() {
        SidecarManager manager = sidecarManager;
        return manager == null ? new byte[16] : manager.getConfig().getTokenBytes();
    }

    public SidecarManager sidecarManager() {
        return sidecarManager;
    }

    public RouterProxySelector proxySelector() {
        return proxySelector;
    }

    public StackTagResolver tagResolver() {
        return tagResolver;
    }

    /** 关闭 Sidecar 与后台资源。 */
    public synchronized void shutdown() {
        RouterProxySelector selector = proxySelector;
        if (selector != null) {
            if (ProxySelector.getDefault() == selector && previousProxySelector != null) {
                ProxySelector.setDefault(previousProxySelector);
            }
            previousProxySelector = null;
            selector.close();
            proxySelector = null;
        }
        SidecarManager manager = sidecarManager;
        if (manager != null) {
            manager.stop();
            sidecarManager = null;
        }
        initialized = false;
    }

    private static boolean isWindows() {
        String os = System.getProperty("os.name", "");
        return os.toLowerCase(Locale.ROOT).contains("win");
    }
}

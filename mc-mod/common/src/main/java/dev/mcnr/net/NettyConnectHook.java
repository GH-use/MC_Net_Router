package dev.mcnr.net;

import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.mcnr.McNetRouter;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;

/**
 * Netty 连接调用点钩子：由 {@code McnrMixinPlugin} 通过 ASM 将 Minecraft 连接类中的
 * {@code Bootstrap.connect} 调用原地改写为指向本类，绕过 ModLauncher BOOT 层不转换 io.netty.* 的限制。
 * 回环地址、Sidecar 端口或未就绪时直接调用原逻辑放行（Fail-Open）。
 */
public final class NettyConnectHook {

    private static final Logger LOGGER = LoggerFactory.getLogger(NettyConnectHook.class);
    private static final String LOOPBACK_HOST = "127.0.0.1";
    private static final String HOOK_LAYER = "netty_connect_hook";

    private static volatile RouteProvider routeProviderOverride;

    private NettyConnectHook() {
    }

    /** 路由信息提供器（默认读取全局 McNetRouter，测试可替换）。 */
    interface RouteProvider {
        boolean ready();

        int proxyPort();

        int apiPort();

        byte[] tokenBytes();

        String modId();
    }

    /** 测试专用：替换路由信息提供器；传入 null 恢复默认。 */
    static void setRouteProviderForTest(RouteProvider provider) {
        routeProviderOverride = provider;
    }

    /** connect(Bootstrap, SocketAddress)。 */
    public static ChannelFuture connect(Bootstrap bootstrap, SocketAddress remoteAddress) {
        HostPort target = hostPortOf(remoteAddress);
        return redirectOrDirect(bootstrap, target, new ConnectAction() {
            @Override
            public ChannelFuture connect() {
                return bootstrap.connect(remoteAddress);
            }
        }, new ProxyConnectAction() {
            @Override
            public ChannelFuture connect(int proxyPort) {
                return bootstrap.connect(new InetSocketAddress(LOOPBACK_HOST, proxyPort));
            }
        });
    }

    /** connect(Bootstrap, SocketAddress, SocketAddress)。 */
    public static ChannelFuture connect(Bootstrap bootstrap, SocketAddress remoteAddress, SocketAddress localAddress) {
        HostPort target = hostPortOf(remoteAddress);
        return redirectOrDirect(bootstrap, target, new ConnectAction() {
            @Override
            public ChannelFuture connect() {
                return bootstrap.connect(remoteAddress, localAddress);
            }
        }, new ProxyConnectAction() {
            @Override
            public ChannelFuture connect(int proxyPort) {
                return bootstrap.connect(new InetSocketAddress(LOOPBACK_HOST, proxyPort), localAddress);
            }
        });
    }

    /** connect(Bootstrap, String, int)。 */
    public static ChannelFuture connect(Bootstrap bootstrap, String inetHost, int inetPort) {
        HostPort target = new HostPort(inetHost, inetPort);
        return redirectOrDirect(bootstrap, target, new ConnectAction() {
            @Override
            public ChannelFuture connect() {
                return bootstrap.connect(inetHost, inetPort);
            }
        }, new ProxyConnectAction() {
            @Override
            public ChannelFuture connect(int proxyPort) {
                return bootstrap.connect(LOOPBACK_HOST, proxyPort);
            }
        });
    }

    /** connect(Bootstrap, InetAddress, int)。 */
    public static ChannelFuture connect(Bootstrap bootstrap, InetAddress inetHost, int inetPort) {
        HostPort target = new HostPort(hostNameFor(inetHost), inetPort);
        return redirectOrDirect(bootstrap, target, new ConnectAction() {
            @Override
            public ChannelFuture connect() {
                return bootstrap.connect(inetHost, inetPort);
            }
        }, new ProxyConnectAction() {
            @Override
            public ChannelFuture connect(int proxyPort) {
                return bootstrap.connect(LOOPBACK_HOST, proxyPort);
            }
        });
    }

    /** 从 InetAddress 提取主机名：优先截取 toString() 中 '/' 前的非空主机名，避免反向 DNS 阻塞。 */
    public static String hostNameFor(InetAddress inetHost) {
        if (inetHost == null) {
            return "";
        }
        String text = inetHost.toString();
        int slash = text.indexOf('/');
        if (slash > 0) {
            String name = text.substring(0, slash).trim();
            if (!name.isEmpty()) {
                return name;
            }
        }
        return inetHost.getHostAddress();
    }

    /** 将所有重载统一归结为重定向或直连。 */
    private static ChannelFuture redirectOrDirect(Bootstrap bootstrap, HostPort target, ConnectAction direct,
            ProxyConnectAction redirected) {
        RouteProvider provider = currentRoute();
        int proxyPort = provider.proxyPort();
        int apiPort = provider.apiPort();
        // 第一行回环旁路检查：本机地址与 Sidecar 端口直接放行
        if (target == null || target.host == null || target.host.isBlank()
                || LoopbackGuard.shouldBypass(target.host, target.port, proxyPort, apiPort)) {
            return direct.connect();
        }
        if (!provider.ready() || proxyPort <= 0) {
            return direct.connect();
        }
        byte[] requestFrame;
        try {
            String metaJson = McnrProtocol.encodeMetaJson(provider.modId(), HOOK_LAYER, "bootstrap_connect");
            requestFrame = McnrProtocol.encodeRequest(target.host, target.port, provider.tokenBytes(),
                    McnrProtocol.MODE_TCP, metaJson);
        } catch (RuntimeException err) {
            LOGGER.debug("构造 MCNR 请求帧失败，放行原连接：{}", err.getMessage());
            return direct.connect();
        }
        ChannelHandler originalHandler = readBootstrapHandler(bootstrap);
        try {
            bootstrap.handler(new McnrRedirectInitializer(requestFrame, originalHandler));
            ChannelFuture future = redirected.connect(proxyPort);
            LOGGER.info("已重定向 Netty 连接：{}:{} -> {}:{}", target.host, target.port, LOOPBACK_HOST, proxyPort);
            return future;
        } catch (RuntimeException err) {
            restoreHandler(bootstrap, originalHandler);
            LOGGER.warn("Netty 连接重定向失败，回退原直连逻辑：{}", err.getMessage());
            return direct.connect();
        } finally {
            restoreHandler(bootstrap, originalHandler);
        }
    }

    private static void restoreHandler(Bootstrap bootstrap, ChannelHandler originalHandler) {
        try {
            bootstrap.handler(originalHandler);
        } catch (RuntimeException ignored) {
            // 恢复失败不影响当前连接
        }
    }

    private static RouteProvider currentRoute() {
        RouteProvider override = routeProviderOverride;
        if (override != null) {
            return override;
        }
        final McNetRouter router = McNetRouter.getInstance();
        return new RouteProvider() {
            @Override
            public boolean ready() {
                return router.isReady() && !router.shouldBypass();
            }

            @Override
            public int proxyPort() {
                return router.proxyPort();
            }

            @Override
            public int apiPort() {
                return router.apiPort();
            }

            @Override
            public byte[] tokenBytes() {
                return router.tokenBytes();
            }

            @Override
            public String modId() {
                return router.tagResolver().resolveModId();
            }
        };
    }

    private static HostPort hostPortOf(SocketAddress remoteAddress) {
        if (!(remoteAddress instanceof InetSocketAddress)) {
            return null;
        }
        InetSocketAddress target = (InetSocketAddress) remoteAddress;
        return new HostPort(target.getHostString(), target.getPort());
    }

    private static ChannelHandler readBootstrapHandler(Bootstrap bootstrap) {
        for (Class<?> type = bootstrap.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField("handler");
                field.setAccessible(true);
                Object value = field.get(bootstrap);
                return value instanceof ChannelHandler ? (ChannelHandler) value : null;
            } catch (NoSuchFieldException err) {
                // 继续向父类查找
            } catch (ReflectiveOperationException | RuntimeException err) {
                return null;
            }
        }
        return null;
    }

    private interface ConnectAction {
        ChannelFuture connect();
    }

    private interface ProxyConnectAction {
        ChannelFuture connect(int proxyPort);
    }

    private static final class HostPort {
        private final String host;
        private final int port;

        private HostPort(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }

    /** 在管道首部插入 MCNR 握手处理器，再挂回原始处理器。 */
    private static final class McnrRedirectInitializer extends ChannelInitializer<Channel> {
        private final byte[] requestFrame;
        private final ChannelHandler delegate;

        private McnrRedirectInitializer(byte[] requestFrame, ChannelHandler delegate) {
            this.requestFrame = requestFrame;
            this.delegate = delegate;
        }

        @Override
        protected void initChannel(Channel channel) {
            channel.pipeline().addLast(new McnrNettyHandler(requestFrame));
            if (delegate != null) {
                channel.pipeline().addLast(delegate);
            }
        }
    }
}

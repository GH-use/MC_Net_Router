package dev.mcnr.mixin;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.SocketAddress;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.mcnr.McNetRouter;
import dev.mcnr.net.LoopbackGuard;
import dev.mcnr.net.McnrNettyHandler;
import dev.mcnr.net.McnrProtocol;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;

/**
 * Netty 连接重定向 Mixin（remap = false）：在 Bootstrap#doResolveAndConnect（DNS 解析前）拦截，
 * 非回环 TCP 且 Sidecar 就绪时保留原始域名与 modId，将目标重写为 127.0.0.1:<proxy_port>，
 * 并在 Pipeline 最前端插入 {@link McnrNettyHandler}。
 */
@Mixin(value = Bootstrap.class, remap = false)
public abstract class NettyBootstrapMixin {

    private static final Logger LOGGER = LoggerFactory.getLogger(NettyBootstrapMixin.class);

    @Inject(method = "doResolveAndConnect", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private void mcnr$interceptDoResolveAndConnect(
            SocketAddress remoteAddress,
            SocketAddress localAddress,
            CallbackInfoReturnable<ChannelFuture> cir) {
        if (!(remoteAddress instanceof InetSocketAddress)) {
            return;
        }
        InetSocketAddress target = (InetSocketAddress) remoteAddress;
        String host = target.getHostString();
        int port = target.getPort();
        McNetRouter router = McNetRouter.getInstance();
        // 第一行回环旁路检查：本机地址与 Sidecar 端口必须直接放行
        if (LoopbackGuard.shouldBypass(host, port, router.proxyPort(), router.apiPort())) {
            return;
        }
        if (!router.isReady() || router.shouldBypass()) {
            return;
        }
        int proxyPort = router.proxyPort();
        if (proxyPort <= 0) {
            return;
        }
        byte[] requestFrame;
        try {
            String modId = router.tagResolver().resolveModId();
            String metaJson = McnrProtocol.encodeMetaJson(modId, "netty_bootstrap", "bootstrap");
            requestFrame = McnrProtocol.encodeRequest(host, port, router.tokenBytes(),
                    McnrProtocol.MODE_TCP, metaJson);
        } catch (RuntimeException err) {
            LOGGER.debug("构造 MCNR 请求帧失败，放行原连接：{}", err.getMessage());
            return;
        }
        Bootstrap self = (Bootstrap) (Object) this;
        ChannelHandler originalHandler = readBootstrapHandler(self);
        try {
            self.handler(new McnrRedirectInitializer(requestFrame, originalHandler));
            ChannelFuture future = self.connect(new InetSocketAddress("127.0.0.1", proxyPort), localAddress);
            cir.setReturnValue(future);
        } catch (RuntimeException err) {
            LOGGER.warn("Netty 重定向失败，回退原直连逻辑：{}", err.getMessage());
            return;
        } finally {
            // 立即恢复原处理器，避免复用同一 Bootstrap 时污染后续连接
            try {
                self.handler(originalHandler);
            } catch (RuntimeException ignored) {
                // 恢复失败不影响当前连接
            }
        }
    }

    private static ChannelHandler readBootstrapHandler(Bootstrap bootstrap) {
        for (Class<?> type = bootstrap.getClass(); type != null; type = type.getSuperclass()) {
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

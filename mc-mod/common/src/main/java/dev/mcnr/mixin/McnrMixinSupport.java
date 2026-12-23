package dev.mcnr.mixin;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.http.HttpClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.mcnr.McNetRouter;
import dev.mcnr.net.UdpTunnelBridge;

/**
 * Mixin 公共工具：统一判断是否可接管（回环旁路与 Fail-Open），并以反射方式替换
 * 各类 HTTP 客户端内部代理字段，避免编译期绑定特定版本外部库。
 */
public final class McnrMixinSupport {

    private static final Logger LOGGER = LoggerFactory.getLogger(McnrMixinSupport.class);
    private static final String LOOPBACK_HOST = "127.0.0.1";
    /** 全局共享的语音 UDP 隧道桥接器，端点状态实时读取全局 Router。 */
    private static final UdpTunnelBridge VOICE_UDP_BRIDGE = new UdpTunnelBridge(new UdpTunnelBridge.EndpointProvider() {
        @Override
        public boolean shouldRoute() {
            return McnrMixinSupport.shouldRoute();
        }

        @Override
        public int proxyPort() {
            return McNetRouter.getInstance().proxyPort();
        }

        @Override
        public byte[] tokenBytes() {
            return McNetRouter.getInstance().tokenBytes();
        }
    }, "voicechat", "voice_udp", "voice_udp_tunnel");

    private McnrMixinSupport() {
    }

    /** 是否允许 Mixin 接管网络请求；Sidecar 未就绪时必须返回 false 以 Fail-Open。 */
    public static boolean shouldRoute() {
        McNetRouter router = McNetRouter.getInstance();
        return router.isReady() && !router.shouldBypass() && router.proxyPort() > 0;
    }

    /** 生成指向本地 Sidecar 的 HTTP 代理；不可接管时保留原代理。 */
    public static Proxy effectiveProxy(Proxy original) {
        if (!shouldRoute()) {
            return original;
        }
        return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(LOOPBACK_HOST, McNetRouter.getInstance().proxyPort()));
    }

    /** 反射替换对象（及其父类）中类型为 {@link Proxy} 的字段。 */
    public static void replaceProxyField(Object instance) {
        if (instance == null || !shouldRoute()) {
            return;
        }
        for (Class<?> type = instance.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (field.getType() == Proxy.class) {
                    try {
                        field.setAccessible(true);
                        field.set(instance, effectiveProxy((Proxy) field.get(instance)));
                        return;
                    } catch (ReflectiveOperationException | RuntimeException err) {
                        LOGGER.debug("替换 Java Proxy 字段失败（忽略）：{}", err.getMessage());
                    }
                }
            }
        }
    }

    /** 反射替换对象（及其父类）中类型为 {@link HttpClient} 的字段，使其走全局代理选择器。 */
    public static void replaceHttpClientField(Object instance) {
        if (instance == null || !shouldRoute()) {
            return;
        }
        ProxySelector selector = McNetRouter.getInstance().proxySelector();
        if (selector == null) {
            return;
        }
        for (Class<?> type = instance.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (HttpClient.class.isAssignableFrom(field.getType())) {
                    try {
                        field.setAccessible(true);
                        HttpClient client = HttpClient.newBuilder().proxy(selector).build();
                        field.set(instance, client);
                        return;
                    } catch (ReflectiveOperationException | RuntimeException err) {
                        LOGGER.debug("替换 HttpClient 字段失败（忽略）：{}", err.getMessage());
                    }
                }
            }
        }
    }

    /** 尝试将语音 UDP 数据报送入 MCNR Mode=0x02 隧道；失败返回 false 交由原逻辑直连。 */
    public static boolean tunnelVoiceDatagram(byte[] payload, SocketAddress address) {
        return VOICE_UDP_BRIDGE.send(payload, address);
    }

    /** 是否存在活动语音 UDP 隧道。 */
    public static boolean hasVoiceTunnel() {
        return VOICE_UDP_BRIDGE.hasActiveTunnel();
    }

    /** 阻塞读取一条语音 UDP 回传数据报；无活动隧道时返回 null。 */
    public static UdpTunnelBridge.Datagram receiveVoiceDatagramBlocking() throws InterruptedException {
        return VOICE_UDP_BRIDGE.receiveBlocking();
    }

    /** 关闭全部语音 UDP 隧道。 */
    public static void closeVoiceTunnels() {
        VOICE_UDP_BRIDGE.closeAll();
    }

    /** 通过动态代理构造 Simple Voice Chat 的 RawUdpPacket 实例，避免编译期依赖对方接口。 */
    public static Object createVoiceRawUdpPacket(byte[] payload, SocketAddress address) {
        try {
            Class<?> packetType = Class.forName("de.maxhenkel.voicechat.api.RawUdpPacket", false,
                    McnrMixinSupport.class.getClassLoader());
            return createRawUdpPacket(packetType, payload, address);
        } catch (ClassNotFoundException | LinkageError err) {
            LOGGER.debug("未找到语音 Mod RawUdpPacket 接口（忽略）：{}", err.getMessage());
            return null;
        }
    }

    /** 通过动态代理构造语音 Mod 的 RawUdpPacket 实例，避免编译期依赖对方接口。 */
    public static Object createRawUdpPacket(Class<?> packetType, byte[] payload, SocketAddress address) {
        if (packetType == null || !packetType.isInterface()) {
            return null;
        }
        InvocationHandler handler = (proxy, method, args) -> {
            String name = method.getName();
            switch (name) {
                case "getData":
                    return payload.clone();
                case "getTimestamp":
                    return System.currentTimeMillis();
                case "getSocketAddress":
                    return address;
                case "toString":
                    return "McnrRawUdpPacket(" + payload.length + "B)";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return args != null && args.length == 1 && proxy == args[0];
                default:
                    return null;
            }
        };
        try {
            return java.lang.reflect.Proxy.newProxyInstance(
                    packetType.getClassLoader(), new Class<?>[] {packetType}, handler);
        } catch (IllegalArgumentException | NullPointerException err) {
            LOGGER.debug("构造 RawUdpPacket 代理失败（忽略）：{}", err.getMessage());
            return null;
        }
    }

    /** 为 Apache HttpClient 构建器设置本地代理（通过反射避免编译期依赖）。 */
    public static void applyApacheHttpClientProxy(Object builder) {
        if (builder == null || !shouldRoute()) {
            return;
        }
        try {
            ClassLoader loader = builder.getClass().getClassLoader();
            Class<?> hostClass = Class.forName("org.apache.http.HttpHost", false, loader);
            Object host = hostClass.getConstructor(String.class, int.class)
                    .newInstance(LOOPBACK_HOST, McNetRouter.getInstance().proxyPort());
            Method setProxy = builder.getClass().getMethod("setProxy", hostClass);
            setProxy.invoke(builder, host);
        } catch (ReflectiveOperationException | RuntimeException err) {
            LOGGER.debug("设置 Apache HttpClient 代理失败（忽略）：{}", err.getMessage());
        }
    }
}

package dev.mcnr.mixin;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.http.HttpClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.mcnr.McNetRouter;

/**
 * Mixin 公共工具：统一判断是否可接管（回环旁路与 Fail-Open），并以反射方式替换
 * 各类 HTTP 客户端内部代理字段，避免编译期绑定特定版本外部库。
 */
public final class McnrMixinSupport {

    private static final Logger LOGGER = LoggerFactory.getLogger(McnrMixinSupport.class);
    private static final String LOOPBACK_HOST = "127.0.0.1";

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

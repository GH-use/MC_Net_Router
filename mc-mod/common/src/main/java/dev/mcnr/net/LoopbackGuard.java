package dev.mcnr.net;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Locale;

/**
 * 回环旁路检查：所有拦截入口第一行必须调用，确保本机与本地 Sidecar 流量直接放行、不形成代理死循环。
 */
public final class LoopbackGuard {

    private LoopbackGuard() {
    }

    /** 判断主机名是否属于回环范围（localhost、127.x.x.x、::1）。 */
    public static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String value = host.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return false;
        }
        if (value.startsWith("[") && value.endsWith("]") && value.length() > 2) {
            value = value.substring(1, value.length() - 1);
        }
        if (value.equals("localhost") || value.endsWith(".localhost")) {
            return true;
        }
        if (value.equals("::1") || value.equals("0:0:0:0:0:0:0:1")) {
            return true;
        }
        return value.startsWith("127.");
    }

    /** 判断解析后的地址是否为回环地址。 */
    public static boolean isLoopback(InetAddress address) {
        return address != null && address.isLoopbackAddress();
    }

    /** 判断套接字地址是否为回环地址。 */
    public static boolean isLoopback(InetSocketAddress address) {
        if (address == null) {
            return false;
        }
        InetAddress resolved = address.getAddress();
        if (resolved != null) {
            return resolved.isLoopbackAddress();
        }
        return isLoopbackHost(address.getHostString());
    }

    /** 判断目标主机或本地 Sidecar 端口是否必须直接放行。 */
    public static boolean shouldBypass(String host, int port, int... sidecarPorts) {
        if (isLoopbackHost(host)) {
            return true;
        }
        if (sidecarPorts != null) {
            for (int sidecarPort : sidecarPorts) {
                if (sidecarPort > 0 && port == sidecarPort) {
                    return true;
                }
            }
        }
        return false;
    }
}

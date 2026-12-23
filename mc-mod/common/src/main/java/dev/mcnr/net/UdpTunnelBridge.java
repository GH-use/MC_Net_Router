package dev.mcnr.net;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 语音 Mod UDP 隧道桥接器：通过本地 MCNR {@code Mode = 0x02} 二进制帧流将非回环 UDP 数据报送入 Rust 侧车，
 * 并接收 Rust 回传的 UDP 帧。Sidecar 未就绪、握手失败或套接字异常时均返回失败，由调用方按 Fail-Open 回退原直连。
 */
public final class UdpTunnelBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger(UdpTunnelBridge.class);
    private static final int CONNECT_TIMEOUT_MILLIS = 500;
    private static final int HANDSHAKE_TIMEOUT_MILLIS = 500;
    private static final int MAX_QUEUED_DATAGRAMS = 256;
    private static final String LOOPBACK_HOST = "127.0.0.1";

    /** 路由端点提供者：由 Mixin 支持层绑定全局 Router 状态，测试可注入固定实现。 */
    public interface EndpointProvider {
        /** 当前是否允许接管 UDP 流量（Sidecar 就绪且未整体旁路）。 */
        boolean shouldRoute();

        /** 本地 Sidecar 数据端口。 */
        int proxyPort();

        /** 16 字节 MCNR 鉴权令牌。 */
        byte[] tokenBytes();
    }

    /** 从 Rust 侧车回传的 UDP 数据报及其来源地址。 */
    public static final class Datagram {
        private final byte[] payload;
        private final InetSocketAddress remoteAddress;

        public Datagram(byte[] payload, InetSocketAddress remoteAddress) {
            this.payload = payload;
            this.remoteAddress = remoteAddress;
        }

        public byte[] getPayload() {
            return payload;
        }

        public InetSocketAddress getRemoteAddress() {
            return remoteAddress;
        }
    }

    private final EndpointProvider provider;
    private final String modId;
    private final String layer;
    private final String hint;
    private final Map<String, Tunnel> tunnels = new ConcurrentHashMap<>();

    public UdpTunnelBridge(EndpointProvider provider, String modId, String layer, String hint) {
        if (provider == null) {
            throw new IllegalArgumentException("路由端点提供者不能为空");
        }
        this.provider = provider;
        this.modId = modId == null ? "voicechat" : modId;
        this.layer = layer == null ? "voice_udp" : layer;
        this.hint = hint == null ? "udp_tunnel" : hint;
    }

    /**
     * 尝试经 MCNR UDP 帧流发送数据报；返回 {@code true} 表示已交给隧道，返回 {@code false} 表示调用方应回退原直连。
     */
    public boolean send(byte[] payload, SocketAddress address) {
        if (payload == null || payload.length == 0 || payload.length > McnrProtocol.MAX_UDP_PAYLOAD) {
            return false;
        }
        if (!(address instanceof InetSocketAddress)) {
            return false;
        }
        InetSocketAddress target = (InetSocketAddress) address;
        // 回环旁路必须最先判断，避免本机语音流量形成代理环路
        if (LoopbackGuard.isLoopback(target)) {
            return false;
        }
        int port = target.getPort();
        if (port <= 0) {
            return false;
        }
        String host = target.getHostString();
        if (host == null || host.isBlank()) {
            return false;
        }
        int proxyPort = provider.proxyPort();
        if (LoopbackGuard.shouldBypass(host, port, proxyPort)) {
            return false;
        }
        if (!provider.shouldRoute()) {
            return false;
        }
        if (proxyPort <= 0) {
            return false;
        }
        byte[] token = provider.tokenBytes();
        if (token == null || token.length != McnrProtocol.AUTH_TOKEN_LENGTH) {
            return false;
        }
        String key = host.toLowerCase(Locale.ROOT) + ":" + port;
        Tunnel tunnel = tunnels.get(key);
        if (tunnel == null || !tunnel.isOpen()) {
            Tunnel created = openTunnel(key, target, proxyPort, token);
            if (created == null) {
                return false;
            }
            tunnels.put(key, created);
            Tunnel current = tunnels.get(key);
            if (current != created && current != null && current.isOpen()) {
                created.close();
                tunnel = current;
            } else {
                if (tunnel != null) {
                    tunnel.close();
                }
                tunnel = created;
            }
        }
        if (!tunnel.send(payload)) {
            tunnels.remove(key, tunnel);
            tunnel.close();
            return false;
        }
        return true;
    }

    /** 是否存在处于活动状态的 UDP 隧道。 */
    public boolean hasActiveTunnel() {
        for (Tunnel tunnel : tunnels.values()) {
            if (tunnel.isOpen()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 阻塞读取一条回传 UDP 数据报；在没有任何活动隧道时返回 {@code null}，供调用方回退原读取逻辑。
     */
    public Datagram receiveBlocking() throws InterruptedException {
        while (true) {
            Tunnel[] snapshot = tunnels.values().toArray(new Tunnel[0]);
            if (snapshot.length == 0) {
                return null;
            }
            boolean anyOpen = false;
            for (Tunnel tunnel : snapshot) {
                if (tunnel.isOpen()) {
                    anyOpen = true;
                }
                Datagram datagram = tunnel.poll(0);
                if (datagram != null) {
                    return datagram;
                }
            }
            if (!anyOpen) {
                return null;
            }
            Datagram datagram = snapshot[0].poll(200);
            if (datagram != null) {
                return datagram;
            }
        }
    }

    /** 关闭全部隧道并清空映射（语音连接关闭或 Router 关闭时调用）。 */
    public void closeAll() {
        Tunnel[] snapshot = tunnels.values().toArray(new Tunnel[0]);
        tunnels.clear();
        for (Tunnel tunnel : snapshot) {
            tunnel.close();
        }
    }

    private Tunnel openTunnel(String key, InetSocketAddress target, int proxyPort, byte[] token) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(LOOPBACK_HOST, proxyPort), CONNECT_TIMEOUT_MILLIS);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(HANDSHAKE_TIMEOUT_MILLIS);
            String metaJson = McnrProtocol.encodeMetaJson(modId, layer, hint);
            byte[] requestFrame = McnrProtocol.encodeRequest(target.getHostString(), target.getPort(),
                    token, McnrProtocol.MODE_UDP, metaJson);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            out.write(requestFrame);
            out.flush();
            int first = in.read();
            int second = first < 0 ? -1 : in.read();
            if (first < 0 || second < 0) {
                LOGGER.warn("语音 UDP 隧道握手无响应，回退原直连");
                closeQuietly(socket);
                return null;
            }
            byte[] response = new byte[] {(byte) first, (byte) second};
            int status = McnrProtocol.statusOf(response);
            if (status != McnrProtocol.STATUS_OK) {
                LOGGER.warn("语音 UDP 隧道握手被拒绝：{}（状态码 {}），回退原直连",
                        McnrProtocol.statusName(status), String.format(Locale.ROOT, "0x%02X", status));
                closeQuietly(socket);
                return null;
            }
            socket.setSoTimeout(0);
            Tunnel tunnel = new Tunnel(key, socket, out, in, target);
            tunnel.startReader();
            return tunnel;
        } catch (IOException | RuntimeException err) {
            LOGGER.warn("语音 UDP 隧道建立失败（{}），回退原直连", err.getMessage());
            closeQuietly(socket);
            return null;
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // 忽略关闭异常
        }
    }

    /** 单条到目标语音服务器的 UDP 帧流隧道。 */
    private final class Tunnel {
        private final String key;
        private final Socket socket;
        private final OutputStream out;
        private final InputStream in;
        private final InetSocketAddress remoteAddress;
        private final BlockingQueue<byte[]> inbound = new LinkedBlockingQueue<>(MAX_QUEUED_DATAGRAMS);
        private final Object writeLock = new Object();
        private volatile boolean open = true;

        private Tunnel(String key, Socket socket, OutputStream out, InputStream in, InetSocketAddress remoteAddress) {
            this.key = key;
            this.socket = socket;
            this.out = out;
            this.in = in;
            this.remoteAddress = remoteAddress;
        }

        boolean isOpen() {
            return open;
        }

        boolean send(byte[] payload) {
            if (!open) {
                return false;
            }
            try {
                byte[] frame = McnrProtocol.encodeUdpFrame(payload);
                synchronized (writeLock) {
                    out.write(frame);
                    out.flush();
                }
                return true;
            } catch (IOException | RuntimeException err) {
                LOGGER.warn("语音 UDP 帧写入失败（{}），关闭隧道并回退原直连", err.getMessage());
                close();
                return false;
            }
        }

        Datagram poll(long timeoutMillis) throws InterruptedException {
            byte[] payload = timeoutMillis <= 0
                    ? inbound.poll()
                    : inbound.poll(timeoutMillis, TimeUnit.MILLISECONDS);
            if (payload == null) {
                return null;
            }
            return new Datagram(payload, remoteAddress);
        }

        void startReader() {
            Thread thread = new Thread(this::readLoop, "mcnr-voice-udp-" + key);
            thread.setDaemon(true);
            thread.start();
        }

        private void readLoop() {
            try {
                while (open) {
                    int high = in.read();
                    int low = high < 0 ? -1 : in.read();
                    if (high < 0 || low < 0) {
                        break;
                    }
                    int length = ((high & 0xFF) << 8) | (low & 0xFF);
                    if (length <= 0 || length > McnrProtocol.MAX_UDP_PAYLOAD) {
                        break;
                    }
                    byte[] payload = new byte[length];
                    int offset = 0;
                    while (offset < length) {
                        int read = in.read(payload, offset, length - offset);
                        if (read < 0) {
                            throw new IOException("UDP 回传帧被提前截断");
                        }
                        offset += read;
                    }
                    if (!open) {
                        break;
                    }
                    if (!inbound.offer(payload)) {
                        inbound.poll();
                        inbound.offer(payload);
                    }
                }
            } catch (IOException err) {
                if (open) {
                    LOGGER.debug("语音 UDP 隧道读取结束：{}", err.getMessage());
                }
            } finally {
                close();
                tunnels.remove(key, this);
            }
        }

        void close() {
            if (!open) {
                return;
            }
            open = false;
            closeQuietly(socket);
        }
    }
}

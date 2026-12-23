package dev.mcnr;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import dev.mcnr.net.McnrProtocol;
import dev.mcnr.net.UdpTunnelBridge;

/**
 * 语音 Mod UDP 隧道桥接器纯本地单元测试：使用 127.0.0.1 本地 Mock 模拟 Rust 侧车，
 * 验证 MCNR Mode=0x02 请求帧、UDP 帧往返、回环旁路与 Fail-Open 回退，零外网依赖。
 */
class UdpTunnelBridgeTest {

    private static final byte[] TOKEN = HexFormat.of().parseHex("00112233445566778899aabbccddeeff");
    private static final InetSocketAddress REMOTE_VOICE = new InetSocketAddress("203.0.113.10", 24454);

    @Test
    void testTunnelEncodesUdpModeAndRoundTripsPayload() throws Exception {
        byte[] replyPayload = new byte[] {0x11, 0x22, 0x33, 0x44};
        try (MockMcnrServer server = new MockMcnrServer(new byte[] {0x4D, 0x00}, replyPayload)) {
            UdpTunnelBridge bridge = new UdpTunnelBridge(provider(server.getPort(), true),
                    "voicechat", "voice_udp", "unit_test");
            try {
                byte[] payload = new byte[] {(byte) 0xAA, (byte) 0xBB, (byte) 0xCC};
                assertTrue(bridge.send(payload, REMOTE_VOICE), "非回环语音 UDP 应成功进入 MCNR 隧道");
                assertTrue(bridge.hasActiveTunnel(), "发送后应存在活动隧道");

                UdpTunnelBridge.Datagram reply = assertTimeoutPreemptively(Duration.ofSeconds(5),
                        () -> bridge.receiveBlocking());
                assertNotNull(reply, "应收到 Rust 侧车回传的 UDP 帧");
                assertArrayEquals(replyPayload, reply.getPayload(), "回传载荷应逐字节一致");
                assertEquals(REMOTE_VOICE.getHostString(), reply.getRemoteAddress().getHostString());
                assertEquals(REMOTE_VOICE.getPort(), reply.getRemoteAddress().getPort());

                assertTrue(server.await(5, TimeUnit.SECONDS), "Mock 侧车应完成请求读取");
                if (server.getError() != null) {
                    throw new AssertionError("Mock 侧车线程异常", server.getError());
                }
                assertEquals(0x4D, server.getMagic0() & 0xFF, "请求魔数首字节应为 0x4D");
                assertEquals(0x43, server.getMagic1() & 0xFF, "请求魔数次字节应为 0x43");
                assertEquals(McnrProtocol.VERSION, server.getVersion() & 0xFF, "版本号应为 0x01");
                assertEquals(McnrProtocol.MODE_UDP, server.getMode() & 0xFF, "工作模式应为 UDP 帧流 0x02");
                assertArrayEquals(TOKEN, server.getAuthToken(), "鉴权令牌应逐字节一致");
                assertEquals(REMOTE_VOICE.getHostString(), server.getHost(), "请求目标主机应为语音服务器地址");
                assertEquals(REMOTE_VOICE.getPort(), server.getTargetPort(), "请求目标端口应一致");
                assertArrayEquals(payload, server.getReceivedPayload(), "隧道内 UDP 载荷应原样送达");
                assertTrue(server.getMetaJson().contains("\"mod\":\"voicechat\""), "元数据应包含语音 Mod 标识");
                assertTrue(server.getMetaJson().contains("\"layer\":\"voice_udp\""), "元数据应包含语音 UDP 层次");
            } finally {
                bridge.closeAll();
            }
        }
    }

    @Test
    void testLoopbackAndFailOpenReturnFalseForDirectFallback() {
        UdpTunnelBridge ready = new UdpTunnelBridge(provider(1, true), "voicechat", "voice_udp", "test");
        assertFalse(ready.send(new byte[] {1, 2, 3}, new InetSocketAddress("127.0.0.1", 24454)),
                "回环地址必须旁路并回退原直连");
        assertFalse(ready.send(new byte[] {1, 2, 3}, new InetSocketAddress("::1", 24454)),
                "IPv6 回环地址必须旁路并回退原直连");
        assertFalse(ready.send(null, REMOTE_VOICE), "空载荷不得进入隧道");
        assertFalse(ready.send(new byte[0], REMOTE_VOICE), "零长度载荷不得进入隧道");
        assertFalse(ready.send(new byte[] {1}, InetSocketAddress.createUnresolved("example.invalid", 0)),
                "非法端口不得进入隧道");

        UdpTunnelBridge notReady = new UdpTunnelBridge(provider(1, false), "voicechat", "voice_udp", "test");
        assertFalse(notReady.send(new byte[] {1, 2, 3}, REMOTE_VOICE),
                "Sidecar 未就绪时必须 Fail-Open 返回 false");
        assertFalse(notReady.hasActiveTunnel(), "Fail-Open 不应留下活动隧道");
    }

    @Test
    void testUnreachableProxyPortFallsBackDirectly() throws Exception {
        int closedPort;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            closedPort = probe.getLocalPort();
        }
        UdpTunnelBridge bridge = new UdpTunnelBridge(provider(closedPort, true), "voicechat", "voice_udp", "test");
        try {
            assertFalse(bridge.send(new byte[] {9, 8, 7}, REMOTE_VOICE),
                    "本地代理端口不可达时必须返回 false 以回退原直连");
            assertFalse(bridge.hasActiveTunnel(), "隧道建立失败后不应残留活动隧道");
        } finally {
            bridge.closeAll();
        }
    }

    @Test
    void testRejectedHandshakeFallsBackDirectly() throws Exception {
        try (MockMcnrServer server = new MockMcnrServer(new byte[] {0x4D, 0x02}, new byte[0])) {
            UdpTunnelBridge bridge = new UdpTunnelBridge(provider(server.getPort(), true),
                    "voicechat", "voice_udp", "test");
            try {
                assertFalse(bridge.send(new byte[] {1, 2, 3}, REMOTE_VOICE),
                        "握手被拒绝时必须返回 false 以回退原直连");
                assertTrue(server.await(5, TimeUnit.SECONDS), "Mock 侧车应完成拒绝握手");
                if (server.getError() != null) {
                    throw new AssertionError("Mock 侧车线程异常", server.getError());
                }
                assertEquals(McnrProtocol.MODE_UDP, server.getMode() & 0xFF, "拒绝前仍应收到合法 UDP 模式请求");
                assertFalse(bridge.hasActiveTunnel(), "握手拒绝后不应留下活动隧道");
            } finally {
                bridge.closeAll();
            }
        }
    }

    private static UdpTunnelBridge.EndpointProvider provider(int proxyPort, boolean routeEnabled) {
        return new UdpTunnelBridge.EndpointProvider() {
            @Override
            public boolean shouldRoute() {
                return routeEnabled;
            }

            @Override
            public int proxyPort() {
                return proxyPort;
            }

            @Override
            public byte[] tokenBytes() {
                return TOKEN;
            }
        };
    }

    /** 本地 127.0.0.1 Mock MCNR 侧车：解析请求帧、返回状态并回显一帧 UDP 数据。 */
    private static final class MockMcnrServer implements AutoCloseable {
        private final ServerSocket server;
        private final byte[] statusResponse;
        private final byte[] replyPayload;
        private final CountDownLatch finished = new CountDownLatch(1);
        private final Thread thread;

        private volatile Throwable error;
        private volatile int magic0;
        private volatile int magic1;
        private volatile int version;
        private volatile int mode;
        private volatile byte[] authToken = new byte[0];
        private volatile String host = "";
        private volatile int targetPort;
        private volatile String metaJson = "";
        private volatile byte[] receivedPayload = new byte[0];

        private MockMcnrServer(byte[] statusResponse, byte[] replyPayload) throws IOException {
            this.statusResponse = statusResponse.clone();
            this.replyPayload = replyPayload == null ? new byte[0] : replyPayload.clone();
            this.server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            this.thread = new Thread(this::serve, "mcnr-udp-test-server");
            this.thread.setDaemon(true);
            this.thread.start();
        }

        private void serve() {
            try (Socket socket = server.accept()) {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                OutputStream out = socket.getOutputStream();
                magic0 = in.readUnsignedByte();
                magic1 = in.readUnsignedByte();
                version = in.readUnsignedByte();
                mode = in.readUnsignedByte();
                authToken = new byte[McnrProtocol.AUTH_TOKEN_LENGTH];
                in.readFully(authToken);
                int addrType = in.readUnsignedByte();
                if (addrType == 0x01) {
                    byte[] addr = new byte[4];
                    in.readFully(addr);
                    host = InetAddress.getByAddress(addr).getHostAddress();
                } else if (addrType == 0x04) {
                    byte[] addr = new byte[16];
                    in.readFully(addr);
                    host = InetAddress.getByAddress(addr).getHostAddress();
                } else if (addrType == 0x03) {
                    int length = in.readUnsignedByte();
                    byte[] domain = new byte[length];
                    in.readFully(domain);
                    host = new String(domain, StandardCharsets.UTF_8);
                }
                targetPort = in.readUnsignedShort();
                int metaLen = in.readUnsignedShort();
                byte[] metaBytes = new byte[metaLen];
                in.readFully(metaBytes);
                metaJson = new String(metaBytes, StandardCharsets.UTF_8);

                out.write(statusResponse);
                out.flush();
                if (statusResponse.length >= 2 && statusResponse[1] == McnrProtocol.STATUS_OK) {
                    int frameLen = in.readUnsignedShort();
                    byte[] payload = new byte[frameLen];
                    in.readFully(payload);
                    receivedPayload = payload;
                    if (replyPayload.length > 0) {
                        out.write((replyPayload.length >>> 8) & 0xFF);
                        out.write(replyPayload.length & 0xFF);
                        out.write(replyPayload);
                        out.flush();
                    }
                }
                finished.countDown();
                while (in.read() >= 0) {
                    // 保持连接直至测试关闭客户端套接字，便于验证回传帧读取线程
                }
            } catch (IOException err) {
                error = err;
            } finally {
                finished.countDown();
            }
        }

        private int getPort() {
            return server.getLocalPort();
        }

        private boolean await(long timeout, TimeUnit unit) throws InterruptedException {
            return finished.await(timeout, unit);
        }

        private Throwable getError() {
            return error;
        }

        private int getMagic0() {
            return magic0;
        }

        private int getMagic1() {
            return magic1;
        }

        private int getVersion() {
            return version;
        }

        private int getMode() {
            return mode;
        }

        private byte[] getAuthToken() {
            return Arrays.copyOf(authToken, authToken.length);
        }

        private String getHost() {
            return host;
        }

        private int getTargetPort() {
            return targetPort;
        }

        private String getMetaJson() {
            return metaJson;
        }

        private byte[] getReceivedPayload() {
            return Arrays.copyOf(receivedPayload, receivedPayload.length);
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }
}

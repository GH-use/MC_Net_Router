package dev.mcnr.net;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;

/**
 * Netty 连接调用点钩子的纯本地测试：主机名提取、回环直连旁路与非回环重定向到本机 Mock 端口。
 */
class NettyConnectHookTest {

    private static final byte[] TOKEN = new byte[] {
        0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08,
        0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10
    };

    @AfterEach
    void resetProvider() {
        NettyConnectHook.setRouteProviderForTest(null);
    }

    @Test
    void testInetAddressHostNameExtraction() throws Exception {
        InetAddress named = InetAddress.getByAddress("play.example.com", new byte[] {127, 0, 0, 1});
        assertEquals("127.0.0.1", NettyConnectHook.hostNameFor(named), "已解析地址必须只传原始 IP，避免 PTR 污染");
        InetAddress raw = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        assertEquals("127.0.0.1", NettyConnectHook.hostNameFor(raw), "无主机名时应回退 IP 字符串");
    }

    @Test
    void testLoopbackBypassConnectsDirectly() throws Exception {
        NettyConnectHook.setRouteProviderForTest(new FixedProvider(true, 1, "blocked.example.com"));
        try (ServerSocket echo = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread server = new Thread(() -> {
                try (Socket socket = echo.accept()) {
                    byte[] buf = new byte[16];
                    int read = socket.getInputStream().read(buf);
                    if (read > 0) {
                        socket.getOutputStream().write(buf, 0, read);
                        socket.getOutputStream().flush();
                    }
                } catch (IOException ignored) {
                    // 测试结束忽略
                }
            });
            server.setDaemon(true);
            server.start();

            EventLoopGroup group = new NioEventLoopGroup(1);
            try {
                CountDownLatch echoed = new CountDownLatch(1);
                Bootstrap bootstrap = new Bootstrap();
                bootstrap.group(group).channel(NioSocketChannel.class)
                        .handler(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelActive(ChannelHandlerContext ctx) {
                                ctx.writeAndFlush(Unpooled.copiedBuffer("hi", StandardCharsets.UTF_8));
                            }

                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                ByteBuf buf = (ByteBuf) msg;
                                try {
                                    byte[] data = new byte[buf.readableBytes()];
                                    buf.readBytes(data);
                                    if ("hi".equals(new String(data, StandardCharsets.UTF_8))) {
                                        echoed.countDown();
                                    }
                                } finally {
                                    buf.release();
                                }
                            }
                        });
                NettyConnectHook.connect(bootstrap, "127.0.0.1", echo.getLocalPort()).syncUninterruptibly();
                assertTrue(echoed.await(3, TimeUnit.SECONDS), "回环地址必须直接直连原始目标");
            } finally {
                group.shutdownGracefully().syncUninterruptibly();
            }
        }
    }

    @Test
    void testNonLoopbackRedirectsToMockProxy() throws Exception {
        try (ServerSocket proxy = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            NettyConnectHook.setRouteProviderForTest(new FixedProvider(true, proxy.getLocalPort(), "minecraft"));
            CountDownLatch requestSeen = new CountDownLatch(1);
            String[] captured = new String[2];
            Thread mockProxy = new Thread(() -> {
                try (Socket socket = proxy.accept()) {
                    DataInputStream in = new DataInputStream(socket.getInputStream());
                    byte[] head = new byte[4];
                    in.readFully(head);
                    byte[] token = new byte[16];
                    in.readFully(token);
                    byte[] tokenCopy = token.clone();
                    byte atyp = in.readByte();
                    int len = in.readUnsignedByte();
                    byte[] domain = new byte[len];
                    in.readFully(domain);
                    int port = in.readUnsignedShort();
                    int metaLen = in.readUnsignedShort();
                    byte[] meta = new byte[metaLen];
                    in.readFully(meta);
                    captured[0] = new String(head, StandardCharsets.ISO_8859_1) + "|"
                            + new String(domain, StandardCharsets.UTF_8) + ":" + port;
                    captured[1] = atyp + "|" + metaLen;
                    assertArrayEquals(TOKEN, tokenCopy, "令牌必须与全局 Router 一致");
                    OutputStream out = socket.getOutputStream();
                    out.write(new byte[] {0x4D, 0x00});
                    out.flush();
                    requestSeen.countDown();
                    byte[] buf = new byte[16];
                    int read = in.read(buf);
                    if (read > 0) {
                        out.write(buf, 0, read);
                        out.flush();
                    }
                } catch (IOException ignored) {
                    // 测试结束忽略
                }
            });
            mockProxy.setDaemon(true);
            mockProxy.start();

            EventLoopGroup group = new NioEventLoopGroup(1);
            try {
                CountDownLatch echoed = new CountDownLatch(1);
                Bootstrap bootstrap = new Bootstrap();
                bootstrap.group(group).channel(NioSocketChannel.class)
                        .handler(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelActive(ChannelHandlerContext ctx) {
                                ctx.writeAndFlush(Unpooled.copiedBuffer("ok", StandardCharsets.UTF_8));
                            }

                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                ByteBuf buf = (ByteBuf) msg;
                                try {
                                    byte[] data = new byte[buf.readableBytes()];
                                    buf.readBytes(data);
                                    if ("ok".equals(new String(data, StandardCharsets.UTF_8))) {
                                        echoed.countDown();
                                    }
                                } finally {
                                    buf.release();
                                }
                            }
                        });
                NettyConnectHook.connect(bootstrap, "play.example.com", 25565).syncUninterruptibly();
                assertTrue(requestSeen.await(3, TimeUnit.SECONDS), "非回环连接必须重定向到本地 Mock 端口");
                assertTrue(echoed.await(3, TimeUnit.SECONDS), "握手成功后首包必须经 MCNR 处理器送达");
                assertEquals("MC\u0001\u0001|play.example.com:25565", captured[0], "MCNR 请求应保留原始域名与端口");
                assertEquals("3|", captured[1].substring(0, 2), "地址类型应为域名");
            } finally {
                group.shutdownGracefully().syncUninterruptibly();
            }
        }
    }

    private static final class FixedProvider implements NettyConnectHook.RouteProvider {
        private final boolean ready;
        private final int proxyPort;
        private final String modId;

        private FixedProvider(boolean ready, int proxyPort, String modId) {
            this.ready = ready;
            this.proxyPort = proxyPort;
            this.modId = modId;
        }

        @Override
        public boolean ready() {
            return ready;
        }

        @Override
        public int proxyPort() {
            return proxyPort;
        }

        @Override
        public int apiPort() {
            return 1;
        }

        @Override
        public byte[] tokenBytes() {
            return TOKEN;
        }

        @Override
        public String modId() {
            return modId;
        }
    }
}

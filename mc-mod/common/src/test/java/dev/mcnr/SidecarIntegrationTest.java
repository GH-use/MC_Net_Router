package dev.mcnr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.mcnr.net.McnrNettyHandler;
import dev.mcnr.net.McnrProtocol;
import dev.mcnr.net.RouterProxySelector;
import dev.mcnr.net.TagHintClient;
import dev.mcnr.sidecar.SidecarConfig;
import dev.mcnr.sidecar.SidecarManager;
import dev.mcnr.tagging.StackTagResolver;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;

/**
 * Windows 端到端测试：真实拉起 mc-net-router-core.exe，验证 /health、HTTP 代理转发、
 * Netty MCNR 握手自摘除回显，以及强杀伴生进程后的 Fail-Open 降级；全部只使用本地回环 Mock。
 */
class SidecarIntegrationTest {

    private static Path sidecarPath;

    @BeforeAll
    static void checkEnvironment() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        assumeTrue(os.contains("win"), "仅在 Windows 平台执行真实 Sidecar 端到端测试");
        String raw = System.getProperty("mcnr.sidecar.path", "");
        boolean valid = !raw.isBlank() && Files.isRegularFile(Paths.get(raw.trim()));
        assumeTrue(valid, "未提供有效的 -Dmcnr.sidecar.path，跳过真实 Sidecar 端到端测试");
        sidecarPath = Paths.get(raw.trim());
    }

    private SidecarManager startSidecar(Path tempDir) {
        SidecarConfig config = SidecarConfig.builder()
                .gameDir(tempDir)
                .explicitExecutable(sidecarPath)
                .autoRestart(false)
                .build();
        SidecarManager manager = new SidecarManager(config);
        assertTrue(manager.start(), "Sidecar 应成功启动并完成 stdout 握手");
        return manager;
    }

    @Test
    void testHealthEndpointRequiresToken(@TempDir Path tempDir) throws Exception {
        SidecarManager manager = startSidecar(tempDir);
        try {
            assertTrue(manager.isReady(), "启动后应处于就绪状态");
            assertTrue(manager.getProxyPort() > 0, "应解析出数据端口");
            assertTrue(manager.getApiPort() > 0, "应解析出控制端口");

            HttpClient client = HttpClient.newBuilder()
                    .proxy(Proxy.NO_PROXY)
                    .connectTimeout(Duration.ofSeconds(2))
                    .build();

            HttpRequest authorized = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + manager.getApiPort() + "/health"))
                    .timeout(Duration.ofSeconds(3))
                    .header("X-MCNR-Token", manager.getTokenHex())
                    .GET()
                    .build();
            HttpResponse<String> ok = client.send(authorized, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, ok.statusCode(), "带正确令牌的 /health 应返回 200");
            assertTrue(ok.body().contains("ok"), "健康检查响应应包含 ok：" + ok.body());

            HttpRequest unauthorized = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + manager.getApiPort() + "/health"))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            HttpResponse<String> denied = client.send(unauthorized, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(401, denied.statusCode(), "缺失令牌的 /health 应返回 401");
        } finally {
            manager.stop();
        }
    }

    @Test
    void testHttpProxyForwardsToLocalTarget(@TempDir Path tempDir) throws Exception {
        SidecarManager manager = startSidecar(tempDir);
        ServerSocket target = startHttpTarget("hello-from-target");
        try {
            HttpClient proxyClient = HttpClient.newBuilder()
                    .proxy(ProxySelector.of(new InetSocketAddress("127.0.0.1", manager.getProxyPort())))
                    .connectTimeout(Duration.ofSeconds(3))
                    .build();
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + target.getLocalPort() + "/hello"))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> response = proxyClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, response.statusCode(), "经本地 HTTP 代理转发应返回 200");
            assertEquals("hello-from-target", response.body(), "代理转发后的响应体应保持一致");
        } finally {
            closeQuietly(target);
            manager.stop();
        }
    }

    @Test
    void testNettyMcnrHandshakeAndSelfRemoval(@TempDir Path tempDir) throws Exception {
        SidecarManager manager = startSidecar(tempDir);
        ServerSocket echo = startTcpEchoServer();
        EventLoopGroup group = new NioEventLoopGroup(1);
        try {
            byte[] requestFrame = McnrProtocol.encodeRequest(
                    "127.0.0.1",
                    echo.getLocalPort(),
                    manager.getConfig().getTokenBytes(),
                    McnrProtocol.MODE_TCP,
                    McnrProtocol.encodeMetaJson("minecraft", "netty_tcp", "e2e"));

            CountDownLatch echoed = new CountDownLatch(1);
            ByteArrayOutputStream received = new ByteArrayOutputStream();

            Bootstrap bootstrap = new Bootstrap();
            bootstrap.group(group)
                    .channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(new McnrNettyHandler(requestFrame));
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelActive(ChannelHandlerContext ctx) {
                                    // 收到 0x4D 0x00 后下游 channelActive 才会触发，此处发送业务首包
                                    ctx.writeAndFlush(Unpooled.wrappedBuffer("hello-mcnr".getBytes(StandardCharsets.UTF_8)));
                                }

                                @Override
                                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                    ByteBuf buf = (ByteBuf) msg;
                                    try {
                                        byte[] data = new byte[buf.readableBytes()];
                                        buf.readBytes(data);
                                        synchronized (received) {
                                            received.write(data);
                                            if (received.toString(StandardCharsets.UTF_8).contains("hello-mcnr")) {
                                                echoed.countDown();
                                            }
                                        }
                                    } finally {
                                        buf.release();
                                    }
                                }

                                @Override
                                public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                    ctx.close();
                                }
                            });
                        }
                    });

            Channel channel = bootstrap.connect("127.0.0.1", manager.getProxyPort()).sync().channel();
            try {
                assertTrue(echoed.await(10, TimeUnit.SECONDS), "应通过 MCNR 通道收到回显数据");
                assertNull(channel.pipeline().get(McnrNettyHandler.class), "握手完成后 McnrNettyHandler 必须自摘除");
            } finally {
                channel.close().sync();
            }
        } finally {
            group.shutdownGracefully().sync();
            closeQuietly(echo);
            manager.stop();
        }
    }

    @Test
    void testForceKillTriggersFailOpen(@TempDir Path tempDir) throws Exception {
        SidecarManager manager = startSidecar(tempDir);
        RouterProxySelector selector = null;
        try {
            assertTrue(manager.isReady(), "强杀前 Sidecar 应处于就绪状态");
            Process process = manager.getProcess();
            assertNotNull(process, "必须强引用持有伴生进程");
            process.destroyForcibly();
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "伴生进程应被强制结束");

            long deadline = System.currentTimeMillis() + 3000;
            while (manager.isReady() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertFalse(manager.isReady(), "强杀后 SidecarManager 必须判定为未就绪");

            TagHintClient hints = new TagHintClient(manager.getApiPort(), manager.getTokenHex());
            selector = new RouterProxySelector(manager.getProxyPort(), hints, new StackTagResolver(), manager::isReady);
            List<Proxy> proxies = selector.select(URI.create("http://example.com/"));
            assertEquals(1, proxies.size(), "代理选择器应始终返回一条结果");
            assertEquals(Proxy.NO_PROXY, proxies.get(0), "未就绪时必须 Fail-Open 返回直连");
        } finally {
            if (selector != null) {
                selector.close();
            }
            manager.stop();
        }
    }

    @Test
    void testProxySelectorSchemeAndFailOpenRules() {
        try (TagHintClient hints = new TagHintClient(0, SidecarConfig.generateTokenHex())) {
            RouterProxySelector ready = new RouterProxySelector(10808, hints, new StackTagResolver(), () -> true);

            List<Proxy> http = ready.select(URI.create("http://example.com/"));
            assertEquals(Proxy.Type.HTTP, http.get(0).type(), "http URI 应返回 HTTP 代理");
            assertEquals(10808, ((InetSocketAddress) http.get(0).address()).getPort());

            List<Proxy> https = ready.select(URI.create("https://example.com/"));
            assertEquals(Proxy.Type.HTTP, https.get(0).type(), "https URI 应返回 HTTP 代理");

            List<Proxy> socket = ready.select(URI.create("socket://example.com:25565"));
            assertEquals(Proxy.Type.SOCKS, socket.get(0).type(), "socket URI 应返回 SOCKS 代理");

            assertEquals(Proxy.NO_PROXY, ready.select(URI.create("http://127.0.0.1:8080/")).get(0),
                    "回环地址必须直连放行");
            assertEquals(Proxy.NO_PROXY, ready.select(URI.create("http://localhost:8080/")).get(0),
                    "localhost 必须直连放行");

            RouterProxySelector notReady = new RouterProxySelector(10808, hints, new StackTagResolver(), () -> false);
            assertEquals(Proxy.NO_PROXY, notReady.select(URI.create("http://example.com/")).get(0),
                    "Sidecar 未就绪时必须 Fail-Open 返回直连");
        }
    }

    private static ServerSocket startHttpTarget(String body) throws IOException {
        ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread thread = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket socket = server.accept()) {
                    byte[] payload = body.getBytes(StandardCharsets.UTF_8);
                    OutputStream out = socket.getOutputStream();
                    String head = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: "
                            + payload.length + "\r\nConnection: close\r\n\r\n";
                    out.write(head.getBytes(StandardCharsets.UTF_8));
                    out.write(payload);
                    out.flush();
                } catch (IOException ignored) {
                    // 目标服务器关闭或连接中断时结束当前连接
                }
            }
        }, "mcnr-test-http-target");
        thread.setDaemon(true);
        thread.start();
        return server;
    }

    private static ServerSocket startTcpEchoServer() throws IOException {
        ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread thread = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket socket = server.accept()) {
                    InputStream in = socket.getInputStream();
                    OutputStream out = socket.getOutputStream();
                    byte[] buffer = new byte[4096];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                        out.flush();
                    }
                } catch (IOException ignored) {
                    // 对端关闭时继续等待下一个连接
                }
            }
        }, "mcnr-test-echo");
        thread.setDaemon(true);
        thread.start();
        return server;
    }

    private static void closeQuietly(ServerSocket server) {
        try {
            server.close();
        } catch (IOException ignored) {
            // 忽略关闭异常
        }
    }
}

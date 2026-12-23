package dev.mcnr.net;

import java.net.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 标签提示客户端：通过 {@link Proxy#NO_PROXY} 异步向本地控制接口 {@code POST /tag-hint} 上报，
 * 任何失败均只记录调试日志，绝不阻塞调用线程。
 */
public final class TagHintClient implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(TagHintClient.class);

    private final int apiPort;
    private final String tokenHex;
    private final ExecutorService executor;
    private final HttpClient client;

    public TagHintClient(int apiPort, String tokenHex) {
        this.apiPort = apiPort;
        this.tokenHex = tokenHex;
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "mcnr-tag-hint");
            thread.setDaemon(true);
            return thread;
        });
        this.client = HttpClient.newBuilder()
                .proxy(Proxy.NO_PROXY)
                .connectTimeout(Duration.ofMillis(500))
                .executor(this.executor)
                .build();
    }

    /** 异步上报连接标签（host / port / mod / layer）。 */
    public void submit(String host, int port, String modId, String layer) {
        if (apiPort <= 0 || host == null || host.isEmpty()) {
            return;
        }
        String body = "{\"host\":\"" + McnrProtocol.escapeJson(host)
                + "\",\"port\":" + port
                + ",\"mod\":\"" + McnrProtocol.escapeJson(modId)
                + "\",\"layer\":\"" + McnrProtocol.escapeJson(layer) + "\"}";
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + apiPort + "/tag-hint"))
                    .timeout(Duration.ofMillis(800))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("X-MCNR-Token", tokenHex)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            client.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                    .orTimeout(1000, TimeUnit.MILLISECONDS)
                    .whenComplete((response, err) -> {
                        if (err != null) {
                            LOGGER.debug("标签提示上报失败（忽略）：{}", err.getMessage());
                        } else if (response.statusCode() >= 400) {
                            LOGGER.debug("标签提示上报返回非成功状态码：{}", response.statusCode());
                        }
                    });
        } catch (RuntimeException err) {
            LOGGER.debug("标签提示上报异常（忽略）：{}", err.getMessage());
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}

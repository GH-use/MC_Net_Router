package dev.mcnr.sidecar;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Rust 伴生内核托管器：按 SHA-256 前 16 位分目录落盘防 Windows 文件锁，
 * 负责启动、stdout 握手解析、stdin 强引用持有、崩溃退避重启与 Fail-Open 状态查询。
 */
public final class SidecarManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(SidecarManager.class);
    private static final int MAX_RESTART_ATTEMPTS = 5;
    private static final int MAX_BACKOFF_SECONDS = 30;

    /** 伴生内核生命周期状态。 */
    public enum State {
        /** 尚未启动或已停止。 */
        STOPPED,
        /** 正在启动与握手。 */
        STARTING,
        /** 正在运行且已完成握手。 */
        RUNNING,
        /** 异常退出后等待退避重启。 */
        RESTARTING,
        /** 启动失败或已放弃重启，按 Fail-Open 放行直连。 */
        FAILED
    }

    private final SidecarConfig config;
    private final ScheduledExecutorService scheduler;
    private final AtomicInteger restartAttempt = new AtomicInteger();

    /** 强引用持有的伴生进程。 */
    private volatile Process process;
    /** 强引用持有的 stdin 管道，防止 GC 提前关闭触发 Rust 侧 stdin EOF 自毁。 */
    private volatile OutputStream stdinStream;
    /** 强引用持有的内核级 TCP /watchdog 持久连接。 */
    private volatile Socket watchdogSocket;
    private volatile int proxyPort = -1;
    private volatile int apiPort = -1;
    private volatile State state = State.STOPPED;
    private volatile boolean shuttingDown;
    private volatile boolean shutdownHookRegistered;

    public SidecarManager(SidecarConfig config) {
        this.config = config;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "mcnr-sidecar-scheduler");
            thread.setDaemon(true);
            return thread;
        });
        registerShutdownHook();
    }

    private void registerShutdownHook() {
        if (shutdownHookRegistered) {
            return;
        }
        shutdownHookRegistered = true;
        Runtime.getRuntime().addShutdownHook(new Thread(this::shutdownFromHook, "mcnr-sidecar-shutdown"));
    }

    /** JVM 关闭钩子：先断开看门狗与 stdin，再强制清理伴生进程，杜绝孤儿残留。 */
    private void shutdownFromHook() {
        try {
            stop();
        } catch (RuntimeException err) {
            LOGGER.debug("ShutdownHook 清理 Sidecar 异常：{}", err.getMessage());
        } finally {
            Process child = process;
            if (child != null && child.isAlive()) {
                child.destroyForcibly();
            }
        }
    }

    /**
     * 启动伴生内核并等待 stdout 握手；任何失败均返回 {@code false} 并保持 Fail-Open 语义。
     */
    public synchronized boolean start() {
        if (shuttingDown) {
            return false;
        }
        if (isReady()) {
            return true;
        }
        state = State.STARTING;
        try {
            if (!isWindows()) {
                LOGGER.warn("当前平台不是 Windows x86_64，Sidecar 不可用，已按 Fail-Open 放行直连");
                state = State.FAILED;
                return false;
            }
            Path executable = resolveExecutable();
            Path configPath = config.getConfigPath().toAbsolutePath();
            if (configPath.getParent() != null) {
                Files.createDirectories(configPath.getParent());
            }
            ProcessBuilder builder = new ProcessBuilder(executable.toString());
            if (executable.getParent() != null) {
                builder.directory(executable.getParent().toFile());
            }
            Map<String, String> env = builder.environment();
            env.put("MCNR_TOKEN", config.getTokenHex());
            env.put("MCNR_CONFIG", configPath.toString());
            env.put("MCNR_LOG_LEVEL", config.getLogLevel());

            Process child = builder.start();
            this.process = child;
            this.stdinStream = child.getOutputStream();

            startStderrPump(child);
            String handshake = readHandshake(child);
            if (handshake == null) {
                LOGGER.warn("Sidecar stdout 握手超时（>{}ms），按 Fail-Open 放行直连", SidecarConfig.HANDSHAKE_TIMEOUT_MILLIS);
                cleanupProcess(child);
                scheduleRestartIfNeeded();
                return false;
            }
            int parsedProxy = parsePort(handshake, "proxy_port");
            int parsedApi = parsePort(handshake, "api_port");
            if (parsedProxy <= 0 || parsedApi <= 0) {
                LOGGER.warn("Sidecar 握手内容非法：{}，按 Fail-Open 放行直连", handshake);
                cleanupProcess(child);
                scheduleRestartIfNeeded();
                return false;
            }
            this.proxyPort = parsedProxy;
            this.apiPort = parsedApi;
            if (!connectWatchdog(parsedApi, config.getTokenHex())) {
                LOGGER.warn("Sidecar /watchdog 保活连接建立失败，按 Fail-Open 放行直连");
                cleanupProcess(child);
                scheduleRestartIfNeeded();
                return false;
            }
            this.state = State.RUNNING;
            this.restartAttempt.set(0);
            startExitWatcher(child);
            LOGGER.info("Sidecar 已就绪：proxy_port={} api_port={}", proxyPort, apiPort);
            return true;
        } catch (IOException | RuntimeException err) {
            LOGGER.warn("Sidecar 启动失败（{}），按 Fail-Open 放行直连", err.getMessage());
            state = State.FAILED;
            scheduleRestartIfNeeded();
            return false;
        }
    }

    /** 是否处于可用的就绪状态；调用方在未就绪时必须放行直连。 */
    public boolean isReady() {
        Process child = process;
        return state == State.RUNNING && child != null && child.isAlive();
    }

    public State getState() {
        return state;
    }

    public int getProxyPort() {
        return proxyPort;
    }

    public int getApiPort() {
        return apiPort;
    }

    public String getTokenHex() {
        return config.getTokenHex();
    }

    public SidecarConfig getConfig() {
        return config;
    }

    /** 返回当前伴生进程引用（可能为 {@code null}）。 */
    public Process getProcess() {
        return process;
    }

    /** 关闭看门狗与 stdin 触发 Rust 侧自毁，并回收进程与调度器。 */
    public synchronized void stop() {
        shuttingDown = true;
        scheduler.shutdownNow();
        closeWatchdog();
        OutputStream stdin = stdinStream;
        if (stdin != null) {
            try {
                stdin.close();
            } catch (IOException err) {
                LOGGER.debug("关闭 Sidecar stdin 失败（忽略）：{}", err.getMessage());
            }
        }
        Process child = process;
        if (child != null) {
            try {
                if (!child.waitFor(1500, TimeUnit.MILLISECONDS)) {
                    child.destroy();
                    if (!child.waitFor(1000, TimeUnit.MILLISECONDS)) {
                        child.destroyForcibly();
                    }
                }
                // 在 Windows 上给系统短暂时间释放已终止进程的可执行文件映射与句柄
                Thread.sleep(100);
            } catch (InterruptedException err) {
                Thread.currentThread().interrupt();
                child.destroyForcibly();
            }
        }
        process = null;
        stdinStream = null;
        proxyPort = -1;
        apiPort = -1;
        state = State.STOPPED;
    }

    private void closeWatchdog() {
        Socket socket = watchdogSocket;
        watchdogSocket = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException err) {
                LOGGER.debug("关闭看门狗连接失败（忽略）：{}", err.getMessage());
            }
        }
    }

    /** 建立 /watchdog 持久连接：连接断开或收到 RST 时 Rust 侧门无条件立即退出。 */
    private boolean connectWatchdog(int apiPort, String tokenHex) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress("127.0.0.1", apiPort), 1000);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(2000);
            OutputStream out = socket.getOutputStream();
            String request = "GET /watchdog HTTP/1.1\r\nHost: 127.0.0.1\r\nX-MCNR-Token: "
                    + tokenHex + "\r\nConnection: keep-alive\r\n\r\n";
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            String statusLine = reader.readLine();
            if (statusLine == null || !statusLine.contains(" 200 ")) {
                LOGGER.warn("Sidecar /watchdog 握手响应非法：{}", statusLine);
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // 忽略关闭异常
                }
                return false;
            }
            socket.setSoTimeout(0);
            this.watchdogSocket = socket;
            Thread drain = new Thread(() -> {
                try {
                    while (reader.read() != -1) {
                        // 持续排空响应头与保活连接，只等待对端断开信号
                    }
                } catch (IOException ignored) {
                    // 连接关闭或 RST 时结束读取
                }
            }, "mcnr-watchdog-reader");
            drain.setDaemon(true);
            drain.start();
            return true;
        } catch (IOException | RuntimeException err) {
            LOGGER.warn("Sidecar /watchdog 连接失败：{}", err.getMessage());
            try {
                socket.close();
            } catch (IOException ignored) {
                // 忽略关闭异常
            }
            return false;
        }
    }

    private void startStderrPump(Process child) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(child.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    LOGGER.info("[sidecar] {}", line);
                }
            } catch (IOException err) {
                LOGGER.debug("Sidecar stderr 读取结束：{}", err.getMessage());
            }
        }, "mcnr-sidecar-stderr");
        thread.setDaemon(true);
        thread.start();
    }

    /** 读取 stdout 唯一握手行，并持续排空后续输出避免管道阻塞。 */
    private String readHandshake(Process child) {
        BlockingQueue<String> queue = new LinkedBlockingQueue<>();
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
                String line = br.readLine();
                if (line != null) {
                    queue.offer(line);
                }
                String rest;
                while ((rest = br.readLine()) != null) {
                    LOGGER.debug("Sidecar stdout 附加输出：{}", rest);
                }
            } catch (IOException err) {
                LOGGER.debug("Sidecar stdout 读取结束：{}", err.getMessage());
            }
        }, "mcnr-sidecar-stdout");
        reader.setDaemon(true);
        reader.start();
        try {
            return queue.poll(SidecarConfig.HANDSHAKE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private void startExitWatcher(Process child) {
        Thread watcher = new Thread(() -> {
            try {
                int code = child.waitFor();
                if (shuttingDown || child != process) {
                    return;
                }
                closeWatchdog();
                LOGGER.warn("Sidecar 进程异常退出（退出码 {}），按 Fail-Open 放行直连", code);
                state = State.RESTARTING;
                scheduleRestartIfNeeded();
            } catch (InterruptedException err) {
                Thread.currentThread().interrupt();
            }
        }, "mcnr-sidecar-exit");
        watcher.setDaemon(true);
        watcher.start();
    }

    private void cleanupProcess(Process child) {
        closeWatchdog();
        OutputStream stdin = stdinStream;
        if (stdin != null) {
            try {
                stdin.close();
            } catch (IOException ignored) {
                // 忽略关闭异常
            }
        }
        child.destroy();
        try {
            if (!child.waitFor(800, TimeUnit.MILLISECONDS)) {
                child.destroyForcibly();
            }
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            child.destroyForcibly();
        }
        if (process == child) {
            process = null;
            stdinStream = null;
        }
    }

    private void scheduleRestartIfNeeded() {
        if (shuttingDown || !config.isAutoRestart()) {
            state = State.FAILED;
            return;
        }
        int attempt = restartAttempt.incrementAndGet();
        if (attempt > MAX_RESTART_ATTEMPTS) {
            LOGGER.warn("Sidecar 重启次数已达上限（{} 次），保持 Fail-Open 直连", MAX_RESTART_ATTEMPTS);
            state = State.FAILED;
            return;
        }
        int delaySeconds = Math.min(MAX_BACKOFF_SECONDS, 1 << Math.min(attempt - 1, 5));
        state = State.RESTARTING;
        LOGGER.info("Sidecar 将在 {} 秒后尝试第 {} 次重启", delaySeconds, attempt);
        scheduler.schedule(() -> {
            if (shuttingDown) {
                return;
            }
            if (!start()) {
                LOGGER.warn("Sidecar 第 {} 次重启未成功", attempt);
            }
        }, delaySeconds, TimeUnit.SECONDS);
    }

    /**
     * 解析 Sidecar 可执行文件：
     * 优先使用显式路径（系统属性 {@code -Dmcnr.sidecar.path}），否则从 JAR 资源读取并校验 SHA-256，
     * 最终写入 {@code <缓存目录>/<sha256前16位>/mc-net-router-core.exe} 实现多开防文件锁。
     */
    private Path resolveExecutable() throws IOException {
        byte[] binary;
        String expectedSha;
        if (config.getExplicitExecutable() != null) {
            Path explicit = config.getExplicitExecutable();
            if (!Files.isRegularFile(explicit)) {
                throw new IOException("指定的 Sidecar 可执行文件不存在：" + explicit);
            }
            binary = Files.readAllBytes(explicit);
            Path shaFile = explicit.resolveSibling(explicit.getFileName().toString() + SidecarConfig.CHECKSUM_SUFFIX);
            String actual = sha256Hex(binary);
            if (Files.isRegularFile(shaFile)) {
                expectedSha = parseChecksum(Files.readString(shaFile, StandardCharsets.UTF_8));
                if (!expectedSha.equals(actual)) {
                    throw new IOException("Sidecar 校验失败：期望 " + expectedSha + "，实际 " + actual);
                }
            } else {
                expectedSha = actual;
            }
        } else {
            binary = readResource(SidecarConfig.DEFAULT_RESOURCE_PATH);
            if (binary == null) {
                throw new IOException("JAR 内缺少 Sidecar 资源：" + SidecarConfig.DEFAULT_RESOURCE_PATH);
            }
            byte[] checksumBytes = readResource(SidecarConfig.DEFAULT_RESOURCE_PATH + SidecarConfig.CHECKSUM_SUFFIX);
            if (checksumBytes == null) {
                throw new IOException("JAR 内缺少 Sidecar 校验文件："
                        + SidecarConfig.DEFAULT_RESOURCE_PATH + SidecarConfig.CHECKSUM_SUFFIX);
            }
            expectedSha = parseChecksum(new String(checksumBytes, StandardCharsets.UTF_8));
            String actual = sha256Hex(binary);
            if (!expectedSha.equals(actual)) {
                throw new IOException("Sidecar 校验失败：期望 " + expectedSha + "，实际 " + actual);
            }
        }

        String prefix = expectedSha.substring(0, 16);
        Path target = config.getCacheBaseDir().resolve(prefix).resolve(SidecarConfig.EXECUTABLE_FILE_NAME);
        if (Files.isRegularFile(target)) {
            String cachedSha = sha256Hex(Files.readAllBytes(target));
            if (expectedSha.equals(cachedSha)) {
                cleanupOldCacheDirs(target.getParent().getParent(), prefix);
                return target;
            }
        }
        Files.createDirectories(target.getParent());
        // 先写入临时文件再原子替换，避免并发多开读到半截文件
        Path temp = target.resolveSibling(SidecarConfig.EXECUTABLE_FILE_NAME + "." + ProcessHandle.current().pid() + ".tmp");
        Files.write(temp, binary);
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException err) {
            Files.deleteIfExists(temp);
            if (!Files.isRegularFile(target)) {
                throw err;
            }
        }
        cleanupOldCacheDirs(target.getParent().getParent(), prefix);
        return target;
    }

    /** 清理缓存根目录下非当前哈希的旧版本目录，遇 Windows 多开占用静默跳过。 */
    static void cleanupOldCacheDirs(Path binRoot, String currentHash16) {
        if (binRoot == null || !Files.isDirectory(binRoot)) {
            return;
        }
        try (Stream<Path> children = Files.list(binRoot)) {
            children.forEach(child -> {
                String name = child.getFileName().toString();
                if (name.equals(currentHash16)) {
                    return;
                }
                deleteRecursivelyQuietly(child);
            });
        } catch (IOException | RuntimeException err) {
            LOGGER.debug("清理旧 Sidecar 缓存目录失败（忽略）：{}", err.getMessage());
        }
    }

    private static void deleteRecursivelyQuietly(Path path) {
        try {
            if (Files.isDirectory(path)) {
                try (Stream<Path> entries = Files.list(path)) {
                    entries.forEach(SidecarManager::deleteRecursivelyQuietly);
                }
            }
            Files.deleteIfExists(path);
        } catch (IOException | SecurityException | RuntimeException ignored) {
            // 旧版本进程仍占用文件时静默跳过，不影响当前启动
        }
    }

    private static byte[] readResource(String path) throws IOException {
        ClassLoader loader = SidecarManager.class.getClassLoader();
        try (InputStream stream = loader.getResourceAsStream(path)) {
            if (stream == null) {
                return null;
            }
            return stream.readAllBytes();
        }
    }

    private static String parseChecksum(String content) throws IOException {
        String trimmed = content == null ? "" : content.trim();
        if (trimmed.isEmpty()) {
            throw new IOException("Sidecar 校验文件为空");
        }
        String token = trimmed.split("\\s+")[0].toLowerCase(Locale.ROOT);
        if (token.length() != 64) {
            throw new IOException("Sidecar 校验摘要长度非法：" + token.length());
        }
        return token;
    }

    static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(data));
        } catch (NoSuchAlgorithmException err) {
            throw new IllegalStateException("当前 JDK 不支持 SHA-256", err);
        }
    }

    /** 从握手 JSON 中提取指定端口的整数值；缺失或非法返回 -1。 */
    static int parsePort(String json, String key) {
        if (json == null) {
            return -1;
        }
        String token = "\"" + key + "\"";
        int keyIndex = json.indexOf(token);
        if (keyIndex < 0) {
            return -1;
        }
        int colon = json.indexOf(':', keyIndex + token.length());
        if (colon < 0) {
            return -1;
        }
        int index = colon + 1;
        while (index < json.length() && Character.isWhitespace(json.charAt(index))) {
            index++;
        }
        int start = index;
        while (index < json.length() && Character.isDigit(json.charAt(index))) {
            index++;
        }
        if (index == start) {
            return -1;
        }
        try {
            return Integer.parseInt(json.substring(start, index));
        } catch (NumberFormatException err) {
            return -1;
        }
    }

    private static boolean isWindows() {
        String os = System.getProperty("os.name", "");
        return os.toLowerCase(Locale.ROOT).contains("win");
    }
}

package dev.mcnr.sidecar;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Sidecar 配置：鉴权令牌、配置文件路径、日志级别、原生二进制查找路径与缓存基准目录。
 */
public final class SidecarConfig {

    /** JAR 内原生二进制资源路径（与 project-docs 第 5.1 节冻结路径保持一致）。 */
    public static final String DEFAULT_RESOURCE_PATH = "natives/windows-x86_64/mc-net-router-core.exe";
    /** 校验文件后缀，内容仅包含 SHA-256 十六进制摘要。 */
    public static final String CHECKSUM_SUFFIX = ".sha256";
    /** 允许通过系统属性覆盖 Sidecar 可执行文件路径（本地测试与自定义部署使用）。 */
    public static final String EXECUTABLE_OVERRIDE_PROPERTY = "mcnr.sidecar.path";
    /** stdout 握手行等待超时。 */
    public static final long HANDSHAKE_TIMEOUT_MILLIS = 3000L;
    /** 原生可执行文件名。 */
    public static final String EXECUTABLE_FILE_NAME = "mc-net-router-core.exe";

    private final String tokenHex;
    private final Path configPath;
    private final String logLevel;
    private final Path gameDir;
    private final Path explicitExecutable;
    private final boolean autoRestart;

    private SidecarConfig(Builder builder) {
        this.tokenHex = normalizeToken(builder.tokenHex);
        this.gameDir = builder.gameDir;
        this.configPath = builder.configPath != null ? builder.configPath : defaultConfigPath(builder.gameDir);
        this.logLevel = builder.logLevel != null && !builder.logLevel.isBlank() ? builder.logLevel : "info";
        this.explicitExecutable = builder.explicitExecutable;
        this.autoRestart = builder.autoRestart;
    }

    /**
     * 创建配置构建器；未显式提供可执行文件时自动读取 {@code -Dmcnr.sidecar.path}。
     */
    public static Builder builder() {
        return new Builder();
    }

    /** 生成 32 位小写十六进制令牌（16 字节安全随机数）。 */
    public static String generateTokenHex() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /** 解析十六进制令牌为 16 字节数组。 */
    public byte[] getTokenBytes() {
        return HexFormat.of().parseHex(tokenHex);
    }

    public String getTokenHex() {
        return tokenHex;
    }

    public Path getConfigPath() {
        return configPath;
    }

    public String getLogLevel() {
        return logLevel;
    }

    public Path getGameDir() {
        return gameDir;
    }

    public Path getExplicitExecutable() {
        return explicitExecutable;
    }

    public boolean isAutoRestart() {
        return autoRestart;
    }

    /**
     * 计算 Windows 防文件锁缓存基准目录：
     * {@code <游戏目录>/.mcnr-cache/bin}，缺失游戏目录时回退到 {@code %LOCALAPPDATA%\mc-net-router\bin}。
     */
    public Path getCacheBaseDir() {
        if (gameDir != null) {
            return gameDir.resolve(".mcnr-cache").resolve("bin");
        }
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            return Paths.get(localAppData, "mc-net-router", "bin");
        }
        return Paths.get(System.getProperty("user.home", "."), ".mcnr-cache", "bin");
    }

    private static Path defaultConfigPath(Path gameDir) {
        if (gameDir != null) {
            return gameDir.resolve("mc-net-router.toml");
        }
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            return Paths.get(localAppData, "mc-net-router", "mc-net-router.toml");
        }
        return Paths.get(System.getProperty("user.home", "."), ".mcnr-cache", "mc-net-router.toml");
    }

    private static String normalizeToken(String raw) {
        if (raw == null || raw.isBlank()) {
            return generateTokenHex();
        }
        String token = raw.trim().toLowerCase(Locale.ROOT);
        if (token.length() != 32) {
            throw new IllegalArgumentException("MCNR 令牌长度非法：要求 32 位十六进制，当前 " + token.length() + " 位");
        }
        for (int i = 0; i < token.length(); i++) {
            char ch = token.charAt(i);
            boolean hex = (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f');
            if (!hex) {
                throw new IllegalArgumentException("MCNR 令牌含非十六进制字符：" + ch);
            }
        }
        return token;
    }

    /** Sidecar 配置构建器。 */
    public static final class Builder {
        private String tokenHex;
        private Path configPath;
        private String logLevel = "info";
        private Path gameDir;
        private Path explicitExecutable;
        private boolean autoRestart = true;

        private Builder() {
        }

        public Builder token(String tokenHex) {
            this.tokenHex = tokenHex;
            return this;
        }

        public Builder configPath(Path configPath) {
            this.configPath = configPath;
            return this;
        }

        public Builder logLevel(String logLevel) {
            this.logLevel = logLevel;
            return this;
        }

        public Builder gameDir(Path gameDir) {
            this.gameDir = gameDir;
            return this;
        }

        public Builder explicitExecutable(Path explicitExecutable) {
            this.explicitExecutable = explicitExecutable;
            return this;
        }

        public Builder autoRestart(boolean autoRestart) {
            this.autoRestart = autoRestart;
            return this;
        }

        public SidecarConfig build() {
            Path executable = explicitExecutable;
            if (executable == null) {
                String override = System.getProperty(EXECUTABLE_OVERRIDE_PROPERTY);
                if (override != null && !override.isBlank()) {
                    executable = Paths.get(override.trim());
                }
            }
            this.explicitExecutable = executable;
            return new SidecarConfig(this);
        }
    }
}

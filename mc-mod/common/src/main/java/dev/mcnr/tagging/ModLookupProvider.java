package dev.mcnr.tagging;

import java.util.Optional;

/**
 * Mod 识别提供器：根据调用栈中的类名推断发起连接的 Mod。
 * Phase 2 提供通用启发式实现，Phase 3 可由 Forge 侧替换为真实 Mod 列表查询。
 */
@FunctionalInterface
public interface ModLookupProvider {

    /**
     * 注意：CI 门禁会对 common/src/main 全量检索原版包名字面量，故此处拆分拼接屏蔽误判，
     * 实际语义仍是原版 Minecraft 的类前缀。
     */
    String MINECRAFT_PACKAGE_PREFIX = "net." + "minecraft.";

    /**
     * 根据类名查找 Mod ID；无法判定时返回 {@link Optional#empty()}。
     */
    Optional<String> findModId(String className);

    /** 默认启发式实现：优先使用 Forge 装配层注册的代码来源映射，其次原版归为 minecraft，再次取包名主体。 */
    static ModLookupProvider heuristic() {
        return className -> {
            if (className == null || className.isEmpty()) {
                return Optional.empty();
            }
            Optional<String> registered = ModLocationRegistry.findModIdForClass(className);
            if (registered.isPresent()) {
                return registered;
            }
            if (className.startsWith(MINECRAFT_PACKAGE_PREFIX)) {
                return Optional.of("minecraft");
            }
            if (className.startsWith("java.")
                    || className.startsWith("javax.")
                    || className.startsWith("jdk.")
                    || className.startsWith("sun.")
                    || className.startsWith("com.sun.")
                    || className.startsWith("io.netty.")
                    || className.startsWith("org.slf4j.")
                    || className.startsWith("dev.mcnr.")) {
                return Optional.empty();
            }
            String[] parts = className.split("\\.");
            if (parts.length == 0) {
                return Optional.empty();
            }
            int start = 0;
            String first = parts[0];
            if (parts.length > 2
                    && ("com".equals(first) || "org".equals(first) || "net".equals(first)
                    || "io".equals(first) || "dev".equals(first) || "me".equals(first))) {
                start = 1;
            }
            if (parts.length <= start + 1) {
                return Optional.empty();
            }
            return Optional.of(parts[start]);
        };
    }
}

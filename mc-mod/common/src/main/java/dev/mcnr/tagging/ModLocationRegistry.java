package dev.mcnr.tagging;

import java.net.URL;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Mod 代码来源注册表：由 Forge 装配层根据 ModList 填写的 CodeSource 路径到 modId 映射。
 * 通过类资源 URL 反查所属 Mod，避免依赖任何加载器 API。
 */
public final class ModLocationRegistry {

    private static final Map<String, String> LOCATION_TO_MOD = new ConcurrentHashMap<>();

    private ModLocationRegistry() {
    }

    /** 注册一个代码来源 URL（如 mods/xxx.jar）对应的 modId。 */
    public static void register(URL codeSource, String modId) {
        if (codeSource == null) {
            return;
        }
        register(codeSource.toString(), modId);
    }

    /** 注册一个代码来源路径字符串对应的 modId。 */
    public static void register(String codeSource, String modId) {
        if (codeSource == null || modId == null || modId.isBlank()) {
            return;
        }
        LOCATION_TO_MOD.put(normalize(codeSource), modId.trim());
    }

    /** 根据类名推断其所属 Mod ID；未命中返回 {@link Optional#empty()}。 */
    public static Optional<String> findModIdForClass(String className) {
        if (className == null || className.isEmpty()) {
            return Optional.empty();
        }
        try {
            ClassLoader loader = Thread.currentThread().getContextClassLoader();
            if (loader == null) {
                loader = ModLocationRegistry.class.getClassLoader();
            }
            URL resource = loader.getResource(className.replace('.', '/') + ".class");
            if (resource == null) {
                return Optional.empty();
            }
            String location = extractLocation(resource.toString());
            if (location == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(LOCATION_TO_MOD.get(normalize(location)));
        } catch (RuntimeException err) {
            return Optional.empty();
        }
    }

    /** 清空注册表（测试辅助）。 */
    public static void clear() {
        LOCATION_TO_MOD.clear();
    }

    private static String extractLocation(String resourceUrl) {
        if (resourceUrl.startsWith("jar:")) {
            int separator = resourceUrl.indexOf("!/");
            if (separator > 4) {
                return resourceUrl.substring(4, separator);
            }
            return null;
        }
        if (resourceUrl.startsWith("file:")) {
            int slash = resourceUrl.lastIndexOf('/');
            if (slash > 5) {
                return resourceUrl.substring(0, slash);
            }
        }
        return null;
    }

    private static String normalize(String value) {
        String result = value.trim().replace('\\', '/').toLowerCase(Locale.ROOT);
        if (result.startsWith("file:")) {
            result = result.substring(5);
        }
        while (result.contains("//")) {
            result = result.replace("//", "/");
        }
        if (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}

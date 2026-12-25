package dev.mcnr.i18n;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 游戏内按钮与服务端无关的双语文本支持：优先通过唯一 JVM 签名反射
 * {@code net.minecraft.locale.Language} 获取当前语言与翻译，非 Minecraft 环境按 JVM Locale 安全回退。
 */
public final class McnrI18n {

    private static final String LANGUAGE_CLASS = "net.minecraft.locale.Language";
    private static final String LANG_CODE_KEY = "mcnr.lang.code";
    private static final Pattern ENTRY_PATTERN = Pattern.compile(
            "\"((?:\\\\.|[^\"\\\\])+)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
    private static final Map<String, String> ZH = loadLanguage("zh_cn");
    private static final Map<String, String> EN = loadLanguage("en_us");

    private McnrI18n() {
    }

    /** 当前界面语言代码：优先 Minecraft 语言文件，其次 JVM Locale。 */
    public static String currentLanguageCode() {
        String fromGame = gameLanguageCode();
        if (fromGame != null && !fromGame.isEmpty()) {
            return normalizeLanguageCode(fromGame);
        }
        return fallbackLanguageCode(Locale.getDefault());
    }

    /** 按当前语言翻译键值；Minecraft 语言接口不可用时回退内置资源。 */
    public static String translate(String key) {
        String code = currentLanguageCode();
        Map<String, String> fallbackMap = "en".equals(code) ? EN : ZH;
        String fallback = fallbackMap.getOrDefault(key, ZH.getOrDefault(key, key));
        String fromGame = gameTranslate(key, fallback);
        if (fromGame != null && !fromGame.isEmpty()) {
            return fromGame;
        }
        return fallback;
    }

    /** 给面板地址追加语言参数，已有查询参数时使用 &amp; 连接。 */
    public static String appendLanguage(String baseUrl, String languageCode) {
        if (baseUrl == null || baseUrl.isEmpty()) {
            return baseUrl;
        }
        String separator = baseUrl.indexOf('?') >= 0 ? "&" : "?";
        String code = "en".equals(normalizeLanguageCode(languageCode)) ? "en" : "zh";
        return baseUrl + separator + "lang=" + code;
    }

    /** 无 Minecraft 反射时按 JVM 默认 Locale 选择语言。 */
    public static String fallbackLanguageCode(Locale locale) {
        if (locale != null && locale.getLanguage().toLowerCase(Locale.ROOT).startsWith("zh")) {
            return "zh";
        }
        return "en";
    }

    /** 将语言代码归一为 zh 或 en，zh_* 统一回退简体中文。 */
    public static String normalizeLanguageCode(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (value.startsWith("zh")) {
            return "zh";
        }
        if (value.startsWith("en")) {
            return "en";
        }
        return value;
    }

    private static Object gameLanguageInstance() {
        try {
            ClassLoader loader = McnrI18n.class.getClassLoader();
            Class<?> languageClass = Class.forName(LANGUAGE_CLASS, false, loader);
            for (Method method : languageClass.getMethods()) {
                if (!Modifier.isStatic(method.getModifiers()) || method.getParameterCount() != 0) {
                    continue;
                }
                if (languageClass.isAssignableFrom(method.getReturnType())) {
                    method.setAccessible(true);
                    Object instance = method.invoke(null);
                    if (instance != null) {
                        return instance;
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // 非 Minecraft 环境安全回退
        }
        return null;
    }

    private static String gameTranslate(String key, String fallback) {
        Object instance = gameLanguageInstance();
        if (instance == null) {
            return null;
        }
        try {
            for (Method method : instance.getClass().getMethods()) {
                if (Modifier.isStatic(method.getModifiers()) || method.getParameterCount() != 2) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                if (params[0] == String.class && params[1] == String.class
                        && method.getReturnType() == String.class) {
                    method.setAccessible(true);
                    Object value = method.invoke(instance, key, fallback);
                    if (value instanceof String && !((String) value).isEmpty()) {
                        return (String) value;
                    }
                }
            }
            for (Method method : instance.getClass().getMethods()) {
                if (Modifier.isStatic(method.getModifiers()) || method.getParameterCount() != 1) {
                    continue;
                }
                if (method.getParameterTypes()[0] == String.class && method.getReturnType() == String.class) {
                    method.setAccessible(true);
                    Object value = method.invoke(instance, key);
                    if (value instanceof String && !((String) value).isEmpty() && !key.equals(value)) {
                        return (String) value;
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // 反射失败时安全回退
        }
        return null;
    }

    private static String gameLanguageCode() {
        Object instance = gameLanguageInstance();
        if (instance == null) {
            return null;
        }
        try {
            for (Method method : instance.getClass().getMethods()) {
                if (Modifier.isStatic(method.getModifiers()) || method.getParameterCount() != 2) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                if (params[0] == String.class && params[1] == String.class
                        && method.getReturnType() == String.class) {
                    method.setAccessible(true);
                    Object value = method.invoke(instance, LANG_CODE_KEY, "");
                    if (value instanceof String && !((String) value).isEmpty()) {
                        return (String) value;
                    }
                }
            }
            for (Method method : instance.getClass().getMethods()) {
                if (Modifier.isStatic(method.getModifiers()) || method.getParameterCount() != 1) {
                    continue;
                }
                if (method.getParameterTypes()[0] == String.class && method.getReturnType() == String.class) {
                    method.setAccessible(true);
                    Object value = method.invoke(instance, LANG_CODE_KEY);
                    if (value instanceof String && !((String) value).isEmpty()
                            && !LANG_CODE_KEY.equals(value)) {
                        return (String) value;
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // 反射失败时安全回退
        }
        return null;
    }

    private static Map<String, String> loadLanguage(String fileName) {
        String resource = "assets/mcnetrouter/lang/" + fileName + ".json";
        try (InputStream input = McnrI18n.class.getClassLoader().getResourceAsStream(resource)) {
            if (input == null) {
                return Collections.emptyMap();
            }
            StringBuilder text = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    text.append(line).append('\n');
                }
            }
            Map<String, String> map = new HashMap<>();
            Matcher matcher = ENTRY_PATTERN.matcher(text.toString());
            while (matcher.find()) {
                map.put(unescape(matcher.group(1)), unescape(matcher.group(2)));
            }
            return Collections.unmodifiableMap(map);
        } catch (IOException | RuntimeException ignored) {
            return Collections.emptyMap();
        }
    }

    private static String unescape(String text) {
        return text.replace("\\\"", "\"").replace("\\\\", "\\").replace("\\n", "\n");
    }
}

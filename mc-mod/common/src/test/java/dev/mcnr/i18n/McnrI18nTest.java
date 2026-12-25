package dev.mcnr.i18n;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

class McnrI18nTest {

    private static final Pattern ENTRY_PATTERN = Pattern.compile(
            "\"((?:\\\\.|[^\"\\\\])+)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");

    @Test
    void testFallbackWithoutMinecraftUsesLocale() {
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.SIMPLIFIED_CHINESE);
            assertEquals("zh", McnrI18n.currentLanguageCode(), "无 MC 反射时应按 JVM Locale 回退简体中文");
            Locale.setDefault(Locale.US);
            assertEquals("en", McnrI18n.currentLanguageCode(), "无 MC 反射时应按 JVM Locale 回退英文");
        } finally {
            Locale.setDefault(original);
        }
        assertEquals("zh", McnrI18n.fallbackLanguageCode(new Locale("zh", "TW")), "zh_* 应回退简体");
        assertEquals("zh", McnrI18n.normalizeLanguageCode("zh_tw"), "zh_* 语言代码应归一为 zh");
        assertEquals("en", McnrI18n.normalizeLanguageCode("en_us"), "en_* 语言代码应归一为 en");
    }

    @Test
    void testAppendLanguageToPanelUrl() {
        assertEquals(
                "http://127.0.0.1:8080/ui?token=abc&lang=en",
                McnrI18n.appendLanguage("http://127.0.0.1:8080/ui?token=abc", "en"),
                "已有查询参数必须使用 & 追加 lang");
        assertEquals(
                "http://127.0.0.1:8080/ui?token=abc&lang=zh",
                McnrI18n.appendLanguage("http://127.0.0.1:8080/ui?token=abc", "zh_TW"),
                "zh_* 必须归一为 lang=zh");
        assertEquals(
                "http://127.0.0.1:8080/ui?lang=en",
                McnrI18n.appendLanguage("http://127.0.0.1:8080/ui", "en"),
                "无查询参数时必须使用 ? 追加 lang");
    }

    @Test
    void testLanguageResourceKeySetsAligned() throws IOException {
        Path langDir = locateLangDir();
        Map<String, String> zh = parseFlatJson(langDir.resolve("zh_cn.json"));
        Map<String, String> en = parseFlatJson(langDir.resolve("en_us.json"));
        assertEquals(zh.keySet(), en.keySet(), "en_us.json 与 zh_cn.json 的键集合必须 100% 对齐");
        assertEquals("zh", zh.get("mcnr.lang.code"));
        assertEquals("en", en.get("mcnr.lang.code"));
        assertTrue(zh.keySet().contains("mcnr.route.on"));
        assertTrue(en.keySet().contains("mcnr.panel.advanced"));
    }

    private static Path locateLangDir() {
        Path cwd = Path.of("").toAbsolutePath();
        Path[] candidates = new Path[] {
                cwd.resolve("src/main/resources/assets/mcnetrouter/lang"),
                cwd.resolve("../forge/src/main/resources/assets/mcnetrouter/lang"),
                cwd.resolve("forge/src/main/resources/assets/mcnetrouter/lang"),
                cwd.resolve("mc-mod/forge/src/main/resources/assets/mcnetrouter/lang")
        };
        for (Path candidate : candidates) {
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("未找到语言资源目录，请确认 forge 资源已检出");
    }

    private static Map<String, String> parseFlatJson(Path path) throws IOException {
        String text = Files.readString(path, StandardCharsets.UTF_8);
        Map<String, String> result = new HashMap<>();
        Matcher matcher = ENTRY_PATTERN.matcher(text);
        while (matcher.find()) {
            result.put(matcher.group(1), matcher.group(2));
        }
        return result;
    }
}

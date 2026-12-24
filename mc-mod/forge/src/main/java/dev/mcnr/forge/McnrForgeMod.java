package dev.mcnr.forge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.file.Path;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.mcnr.McNetRouter;
import dev.mcnr.tagging.ModLocationRegistry;
import net.minecraftforge.fml.common.Mod;

/**
 * Forge 1.20.1–最新 单端入口：仅客户端启用；专用服务端通过反射检测后静默跳过。
 * 通过反射读取 ModList 建立 CodeSource -> modId 映射，并调用 {@link McNetRouter#init()}。
 */
@Mod("mcnetrouter")
public final class McnrForgeMod {

    private static final Logger LOGGER = LoggerFactory.getLogger(McnrForgeMod.class);

    public McnrForgeMod() {
        if (!isClientEnvironment()) {
            return;
        }
        try {
            registerModCodeSources();
        } catch (ReflectiveOperationException | RuntimeException err) {
            LOGGER.warn("读取 Forge ModList 建立 Mod 映射失败（忽略）：{}", err.getMessage());
        }
        Path gameDir = resolveGameDir();
        if (gameDir != null) {
            McNetRouter.getInstance().init(gameDir);
        } else {
            McNetRouter.getInstance().init();
        }
        McnrClientScreenUi.register();
    }

    /** 通过反射读取 FMLEnvironment.dist 判断是否为客户端环境；无法判定时按服务端处理以确保静默。 */
    private static boolean isClientEnvironment() {
        try {
            ClassLoader loader = McnrForgeMod.class.getClassLoader();
            Class<?> environmentClass = Class.forName("net.minecraftforge.fml.loading.FMLEnvironment", true, loader);
            Field distField = environmentClass.getField("dist");
            Object dist = distField.get(null);
            boolean client = dist != null && "CLIENT".equalsIgnoreCase(String.valueOf(dist));
            if (!client) {
                LOGGER.info("检测到专用服务端环境，静默跳过 MC-Net-Router 初始化");
            }
            return client;
        } catch (ReflectiveOperationException | RuntimeException err) {
            LOGGER.warn("无法判定 Forge 运行环境（{}），按服务端静默跳过", err.getMessage());
            return false;
        }
    }

    /** 反射读取 ModList，把每个 Mod 的代码来源路径映射到 modId。 */
    private static void registerModCodeSources() throws ReflectiveOperationException {
        ClassLoader loader = McnrForgeMod.class.getClassLoader();
        Class<?> modListClass = Class.forName("net.minecraftforge.fml.ModList", true, loader);
        Method getMethod = modListClass.getMethod("get");
        Object modList = getMethod.invoke(null);
        if (modList == null) {
            return;
        }
        Method getModsMethod = modListClass.getMethod("getMods");
        Object modsObject = getModsMethod.invoke(modList);
        if (!(modsObject instanceof List<?>)) {
            return;
        }
        int count = 0;
        for (Object modInfo : (List<?>) modsObject) {
            try {
                URL location = extractCodeSource(modInfo);
                if (location == null) {
                    continue;
                }
                Method getModId = modInfo.getClass().getMethod("getModId");
                Object modId = getModId.invoke(modInfo);
                if (modId != null) {
                    ModLocationRegistry.register(location, String.valueOf(modId));
                    count++;
                }
            } catch (ReflectiveOperationException | RuntimeException err) {
                LOGGER.debug("跳过单个 Mod 的代码来源解析：{}", err.getMessage());
            }
        }
        LOGGER.info("已登记 {} 个 Mod 代码来源映射", count);
    }

    private static URL extractCodeSource(Object modInfo) throws ReflectiveOperationException {
        Object owningFile = modInfo.getClass().getMethod("getOwningFile").invoke(modInfo);
        if (owningFile == null) {
            return null;
        }
        Object modFile = owningFile.getClass().getMethod("getFile").invoke(owningFile);
        if (modFile == null) {
            return null;
        }
        Object path = modFile.getClass().getMethod("getFilePath").invoke(modFile);
        if (path instanceof Path) {
            try {
                return ((Path) path).toUri().toURL();
            } catch (MalformedURLException err) {
                return null;
            }
        }
        return null;
    }

    /** 通过反射读取 FMLPaths.GAMEDIR.get()；失败时返回 null 由通用核心回退到 LOCALAPPDATA。 */
    private static Path resolveGameDir() {
        try {
            ClassLoader loader = McnrForgeMod.class.getClassLoader();
            Class<?> pathsClass = Class.forName("net.minecraftforge.fml.loading.FMLPaths", true, loader);
            Field gameDirField = pathsClass.getField("GAMEDIR");
            Object gameDirHolder = gameDirField.get(null);
            if (gameDirHolder == null) {
                return null;
            }
            Object value = gameDirHolder.getClass().getMethod("get").invoke(gameDirHolder);
            return value instanceof Path ? (Path) value : null;
        } catch (ReflectiveOperationException | RuntimeException err) {
            LOGGER.debug("读取 FMLPaths.GAMEDIR 失败（忽略）：{}", err.getMessage());
            return null;
        }
    }
}

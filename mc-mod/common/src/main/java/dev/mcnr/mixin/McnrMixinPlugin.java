package dev.mcnr.mixin;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Set;

import org.objectweb.asm.tree.ClassNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * MC-Net-Router Mixin 配置插件：仅通过类路径资源探测目标类是否存在（禁止 Class.forName），
 * 据此在 1.20.1–最新版本间动态开关新旧 Authlib 与可选 HTTP 客户端 Mixin。
 */
public final class McnrMixinPlugin implements IMixinConfigPlugin {

    private static final Logger LOGGER = LoggerFactory.getLogger(McnrMixinPlugin.class);

    /** 旧版 Authlib（1.20.1–1.20.2，4.x）特征类资源。 */
    private static final String LEGACY_AUTHLIB_RESOURCE =
            "com/mojang/authlib/yggdrasil/YggdrasilAuthenticationService.class";
    /** 新版 Authlib（1.20.3–最新，6.x）特征类资源。 */
    private static final String MODERN_AUTHLIB_RESOURCE =
            "com/mojang/authlib/minecraft/client/MinecraftClient.class";
    /** OkHttp 客户端特征类资源。 */
    private static final String OKHTTP_RESOURCE = "okhttp3/OkHttpClient.class";
    /** Apache HttpClient 特征类资源。 */
    private static final String APACHE_HTTP_RESOURCE = "org/apache/http/client/HttpClient.class";
    /** Simple Voice Chat 客户端 UDP 套接字实现类资源（用于条件启用 UDP 隧道 Mixin）。 */
    private static final String SIMPLE_VOICE_CHAT_RESOURCE = OptionalVoiceChatMixins.SIMPLE_VOICE_CHAT_SOCKET_RESOURCE;

    private boolean legacyAuthlib;
    private boolean modernAuthlib;
    private boolean okHttpPresent;
    private boolean apacheHttpPresent;
    private boolean simpleVoiceChatPresent;

    @Override
    public void onLoad(String mixinPackage) {
        ClassLoader loader = McnrMixinPlugin.class.getClassLoader();
        legacyAuthlib = hasResource(loader, LEGACY_AUTHLIB_RESOURCE);
        modernAuthlib = hasResource(loader, MODERN_AUTHLIB_RESOURCE);
        okHttpPresent = hasResource(loader, OKHTTP_RESOURCE);
        apacheHttpPresent = hasResource(loader, APACHE_HTTP_RESOURCE);
        simpleVoiceChatPresent = hasResource(loader, SIMPLE_VOICE_CHAT_RESOURCE);
        LOGGER.info("MCNR Mixin 环境探测：legacyAuthlib={} modernAuthlib={} okhttp={} apacheHttp={} simpleVoiceChat={}",
                legacyAuthlib, modernAuthlib, okHttpPresent, apacheHttpPresent, simpleVoiceChatPresent);
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        String simpleName = mixinClassName.substring(mixinClassName.lastIndexOf('.') + 1);
        if ("AuthlibLegacyProxyMixin".equals(simpleName)) {
            return legacyAuthlib && !modernAuthlib;
        }
        if ("AuthlibModernProxyMixin".equals(simpleName)) {
            return modernAuthlib;
        }
        if ("OkHttpClientMixin".equals(simpleName)) {
            return okHttpPresent;
        }
        if ("ApacheHttpClientMixin".equals(simpleName)) {
            return apacheHttpPresent;
        }
        if ("SimpleVoiceChatUdpMixin".equals(simpleName)) {
            return simpleVoiceChatPresent;
        }
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
        // 无需聚合目标类
    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        // 无前置处理
    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        // 无后置处理
    }

    private static boolean hasResource(ClassLoader loader, String path) {
        if (loader == null) {
            return false;
        }
        try (InputStream stream = loader.getResourceAsStream(path)) {
            return stream != null;
        } catch (IOException err) {
            return false;
        }
    }
}

package dev.mcnr.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 新版 Authlib（1.20.3–最新，6.x）代理接管 Mixin（remap = false）：
 * 构造结束时把内部 {@code java.net.http.HttpClient} 字段替换为使用全局代理选择器的客户端。
 */
@Mixin(targets = "com.mojang.authlib.minecraft.client.MinecraftClient", remap = false)
public abstract class AuthlibModernProxyMixin {

    @Inject(method = "<init>", at = @At("RETURN"), remap = false)
    private void mcnr$replaceAuthlibHttpClient(CallbackInfo ci) {
        McnrMixinSupport.replaceHttpClientField(this);
    }
}

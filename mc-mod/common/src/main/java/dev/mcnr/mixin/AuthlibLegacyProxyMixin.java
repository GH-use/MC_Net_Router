package dev.mcnr.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 旧版 Authlib（1.20.1–1.20.2，4.x）代理接管 Mixin（remap = false）：
 * 构造结束时把内部 {@code java.net.Proxy} 字段替换为指向本地 Sidecar 的 HTTP 代理。
 */
@Mixin(targets = "com.mojang.authlib.HttpAuthenticationService", remap = false)
public abstract class AuthlibLegacyProxyMixin {

    @Inject(method = "<init>", at = @At("RETURN"), remap = false)
    private void mcnr$replaceAuthlibProxy(CallbackInfo ci) {
        McnrMixinSupport.replaceProxyField(this);
    }
}

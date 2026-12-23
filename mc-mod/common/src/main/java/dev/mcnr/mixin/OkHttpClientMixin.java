package dev.mcnr.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 可选 OkHttp 代理接管 Mixin（remap = false）：类存在时由插件启用，
 * 构造结束时把内部 {@code java.net.Proxy} 字段替换为本地 Sidecar 的 HTTP 代理。
 */
@Mixin(targets = "okhttp3.OkHttpClient", remap = false)
public abstract class OkHttpClientMixin {

    @Inject(method = "<init>", at = @At("RETURN"), remap = false)
    private void mcnr$replaceOkHttpProxy(CallbackInfo ci) {
        McnrMixinSupport.replaceProxyField(this);
    }
}

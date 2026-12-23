package dev.mcnr.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 可选 Apache HttpClient 代理接管 Mixin（remap = false）：类存在时由插件启用，
 * 在构建客户端前注入本地 Sidecar 的 HTTP 代理（HttpHost 通过反射构造）。
 */
@Mixin(targets = "org.apache.http.impl.client.HttpClientBuilder", remap = false)
public abstract class ApacheHttpClientMixin {

    @Inject(method = "build", at = @At("HEAD"), remap = false)
    private void mcnr$applyApacheProxy(CallbackInfo ci) {
        McnrMixinSupport.applyApacheHttpClientProxy(this);
    }
}

package dev.mcnr.mixin;

import java.net.InetSocketAddress;
import java.net.SocketAddress;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import dev.mcnr.net.LoopbackGuard;
import dev.mcnr.net.UdpTunnelBridge;

/**
 * Simple Voice Chat 客户端 UDP 隧道 Mixin（remap = false）：由 {@link McnrMixinPlugin} 在检测到
 * {@code ClientVoicechatSocketImpl} 资源后才启用；Send 优先走 MCNR Mode=0x02 隧道，失败时放行原直连逻辑，
 * Read 在隧道活动时消费回传帧并构造 RawUdpPacket 返回。
 */
@Mixin(targets = "de.maxhenkel.voicechat.plugins.impl.ClientVoicechatSocketImpl", remap = false)
public abstract class SimpleVoiceChatUdpMixin {

    private static final Logger LOGGER = LoggerFactory.getLogger(SimpleVoiceChatUdpMixin.class);

    @Inject(method = "send", at = @At("HEAD"), cancellable = true, remap = false)
    private void mcnr$interceptVoiceSend(byte[] data, SocketAddress address, CallbackInfo ci) {
        // 第一行回环旁路检查：本机地址必须直接放行
        if (address instanceof InetSocketAddress && LoopbackGuard.isLoopback((InetSocketAddress) address)) {
            return;
        }
        if (McnrMixinSupport.tunnelVoiceDatagram(data, address)) {
            ci.cancel();
        }
    }

    @Inject(method = "read", at = @At("HEAD"), cancellable = true, remap = false)
    private void mcnr$interceptVoiceRead(CallbackInfoReturnable<Object> cir) {
        if (!McnrMixinSupport.hasVoiceTunnel()) {
            return;
        }
        try {
            UdpTunnelBridge.Datagram datagram = McnrMixinSupport.receiveVoiceDatagramBlocking();
            if (datagram == null) {
                return;
            }
            Object packet = McnrMixinSupport.createRawUdpPacket(
                    cir.getReturnType(), datagram.getPayload(), datagram.getRemoteAddress());
            if (packet != null) {
                cir.setReturnValue(packet);
            }
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            // 线程被中断时不接管，交回原读取逻辑
        } catch (RuntimeException err) {
            LOGGER.debug("语音 UDP 隧道读取异常，回退原直连（{}）", err.getMessage());
        }
    }

    @Inject(method = "close", at = @At("HEAD"), remap = false)
    private void mcnr$closeVoiceTunnels(CallbackInfo ci) {
        McnrMixinSupport.closeVoiceTunnels();
    }
}

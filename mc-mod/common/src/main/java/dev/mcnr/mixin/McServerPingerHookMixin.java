package dev.mcnr.mixin;

import org.spongepowered.asm.mixin.Mixin;

/**
 * 空壳 Mixin：不注入任何 MC 方法名或 SRG 名，仅用于触发 McnrMixinPlugin.postApply
 * 对 net.minecraft.client.multiplayer.ServerStatusPinger 中 Bootstrap.connect 调用点的 ASM 原地改写。
 */
@Mixin(targets = "net.minecraft.client.multiplayer.ServerStatusPinger", remap = false)
public abstract class McServerPingerHookMixin {
}

package dev.mcnr.mixin;

/**
 * 可选语音 Mod Mixin 清单说明：
 * 具体实现为 {@link SimpleVoiceChatUdpMixin}，仅当运行环境存在 Simple Voice Chat 客户端套接字类时
 * 由 {@link McnrMixinPlugin} 通过类路径资源探测动态启用。
 */
public final class OptionalVoiceChatMixins {

    /** Simple Voice Chat 客户端 UDP 套接字实现类资源路径。 */
    public static final String SIMPLE_VOICE_CHAT_SOCKET_RESOURCE =
            "de/maxhenkel/voicechat/plugins/impl/ClientVoicechatSocketImpl.class";

    private OptionalVoiceChatMixins() {
    }
}

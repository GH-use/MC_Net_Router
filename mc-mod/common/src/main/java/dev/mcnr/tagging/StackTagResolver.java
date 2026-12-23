package dev.mcnr.tagging;

import java.util.Optional;

/**
 * 调用栈标签解析器：通过 {@link StackWalker} 扫描当前线程调用栈，
 * 依据 {@link ModLookupProvider} 推断发起网络连接的 Mod，供标签上报与 MetaJson 使用。
 */
public final class StackTagResolver {

    private static final String UNKNOWN_MOD = "unknown";

    private final ModLookupProvider provider;
    private final StackWalker stackWalker;

    /** 使用默认启发式提供器构建解析器。 */
    public StackTagResolver() {
        this(ModLookupProvider.heuristic());
    }

    /** 使用自定义提供器构建解析器。 */
    public StackTagResolver(ModLookupProvider provider) {
        this.provider = provider != null ? provider : ModLookupProvider.heuristic();
        this.stackWalker = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    }

    /** 解析当前调用栈对应的 Mod ID；无法判定返回 {@code "unknown"}。 */
    public String resolveModId() {
        try {
            Optional<String> found = stackWalker.walk(frames -> frames
                    .filter(frame -> !frame.getClassName().startsWith("dev.mcnr.tagging."))
                    .map(frame -> provider.findModId(frame.getClassName()))
                    .filter(Optional::isPresent)
                    .map(Optional::get)
                    .findFirst());
            return found.orElse(UNKNOWN_MOD);
        } catch (RuntimeException err) {
            return UNKNOWN_MOD;
        }
    }

    /** 使用显式类名解析 Mod ID（便于测试与自定义调用方复用）。 */
    public String resolveModId(String className) {
        return provider.findModId(className).orElse(UNKNOWN_MOD);
    }
}

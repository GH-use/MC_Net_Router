package dev.mcnr.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * McnrMixinPlugin ASM 改写逻辑的纯本地测试：验证 4 个 Bootstrap.connect 签名被原地替换，
 * 其余调用点保持不变。
 */
class McnrMixinPluginRewriteTest {

    @Test
    void testRewriteBootstrapConnectCalls() {
        ClassNode target = new ClassNode();
        InsnList instructions = new InsnList();
        String[] descriptors = new String[] {
            "(Ljava/net/SocketAddress;)Lio/netty/channel/ChannelFuture;",
            "(Ljava/net/SocketAddress;Ljava/net/SocketAddress;)Lio/netty/channel/ChannelFuture;",
            "(Ljava/lang/String;I)Lio/netty/channel/ChannelFuture;",
            "(Ljava/net/InetAddress;I)Lio/netty/channel/ChannelFuture;"
        };
        for (String desc : descriptors) {
            instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,
                    "io/netty/bootstrap/Bootstrap", "connect", desc, false));
        }
        instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,
                "io/netty/bootstrap/Bootstrap", "connect", "(Ljava/net/SocketAddress;)Lio/netty/channel/ChannelFuture;", false));
        instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL,
                "io/netty/bootstrap/Bootstrap", "bind", "(I)Lio/netty/channel/ChannelFuture;", false));
        MethodNode method = new MethodNode(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        method.instructions = instructions;
        target.methods.add(method);

        assertEquals(5, McnrMixinPlugin.rewriteBootstrapConnectCalls(target), "应改写 5 处 connect 调用");
        int staticCount = 0;
        int virtualLeft = 0;
        for (org.objectweb.asm.tree.AbstractInsnNode node = instructions.getFirst(); node != null; node = node.getNext()) {
            if (!(node instanceof MethodInsnNode)) {
                continue;
            }
            MethodInsnNode call = (MethodInsnNode) node;
            if ("connect".equals(call.name) && "dev/mcnr/net/NettyConnectHook".equals(call.owner)) {
                assertEquals(Opcodes.INVOKESTATIC, call.getOpcode(), "改写后必须是 INVOKESTATIC");
                assertEquals(true, call.desc.startsWith("(Lio/netty/bootstrap/Bootstrap;"), "描述符须插入 Bootstrap 参数");
                staticCount++;
            } else if ("connect".equals(call.name) && "io/netty/bootstrap/Bootstrap".equals(call.owner)) {
                virtualLeft++;
            }
        }
        assertEquals(5, staticCount, "全部 connect 调用应指向钩子");
        assertEquals(0, virtualLeft, "不应残留原始 Bootstrap.connect 调用");
    }
}

package dev.mcnr.net;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.concurrent.ScheduledFuture;

/**
 * MCNR 握手前置处理器（位于 Pipeline 最前端）：
 * channelActive 时写出 MCNR 请求帧头并暂缓向下游传播 channelActive；
 * 握手期（默认 500ms 超时）缓存早发写数据；收到 0x4D 0x00 后补发 fireChannelActive、
 * 顺序 flush 缓存并将自身从 Pipeline 摘除，后续流量零开销原生直通。
 */
public final class McnrNettyHandler extends ChannelDuplexHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(McnrNettyHandler.class);
    /** 握手响应固定长度：2 字节。 */
    private static final int RESPONSE_LENGTH = 2;
    /** 默认握手超时时间。 */
    public static final long DEFAULT_HANDSHAKE_TIMEOUT_MILLIS = 500L;

    private final byte[] requestFrame;
    private final long handshakeTimeoutMillis;
    private final Queue<ByteBuf> pendingWrites = new ArrayDeque<>();
    private final ByteBuf responseBuffer = Unpooled.buffer(RESPONSE_LENGTH);

    private boolean handshakeDone;
    private ScheduledFuture<?> timeoutFuture;

    /** 使用默认 500ms 握手超时构建处理器。 */
    public McnrNettyHandler(byte[] requestFrame) {
        this(requestFrame, DEFAULT_HANDSHAKE_TIMEOUT_MILLIS);
    }

    /** 使用指定握手超时构建处理器。 */
    public McnrNettyHandler(byte[] requestFrame, long handshakeTimeoutMillis) {
        if (requestFrame == null || requestFrame.length == 0) {
            throw new IllegalArgumentException("MCNR 请求帧不能为空");
        }
        this.requestFrame = requestFrame.clone();
        this.handshakeTimeoutMillis = handshakeTimeoutMillis > 0
                ? handshakeTimeoutMillis
                : DEFAULT_HANDSHAKE_TIMEOUT_MILLIS;
    }

    /** 握手是否已完成（完成后处理器即被摘除）。 */
    public boolean isHandshakeDone() {
        return handshakeDone;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        // 先写出 MCNR 请求帧头，暂不向下游传播 channelActive，避免业务首包抢跑
        ctx.writeAndFlush(Unpooled.wrappedBuffer(requestFrame)).addListener(future -> {
            if (!future.isSuccess()) {
                LOGGER.warn("MCNR 请求帧写出失败：{}", future.cause() == null ? "未知原因" : future.cause().getMessage());
                ctx.close();
            }
        });
        timeoutFuture = ctx.executor().schedule(() -> {
            if (!handshakeDone) {
                LOGGER.warn("MCNR 握手超时（>{}ms），按 Fail-Open 关闭当前连接", handshakeTimeoutMillis);
                ctx.close();
            }
        }, handshakeTimeoutMillis, TimeUnit.MILLISECONDS);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (handshakeDone) {
            ctx.fireChannelRead(msg);
            return;
        }
        if (!(msg instanceof ByteBuf)) {
            ctx.fireChannelRead(msg);
            return;
        }
        ByteBuf buf = (ByteBuf) msg;
        boolean handedOff = false;
        try {
            int need = RESPONSE_LENGTH - responseBuffer.readableBytes();
            int take = Math.min(need, buf.readableBytes());
            if (take > 0) {
                responseBuffer.writeBytes(buf, buf.readerIndex(), take);
                buf.skipBytes(take);
            }
            if (responseBuffer.readableBytes() < RESPONSE_LENGTH) {
                return;
            }
            byte[] response = new byte[RESPONSE_LENGTH];
            responseBuffer.readBytes(response);
            int status = McnrProtocol.statusOf(response);
            if (status != McnrProtocol.STATUS_OK) {
                LOGGER.warn("MCNR 握手被拒绝：{}（状态码 {}）", McnrProtocol.statusName(status),
                        String.format(java.util.Locale.ROOT, "0x%02X", status));
                ctx.close();
                return;
            }
            finishHandshake(ctx);
            if (buf.isReadable()) {
                ctx.fireChannelRead(buf);
                handedOff = true;
            }
        } finally {
            if (!handedOff) {
                buf.release();
            }
        }
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (handshakeDone) {
            ctx.write(msg, promise);
            return;
        }
        if (msg instanceof ByteBuf) {
            // 握手期缓存早发数据，待收到 0x4D 0x00 后按序补发
            pendingWrites.add(((ByteBuf) msg).retain());
            promise.setSuccess();
            return;
        }
        ctx.write(msg, promise);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        cancelTimeout();
        releasePendingWrites();
        ctx.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        LOGGER.warn("MCNR 握手通道异常，关闭连接：{}", cause.getMessage());
        cancelTimeout();
        releasePendingWrites();
        ctx.close();
    }

    private void finishHandshake(ChannelHandlerContext ctx) {
        handshakeDone = true;
        cancelTimeout();
        // 收到 0x4D 0x00 后补发 channelActive，让下游处理器开始发送业务首包
        ctx.fireChannelActive();
        while (!pendingWrites.isEmpty()) {
            ByteBuf pending = pendingWrites.poll();
            ctx.write(pending);
        }
        ctx.flush();
        // 自摘除后不再参与任何数据搬运，实现零开销原生流直通
        if (ctx.pipeline().context(this) != null) {
            ctx.pipeline().remove(this);
        }
    }

    private void cancelTimeout() {
        ScheduledFuture<?> future = timeoutFuture;
        if (future != null) {
            future.cancel(false);
            timeoutFuture = null;
        }
    }

    private void releasePendingWrites() {
        ByteBuf pending;
        while ((pending = pendingWrites.poll()) != null) {
            pending.release();
        }
    }
}

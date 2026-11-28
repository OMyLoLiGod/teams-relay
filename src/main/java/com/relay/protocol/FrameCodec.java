package com.relay.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * 二进制帧格式（一个 WebSocket binary frame = 一个 Frame）：
 * <pre>
 *   [1 byte type][4 bytes header length N][N bytes header JSON (UTF-8)][payload ...]
 * </pre>
 */
public final class FrameCodec {

    public static final JsonMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private FrameCodec() {
    }

    public static WebSocketFrame encode(Frame f) {
        byte[] header = JSON.writeValueAsBytes(f.header());
        byte[] payload = f.payload();
        ByteBuf buf = Unpooled.buffer(5 + header.length + payload.length);
        buf.writeByte(f.type().code);
        buf.writeInt(header.length);
        buf.writeBytes(header);
        buf.writeBytes(payload);
        return new BinaryWebSocketFrame(buf);
    }

    public static Frame decode(ByteBuf buf) {
        if (buf.readableBytes() < 5) {
            throw new IllegalArgumentException("frame too short");
        }
        FrameType type = FrameType.of(buf.readByte());
        int headerLen = buf.readInt();
        if (headerLen < 0 || headerLen > buf.readableBytes()) {
            throw new IllegalArgumentException("bad header length " + headerLen);
        }
        byte[] header = new byte[headerLen];
        buf.readBytes(header);
        byte[] payload = new byte[buf.readableBytes()];
        buf.readBytes(payload);
        return new Frame(type, JSON.readValue(header, FrameHeader.class), payload);
    }
}

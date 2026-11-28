package com.relay.transport;

import com.relay.protocol.Frame;
import com.relay.protocol.FrameType;
import com.relay.protocol.Protocol;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;

/** body 字节流与 BODY 帧之间的转换工具。 */
public final class Chunks {

    private Chunks() {
    }

    /** 拷贝出字节并释放 DataBuffer，之后的代码就不用关心 Netty 引用计数。 */
    public static byte[] toBytes(DataBuffer buf) {
        try {
            byte[] bytes = new byte[buf.readableByteCount()];
            buf.read(bytes);
            return bytes;
        } finally {
            DataBufferUtils.release(buf);
        }
    }

    public static DataBuffer wrap(byte[] bytes) {
        return DefaultDataBufferFactory.sharedInstance.wrap(bytes);
    }

    /** 把任意大小的块切成 <= CHUNK_BYTES 的块。 */
    public static Flux<byte[]> rechunk(Flux<byte[]> in) {
        return in.concatMapIterable(Chunks::split);
    }

    static List<byte[]> split(byte[] b) {
        if (b.length <= Protocol.CHUNK_BYTES) {
            return b.length == 0 ? List.of() : List.of(b);
        }
        List<byte[]> out = new ArrayList<>(b.length / Protocol.CHUNK_BYTES + 1);
        for (int off = 0; off < b.length; off += Protocol.CHUNK_BYTES) {
            int len = Math.min(Protocol.CHUNK_BYTES, b.length - off);
            byte[] part = new byte[len];
            System.arraycopy(b, off, part, 0, len);
            out.add(part);
        }
        return out;
    }

    /** 受流控约束的 BODY 帧流：每块发送前先拿到额度；上游只会在额度可用时被继续请求（真正的背压）。 */
    public static Flux<Frame> credited(Flux<byte[]> chunks, FlowCredit credit, FrameType type, String id) {
        return chunks.concatMap(b -> credit.acquire(b.length).thenReturn(Frame.body(type, id, b)), 1);
    }
}

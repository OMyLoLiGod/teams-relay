package com.relay.protocol;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import lombok.experimental.Accessors;

/**
 * 帧头部（JSON）。所有帧类型共用一个结构，未使用的字段为 null 且不会被序列化。
 * Jackson 直接读写字段，Lombok 生成链式 setter 方便构造。
 */
@Data
@Accessors(chain = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonAutoDetect(fieldVisibility = Visibility.ANY, getterVisibility = Visibility.NONE,
        isGetterVisibility = Visibility.NONE, setterVisibility = Visibility.NONE)
public class FrameHeader {

    private String id;

    // HELLO / HELLO_OK
    private Integer protocol;
    private String agentVersion;

    // MSG / MSG_ACK
    private RelayMessage msg;
    private Boolean ok;
    private String error;

    // AGENT_STATUS
    private Integer stuckFiles;
    private Long oldestStuckSeconds;

    public static FrameHeader id(String id) {
        return new FrameHeader().setId(id);
    }
}

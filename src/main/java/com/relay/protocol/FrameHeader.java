package com.relay.protocol;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import lombok.experimental.Accessors;

import java.util.List;
import java.util.Map;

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

    // REQ_START
    private String route;
    private String method;
    /** 原始（未解码）路径，以 / 开头。 */
    private String path;
    /** 原始查询串，不含 ?。 */
    private String query;
    private Boolean hasBody;
    private String caller;

    // REQ_START / RESP_START
    private Map<String, List<String>> headers;

    // RESP_START / ERROR
    private Integer status;
    private String message;
    private String rewriteFrom;
    private Boolean rewriteLocation;
    private Boolean rewriteBody;

    // WINDOW
    private Long n;

    // MSG / MSG_ACK
    private RelayMessage msg;
    private Boolean ok;
    private String error;

    // AGENT_STATUS
    private Integer stuckFiles;
    private Long oldestStuckSeconds;
    /** 白名单摘要：连接时和白名单变更后上报；老版本 agent 不发，为 null。 */
    private List<RouteSummary> routeSummaries;
    /** 白名单来自哪个文件（agent.yml / routes.yml）。 */
    private String routesSource;

    public static FrameHeader id(String id) {
        return new FrameHeader().setId(id);
    }
}

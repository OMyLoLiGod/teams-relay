package com.relay.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;

import java.time.Instant;

/**
 * 一条 Teams 消息。也是 OneDrive outbox 里每个 .json 文件的内容，Power Automate 按这些字段解析。
 */
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RelayMessage(
        String id,
        String caller,
        String target,
        String title,
        String text,
        String level,
        Instant createdAt) {
}

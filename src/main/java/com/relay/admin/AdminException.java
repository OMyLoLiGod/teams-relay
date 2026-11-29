package com.relay.admin;

import lombok.Getter;

import java.util.List;

/** 管理接口的业务错误：返回 {error, message, details}，message / details 按请求语言输出。 */
@Getter
public class AdminException extends RuntimeException {

    private final int status;
    private final String code;
    private final Text text;
    private final List<Text> details;

    public AdminException(int status, String code, Text message, List<Text> details) {
        super(message.en());
        this.status = status;
        this.code = code;
        this.text = message;
        this.details = details == null ? List.of() : details;
    }

    public static AdminException badRequest(Text message, List<Text> details) {
        return new AdminException(400, "invalid", message, details);
    }

    public static AdminException notFound(Text message) {
        return new AdminException(404, "not_found", message, null);
    }

    public static AdminException conflict(Text message) {
        return new AdminException(409, "conflict", message, null);
    }
}

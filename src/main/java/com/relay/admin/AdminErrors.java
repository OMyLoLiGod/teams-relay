package com.relay.admin;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebInputException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 管理接口统一的错误格式：{error, message, details}，按 Accept-Language 输出英文或中文。 */
@Slf4j
@RestControllerAdvice(basePackages = {"com.relay.server.admin", "com.relay.agent.admin"})
public class AdminErrors {

    @ExceptionHandler(AdminException.class)
    ResponseEntity<Map<String, Object>> admin(AdminException e, ServerWebExchange ex) {
        String lang = Text.lang(ex.getRequest());
        return body(e.getStatus(), e.getCode(), e.getText().in(lang), Text.in(e.getDetails(), lang));
    }

    @ExceptionHandler(ServerWebInputException.class)
    ResponseEntity<Map<String, Object>> input(ServerWebInputException e, ServerWebExchange ex) {
        Text t = Text.of("Malformed request: " + e.getReason(), "请求格式不正确：" + e.getReason());
        return body(400, "invalid", t.in(Text.lang(ex.getRequest())), List.of());
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, Object>> other(Exception e) {
        log.error("admin request failed", e);
        return body(500, "internal", e.toString(), List.of());
    }

    private static ResponseEntity<Map<String, Object>> body(int status, String code, String message, List<String> details) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("error", code);
        b.put("message", message);
        b.put("details", details);
        return ResponseEntity.status(HttpStatusCode.valueOf(status)).body(b);
    }
}

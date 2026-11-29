package com.relay.admin;

/** 管理页面的登录身份。role: admin（可修改）/ viewer（只读）。 */
public record AdminPrincipal(String name, String role) {

    public static final String ATTR = "relay.admin";
    public static final String ADMIN = "admin";
    public static final String VIEWER = "viewer";

    public boolean canWrite() {
        return ADMIN.equals(role);
    }
}

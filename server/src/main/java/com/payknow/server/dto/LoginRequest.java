package com.payknow.server.dto;

/**
 * POST /api/auth/login 请求体（只含账号与密码，不含 role）。
 */
public class LoginRequest {

    private String username = "";
    private String password = "";

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username == null ? "" : username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password == null ? "" : password;
    }
}

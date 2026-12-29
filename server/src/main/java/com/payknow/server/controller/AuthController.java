package com.payknow.server.controller;

import com.payknow.server.dto.ApiError;
import com.payknow.server.dto.LoginRequest;
import com.payknow.server.dto.LoginResponse;
import com.payknow.server.security.DemoUserDirectory;
import com.payknow.server.security.JwtTokenProvider;
import com.payknow.server.security.UserPrincipal;
import com.payknow.server.service.AuditService;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 登录与当前身份接口。
 *
 * <p>登录失败抛 BadCredentialsException，由 GlobalExceptionHandler 统一返回 code=40101；
 * 请求体中的 role 字段完全忽略，角色只由服务端账号目录与 JWT 决定。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final DemoUserDirectory userDirectory;
    private final JwtTokenProvider tokenProvider;
    private final AuditService auditService;

    public AuthController(DemoUserDirectory userDirectory,
                          JwtTokenProvider tokenProvider,
                          AuditService auditService) {
        this.userDirectory = userDirectory;
        this.tokenProvider = tokenProvider;
        this.auditService = auditService;
    }

    @PostMapping("/login")
    public ApiError login(@RequestBody LoginRequest request) {
        UserPrincipal user = userDirectory.authenticate(request.getUsername(), request.getPassword());
        if (user == null) {
            // 只记尝试的用户名，绝不记密码
            auditService.record(null, "SYSTEM", "LOGIN_FAILED",
                    "登录失败，用户名：" + AuditService.redact(request.getUsername()), "401");
            throw new BadCredentialsException("账号或密码错误");
        }
        auditService.record(user, "SYSTEM", "LOGIN", "登录成功", "200");
        LoginResponse response = new LoginResponse();
        response.setAccessToken(tokenProvider.generateToken(user));
        response.setTokenType("Bearer");
        response.setExpiresIn(tokenProvider.getExpireSeconds());
        response.setUsername(user.getUsername());
        response.setRole(user.getRole());
        return ApiError.ok(response);
    }

    /** 当前 Token 身份与可见范围，供前端展示权限边界。 */
    @GetMapping("/me")
    public ApiError me() {
        UserPrincipal user = UserPrincipal.current();
        if (user == null) {
            throw new BadCredentialsException("未登录");
        }
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("username", user.getUsername());
        info.put("role", user.getRole());
        info.put("visible_scopes", user.visibleScopes());
        return ApiError.ok(info);
    }
}

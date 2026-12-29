package com.payknow.server.security;

import com.payknow.server.mapper.AuditLogMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * 已认证但无权限时统一返回 40301 JSON，并追加一条 ACCESS_DENIED 审计日志。
 */
@Component
public class RestAccessDeniedHandler implements AccessDeniedHandler {

    private final AuditLogMapper auditLogMapper;

    public RestAccessDeniedHandler(AuditLogMapper auditLogMapper) {
        this.auditLogMapper = auditLogMapper;
    }

    @Override
    public void handle(HttpServletRequest request,
                       HttpServletResponse response,
                       AccessDeniedException accessDeniedException) throws IOException {
        UserPrincipal user = UserPrincipal.current();
        RestAuthenticationEntryPoint.writeDeniedResponse(response, 40301, "无权限执行该操作");
        RestAuthenticationEntryPoint.audit(auditLogMapper, request,
                user == null ? "anonymous" : user.getUsername(),
                user == null ? "NONE" : user.getRole(),
                "403", "越权访问：" + request.getMethod() + " " + request.getRequestURI());
    }
}

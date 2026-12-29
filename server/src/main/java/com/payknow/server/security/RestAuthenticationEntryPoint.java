package com.payknow.server.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payknow.server.entity.AuditLogEntity;
import com.payknow.server.mapper.AuditLogMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 未认证请求统一返回 40102 JSON，并追加一条 ACCESS_DENIED 审计日志。
 */
@Component
public class RestAuthenticationEntryPoint implements AuthenticationEntryPoint {

    private final ObjectMapper objectMapper;
    private final AuditLogMapper auditLogMapper;

    public RestAuthenticationEntryPoint(ObjectMapper objectMapper, AuditLogMapper auditLogMapper) {
        this.objectMapper = objectMapper;
        this.auditLogMapper = auditLogMapper;
    }

    @Override
    public void commence(HttpServletRequest request,
                         HttpServletResponse response,
                         AuthenticationException authException) throws IOException {
        writeDeniedResponse(response, 40102, "未登录或 Token 缺失/无效/过期");
        audit(auditLogMapper, request, "anonymous", "NONE", "401", "未认证访问：" + request.getRequestURI());
    }

    /** 统一写 401/403 响应体（code/data/message 外壳）。 */
    public static void writeDeniedResponse(HttpServletResponse response,
                                           int code,
                                           String message) throws IOException {
        response.setStatus(code == 40102 ? HttpServletResponse.SC_UNAUTHORIZED : HttpServletResponse.SC_FORBIDDEN);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("data", null);
        response.getWriter().write(new ObjectMapper().writeValueAsString(body));
    }

    /** 追加一条拒绝访问审计；审计写入失败不应掩盖鉴权结果。 */
    public static void audit(AuditLogMapper mapper,
                             HttpServletRequest request,
                             String actor,
                             String role,
                             String httpStatus,
                             String detail) {
        try {
            AuditLogEntity entity = new AuditLogEntity();
            entity.setEventTime(LocalDateTime.now());
            entity.setActor(actor == null ? "anonymous" : actor);
            entity.setRole(role == null ? "NONE" : role);
            entity.setScene("SYSTEM");
            entity.setAction("ACCESS_DENIED");
            entity.setDetail(detail == null ? "" : detail.substring(0, Math.min(detail.length(), 1024)));
            entity.setIp(request == null ? "" : request.getRemoteAddr());
            entity.setResult(httpStatus);
            mapper.insert(entity);
        } catch (Exception ignored) {
            // 审计失败不阻断鉴权链路
        }
    }
}

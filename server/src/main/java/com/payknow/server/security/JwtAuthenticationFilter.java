package com.payknow.server.security;

import com.payknow.server.mapper.AuditLogMapper;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 从 Authorization: Bearer <token> 验签并构造 UserPrincipal 写入 SecurityContext。
 *
 * <p>Token 缺失时放行到匿名链路，由 @PreAuthorize / AuthenticationEntryPoint 统一返 40102；
 * Token 存在但篡改或过期时直接短路返回 40102 并记 ACCESS_DENIED 审计。
 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtTokenProvider tokenProvider;
    private final AuditLogMapper auditLogMapper;

    public JwtAuthenticationFilter(JwtTokenProvider tokenProvider, AuditLogMapper auditLogMapper) {
        this.tokenProvider = tokenProvider;
        this.auditLogMapper = auditLogMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            filterChain.doFilter(request, response);
            return;
        }
        String token = header.substring(BEARER_PREFIX.length()).trim();
        if (token.isEmpty()) {
            filterChain.doFilter(request, response);
            return;
        }
        try {
            UserPrincipal user = tokenProvider.parse(token);
            UsernamePasswordAuthenticationToken authentication =
                    new UsernamePasswordAuthenticationToken(user, null, user.authorities());
            SecurityContextHolder.getContext().setAuthentication(authentication);
            filterChain.doFilter(request, response);
        } catch (JwtException | IllegalArgumentException e) {
            SecurityContextHolder.clearContext();
            RestAuthenticationEntryPoint.writeDeniedResponse(response, 40102, "Token 无效或已过期");
            RestAuthenticationEntryPoint.audit(auditLogMapper, request, "anonymous", "NONE",
                    "401", "JWT 验签失败：" + request.getRequestURI());
        }
    }
}

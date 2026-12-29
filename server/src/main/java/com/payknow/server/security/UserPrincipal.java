package com.payknow.server.security;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Objects;

/**
 * 已认证用户身份，由 JWT 验签后构造并放入 SecurityContextHolder。
 *
 * <p>角色是服务端唯一可信来源：请求体中的 role/createdBy 字段一律忽略；
 * visibleScope 映射三档不可变检索快照（PUBLIC / OPERATIONS / ALL）。
 */
public class UserPrincipal {

    public static final String ROLE_ADMIN = "ADMIN";
    public static final String ROLE_OPERATOR = "OPERATOR";
    public static final String ROLE_READONLY = "READONLY";

    private final String username;
    private final String role;

    public UserPrincipal(String username, String role) {
        this.username = username == null ? "" : username;
        this.role = role == null ? "" : role;
    }

    /** 供 @PreAuthorize 匹配 hasRole('ADMIN') 等（默认前缀 ROLE_）。 */
    public List<GrantedAuthority> authorities() {
        return List.of(new SimpleGrantedAuthority("ROLE_" + role));
    }

    /** 对应 RetrievalIndex 的三份不可变快照之一。 */
    public String visibleScope() {
        return switch (role) {
            case ROLE_ADMIN -> "ALL";
            case ROLE_OPERATOR -> "OPERATIONS";
            default -> "PUBLIC";
        };
    }

    /** 前端展示用的可见范围列表。 */
    public List<String> visibleScopes() {
        return switch (role) {
            case ROLE_ADMIN -> List.of("PUBLIC", "OPERATIONS", "ADMIN_ONLY");
            case ROLE_OPERATOR -> List.of("PUBLIC", "OPERATIONS");
            default -> List.of("PUBLIC");
        };
    }

    public boolean isAdmin() {
        return ROLE_ADMIN.equals(role);
    }

    public boolean isOperator() {
        return ROLE_OPERATOR.equals(role);
    }

    public boolean isReadOnly() {
        return ROLE_READONLY.equals(role);
    }

    public String getUsername() {
        return username;
    }

    public String getRole() {
        return role;
    }

    /** 从当前 SecurityContext 取身份；匿名或未认证时返回 null。 */
    public static UserPrincipal current() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        Object principal = authentication.getPrincipal();
        return principal instanceof UserPrincipal user ? user : null;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof UserPrincipal that)) {
            return false;
        }
        return Objects.equals(username, that.username) && Objects.equals(role, that.role);
    }

    @Override
    public int hashCode() {
        return Objects.hash(username, role);
    }
}

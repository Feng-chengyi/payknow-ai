package com.payknow.server.security;

import com.payknow.server.config.PayKnowProperties;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 演示账号目录：固定账号名 admin / operator / readonly，密码只以 BCrypt 哈希驻留内存。
 *
 * <p>构造时立即执行 fail-fast 校验，若环境变量缺失或 JWT 密钥不足 32 字节，
 * Spring 容器启动直接失败，避免降级为「空密钥也能启动」。
 */
@Component
public class DemoUserDirectory {

    private final Map<String, String> passwordHashes = new LinkedHashMap<>();
    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    public DemoUserDirectory(PayKnowProperties properties) {
        properties.validateSecurityConfig();
        // 统一以小写账号名作为键，与 authenticate() 的归一化口径保持一致
        passwordHashes.put("admin", properties.getAuth().getAdminPasswordBcrypt());
        passwordHashes.put("operator", properties.getAuth().getOperatorPasswordBcrypt());
        passwordHashes.put("readonly", properties.getAuth().getReadonlyPasswordBcrypt());
    }

    /**
     * 校验账号密码。
     *
     * @param username 账号名（不区分大小写归一为小写）
     * @param password 明文密码（仅用于 BCrypt 比对，不落库、不记录日志）
     * @return 认证成功返回 UserPrincipal，失败返回 null
     */
    public UserPrincipal authenticate(String username, String password) {
        if (username == null || password == null) {
            return null;
        }
        String normalized = username.trim().toLowerCase(java.util.Locale.ROOT);
        String hash = passwordHashes.get(normalized);
        if (hash == null || !passwordEncoder.matches(password, hash)) {
            return null;
        }
        return new UserPrincipal(normalized, normalized.toUpperCase(java.util.Locale.ROOT));
    }
}

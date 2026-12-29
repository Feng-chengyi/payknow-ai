package com.payknow.server.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * PayKnow 自定义配置属性，统一映射 application*.yml 中的 payknow.* 前缀。
 *
 * <p>P2 fail-fast：JWT 密钥与三个演示账号的 BCrypt 哈希必须由环境变量注入，
 * 缺少任一项或密钥不足 32 字节时启动立即失败，避免以空密钥签出可用 Token。
 */
@Component
@ConfigurationProperties(prefix = "payknow")
public class PayKnowProperties {

    private Jwt jwt = new Jwt();
    private Auth auth = new Auth();
    private Seed seed = new Seed();

    public Jwt getJwt() {
        return jwt;
    }

    public void setJwt(Jwt jwt) {
        this.jwt = jwt == null ? new Jwt() : jwt;
    }

    public Auth getAuth() {
        return auth;
    }

    public void setAuth(Auth auth) {
        this.auth = auth == null ? new Auth() : auth;
    }

    public Seed getSeed() {
        return seed;
    }

    public void setSeed(Seed seed) {
        this.seed = seed == null ? new Seed() : seed;
    }

    /** 启动时校验所有安全敏感配置，失败时给出明确的环境变量提示。 */
    public void validateSecurityConfig() {
        byte[] secretBytes = jwt.getSecret().getBytes(StandardCharsets.UTF_8);
        if (secretBytes.length < 32) {
            throw new IllegalStateException(
                    "安全配置缺失：PAYKNOW_JWT_SECRET 必须设置且不少于 32 字节（UTF-8），启动已中止");
        }
        requireBcrypt("PAYKNOW_ADMIN_PASSWORD_BCRYPT", auth.getAdminPasswordBcrypt());
        requireBcrypt("PAYKNOW_OPERATOR_PASSWORD_BCRYPT", auth.getOperatorPasswordBcrypt());
        requireBcrypt("PAYKNOW_READONLY_PASSWORD_BCRYPT", auth.getReadonlyPasswordBcrypt());
        if (jwt.getExpireSeconds() <= 0) {
            throw new IllegalStateException("安全配置非法：PAYKNOW_JWT_EXPIRE_SECONDS 必须大于 0");
        }
    }

    private void requireBcrypt(String envName, String hash) {
        if (hash == null || hash.isBlank()
                || !(hash.startsWith("$2a$") || hash.startsWith("$2b$") || hash.startsWith("$2y$"))) {
            throw new IllegalStateException(
                    "安全配置缺失：" + envName + " 必须是 BCrypt 哈希（$2a$/$2b$/$2y$ 开头），启动已中止");
        }
    }

    /** JWT 签名参数。 */
    public static class Jwt {
        private String secret = "";
        private long expireSeconds = 7200;

        public String getSecret() {
            return secret;
        }

        public void setSecret(String secret) {
            this.secret = secret == null ? "" : secret;
        }

        public long getExpireSeconds() {
            return expireSeconds;
        }

        public void setExpireSeconds(long expireSeconds) {
            this.expireSeconds = expireSeconds;
        }
    }

    /** 演示账号密码哈希（仅存 BCrypt，不存明文）。 */
    public static class Auth {
        private String adminPasswordBcrypt = "";
        private String operatorPasswordBcrypt = "";
        private String readonlyPasswordBcrypt = "";

        public String getAdminPasswordBcrypt() {
            return adminPasswordBcrypt;
        }

        public void setAdminPasswordBcrypt(String adminPasswordBcrypt) {
            this.adminPasswordBcrypt = adminPasswordBcrypt == null ? "" : adminPasswordBcrypt;
        }

        public String getOperatorPasswordBcrypt() {
            return operatorPasswordBcrypt;
        }

        public void setOperatorPasswordBcrypt(String operatorPasswordBcrypt) {
            this.operatorPasswordBcrypt = operatorPasswordBcrypt == null ? "" : operatorPasswordBcrypt;
        }

        public String getReadonlyPasswordBcrypt() {
            return readonlyPasswordBcrypt;
        }

        public void setReadonlyPasswordBcrypt(String readonlyPasswordBcrypt) {
            this.readonlyPasswordBcrypt = readonlyPasswordBcrypt == null ? "" : readonlyPasswordBcrypt;
        }
    }

    /** 示例数据种子配置。 */
    public static class Seed {
        private boolean enabled = true;
        private String scene = "payment";
        private String createdBy = "system-seed";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getScene() {
            return scene;
        }

        public void setScene(String scene) {
            this.scene = scene == null ? "payment" : scene;
        }

        public String getCreatedBy() {
            return createdBy;
        }

        public void setCreatedBy(String createdBy) {
            this.createdBy = createdBy == null ? "system-seed" : createdBy;
        }
    }
}

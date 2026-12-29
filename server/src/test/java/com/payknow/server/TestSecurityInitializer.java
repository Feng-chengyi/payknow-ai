package com.payknow.server;

import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

/**
 * 测试环境安全属性注入器：运行时随机生成 JWT 密钥与三账号密码的 BCrypt 哈希，
 * 通过 META-INF/spring.factories 自动应用于所有 @SpringBootTest 上下文。
 *
 * <p>仓库中不出现任何明文密码或密钥字面量；密码通过静态方法暴露给测试用于登录断言。
 */
public class TestSecurityInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder();

    private static final String ADMIN_PASSWORD = randomPassword();
    private static final String OPERATOR_PASSWORD = randomPassword();
    private static final String READONLY_PASSWORD = randomPassword();

    @Override
    public void initialize(ConfigurableApplicationContext applicationContext) {
        TestPropertyValues.of(
                "payknow.jwt.secret=" + randomSecret(),
                "payknow.jwt.expire-seconds=7200",
                "payknow.auth.admin-password-bcrypt=" + ENCODER.encode(ADMIN_PASSWORD),
                "payknow.auth.operator-password-bcrypt=" + ENCODER.encode(OPERATOR_PASSWORD),
                "payknow.auth.readonly-password-bcrypt=" + ENCODER.encode(READONLY_PASSWORD)
        ).applyTo(applicationContext.getEnvironment());
    }

    public static String adminPassword() {
        return ADMIN_PASSWORD;
    }

    public static String operatorPassword() {
        return OPERATOR_PASSWORD;
    }

    public static String readonlyPassword() {
        return READONLY_PASSWORD;
    }

    private static String randomSecret() {
        byte[] bytes = new byte[48];
        RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static String randomPassword() {
        return "T!" + UUID.randomUUID().toString().replace("-", "") + "9a";
    }
}

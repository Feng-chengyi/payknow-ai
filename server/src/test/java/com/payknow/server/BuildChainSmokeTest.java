package com.payknow.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 构建链冒烟测试：只验证 JDK 25 + Spring Boot 3.4.3 + Maven 依赖能正常编译与执行测试。
 *
 * <p>在铺开其余 P0 文件之前先跑通本测试，确保环境问题被第一时间发现。
 */
class BuildChainSmokeTest {

    @Test
    void buildChainIsReady() {
        assertTrue(true, "构建链冒烟测试应通过");
    }
}

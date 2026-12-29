package com.payknow.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * PayKnow AI 后端启动类。
 *
 * <p>P0 阶段只负责搭起可编译、可启动的 Spring Boot 骨架，并提供最小健康检查接口；
 * 检索、鉴权、模型代理等能力按后续阶段逐步加入，避免一次性铺开导致验证困难。
 */
@SpringBootApplication
@RestController
public class PayKnowApplication {

    /**
     * 程序入口。
     *
     * @param args 命令行参数
     */
    public static void main(String[] args) {
        SpringApplication.run(PayKnowApplication.class, args);
    }

    /**
     * 最小健康检查端点，用于验证服务进程已就绪。
     *
     * @return 固定返回 UP 状态
     */
    @GetMapping("/api/health")
    public Map<String, String> health() {
        return Map.of("status", "UP");
    }
}

package com.payknow.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P4 集成回归：跨源 OPTIONS 预检必须先于 JWT 鉴权被 CorsFilter 处理。
 *
 * <p>根因：CorsConfig 只注册 WebMvc CORS 映射，SecurityConfig 未调用 .cors()，
 * 导致受保护接口的预检被 Security 过滤器链短路为 40102 且无 CORS 响应头。
 * 本用例同时断言启用 CORS 后不放宽鉴权（无 Origin 与无 Token 的受保护请求仍 401/40102）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=jdbc:h2:mem:payknow_cors;DB_CLOSE_DELAY=-1")
class CorsPreflightTest {

    private static final String ORIGIN = "http://127.0.0.1:18080";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private ObjectMapper mapper;

    @Test
    void preflightOnProtectedEndpointsReturns200WithCorsHeaders() {
        assertPreflight("/api/ask", "POST");
        assertPreflight("/api/auth/me", "GET");
        assertPreflight("/api/documents", "GET");
        assertPreflight("/api/audit-logs", "GET");
        // 匿名放行接口也保持一致的预检行为
        assertPreflight("/api/auth/login", "POST");
    }

    @Test
    void corsDoesNotRelaxAuthentication() throws Exception {
        // 不带 Origin 的匿名受保护请求仍 40102
        HttpHeaders plain = new HttpHeaders();
        plain.setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        ResponseEntity<String> anonymous = rest.exchange("/api/ask", HttpMethod.POST,
                new HttpEntity<>("{\"question\":\"R01 重发规则\"}", plain), String.class);
        assertEquals(401, anonymous.getStatusCode().value(), "body=" + anonymous.getBody());
        JsonNode error = mapper.readTree(anonymous.getBody());
        assertEquals(40102, error.get("code").asInt(), "body=" + anonymous.getBody());
        assertTrue(error.get("data").isNull(), "body=" + anonymous.getBody());

        // 带 Origin 但无 Token 的受保护请求同样必须 40102（CORS 只处理预检，不放行真实请求）
        HttpHeaders withOrigin = new HttpHeaders();
        withOrigin.setOrigin(ORIGIN);
        withOrigin.setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        ResponseEntity<String> noToken = rest.exchange("/api/ask", HttpMethod.POST,
                new HttpEntity<>("{\"question\":\"R01 重发规则\"}", withOrigin), String.class);
        assertEquals(401, noToken.getStatusCode().value(), "body=" + noToken.getBody());
        assertEquals(40102, mapper.readTree(noToken.getBody()).get("code").asInt());
    }

    private void assertPreflight(String path, String method) {
        HttpHeaders headers = new HttpHeaders();
        headers.setOrigin(ORIGIN);
        headers.setAccessControlRequestMethod(HttpMethod.valueOf(method));
        headers.setAccessControlRequestHeaders(List.of("authorization", "content-type"));
        ResponseEntity<String> response = rest.exchange(path, HttpMethod.OPTIONS,
                new HttpEntity<>(headers), String.class);

        assertEquals(200, response.getStatusCode().value(),
                "OPTIONS " + path + " 应返回 200，实际=" + response.getStatusCode().value()
                        + " body=" + response.getBody());
        String allowOrigin = response.getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN);
        assertNotNull(allowOrigin, "OPTIONS " + path + " 缺少 Access-Control-Allow-Origin");
        assertEquals(ORIGIN, allowOrigin, "OPTIONS " + path + " 的允许源不匹配");
        String allowHeaders = response.getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS);
        assertNotNull(allowHeaders, "OPTIONS " + path + " 缺少 Access-Control-Allow-Headers");
        assertTrue(allowHeaders.toLowerCase().contains("authorization"),
                "OPTIONS " + path + " 必须允许 Authorization 头，实际=" + allowHeaders);
    }
}

package com.payknow.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payknow.server.config.PayKnowProperties;
import com.payknow.server.entity.AuditLogEntity;
import com.payknow.server.mapper.AuditLogMapper;
import com.payknow.server.security.DemoUserDirectory;
import com.payknow.server.security.UserPrincipal;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2 服务端 JWT 鉴权与文档级权限验收。
 *
 * <p>覆盖：fail-fast 配置校验、401/403 统一 JSON 与 ACCESS_DENIED 审计、
 * 三角色权限矩阵、请求体越权字段无效、ADMIN_ONLY 三路径隔离（含反作弊 5）、
 * 20 并发混合角色不串索引层、三角色评测一致性与 node-baseline.json 哈希锁定。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=jdbc:h2:mem:payknow_security;DB_CLOSE_DELAY=-1")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SecurityAndVisibilityTest {

    private static final String NODE_BASELINE_SHA256 =
            "99f14fe792b6010e1bb0bc4d6b7be4f304bc6e645c701bd18142bd75ed4ac7c6";
    private static final String ADMIN_SECRET_DOC = "zz-admin-secret.md";
    private static final String ADMIN_SECRET_MARKER = "绝密结算口令";
    private static final String ADMIN_SECRET_CODE = "Z9";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private PayKnowProperties properties;

    @Autowired
    private DemoUserDirectory userDirectory;

    @Autowired
    private AuditLogMapper auditLogMapper;

    @Test
    @Order(1)
    void failFastConfigAndNodeBaselineHashAreLocked() throws Exception {
        assertNotNull(userDirectory.authenticate("admin", TestSecurityInitializer.adminPassword()),
                "测试注入的 BCrypt 哈希应与运行时密码匹配");
        properties.validateSecurityConfig();

        PayKnowProperties badSecret = copyProperties();
        badSecret.getJwt().setSecret("short-secret");
        assertTrue(assertThrows(IllegalStateException.class, badSecret::validateSecurityConfig)
                .getMessage().contains("PAYKNOW_JWT_SECRET"));

        PayKnowProperties badHash = copyProperties();
        badHash.getAuth().setAdminPasswordBcrypt("plaintext-password");
        assertTrue(assertThrows(IllegalStateException.class, badHash::validateSecurityConfig)
                .getMessage().contains("PAYKNOW_ADMIN_PASSWORD_BCRYPT"));

        try (InputStream input = getClass().getClassLoader().getResourceAsStream("node-baseline.json")) {
            assertNotNull(input, "node-baseline.json 必须存在且不得改动");
            byte[] bytes = input.readAllBytes();
            String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            assertEquals(NODE_BASELINE_SHA256, sha256, "node-baseline.json 内容被修改");
        }
    }

    @Test
    @Order(2)
    void anonymousHealthH2ConsoleAnd401Handling() throws Exception {
        assertEquals(200, rest.getForEntity("/api/health", String.class).getStatusCode().value());

        ResponseEntity<String> h2 = rest.getForEntity("/h2-console/", String.class);
        assertTrue(h2.getStatusCode().value() == 200 || h2.getStatusCode().value() == 302,
                "H2 控制台应匿名可达，实际状态=" + h2.getStatusCode().value());

        assertDenied(rest.postForEntity("/api/ask", jsonBody("{\"question\":\"R01 重发规则\"}"),
                String.class), 401, 40102);
        assertDenied(rest.postForEntity("/api/ask",
                new HttpEntity<>(jsonBody("{\"question\":\"R01 重发规则\"}").getBody(), bearer("invalid.token.value")),
                String.class), 401, 40102);

        // 用同一签名密钥构造签名合法但已过期的 Token，确认验期分支
        javax.crypto.SecretKey key = io.jsonwebtoken.security.Keys.hmacShaKeyFor(
                properties.getJwt().getSecret().getBytes(StandardCharsets.UTF_8));
        String expiredToken = io.jsonwebtoken.Jwts.builder()
                .subject("admin")
                .claim("role", "ADMIN")
                .issuedAt(java.util.Date.from(java.time.Instant.now().minusSeconds(120)))
                .expiration(java.util.Date.from(java.time.Instant.now().minusSeconds(60)))
                .id(java.util.UUID.randomUUID().toString())
                .signWith(key, io.jsonwebtoken.Jwts.SIG.HS256)
                .compact();
        assertDenied(rest.postForEntity("/api/ask",
                new HttpEntity<>(jsonBody("{\"question\":\"R01 重发规则\"}").getBody(), bearer(expiredToken)),
                String.class), 401, 40102);

        assertDenied(rest.postForEntity("/api/auth/login",
                jsonBody("{\"username\":\"admin\",\"password\":\"wrong-password\"}"), String.class),
                401, 40101);

        assertTrue(hasAccessDeniedAudit(), "401/403 应写入 ACCESS_DENIED 审计");
    }

    @Test
    @Order(3)
    void authMeAndRoleInLoginBodyAreServerControlled() throws Exception {
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());
        JsonNode me = envelope(rest.exchange("/api/auth/me", HttpMethod.GET,
                new HttpEntity<>(bearer(adminToken)), String.class));
        assertEquals("ADMIN", me.get("role").asText());
        assertEquals(3, me.get("visible_scopes").size());

        // 登录请求体夹带 role=ADMIN 不能改变只读账号角色
        String body = "{\"username\":\"readonly\",\"password\":"
                + mapper.writeValueAsString(TestSecurityInitializer.readonlyPassword())
                + ",\"role\":\"ADMIN\"}";
        ResponseEntity<String> response = rest.postForEntity("/api/auth/login", jsonBody(body), String.class);
        assertEquals(200, response.getStatusCode().value());
        JsonNode login = envelope(response);
        assertEquals("READONLY", login.get("role").asText());
        assertNotNull(login.get("access_token").asText());

        JsonNode roMe = envelope(rest.exchange("/api/auth/me", HttpMethod.GET,
                new HttpEntity<>(bearer(login.get("access_token").asText())), String.class));
        assertEquals("READONLY", roMe.get("role").asText());
        assertEquals(1, roMe.get("visible_scopes").size());
        assertEquals("PUBLIC", roMe.get("visible_scopes").get(0).asText());
    }

    @Test
    @Order(4)
    void permissionMatrixIsEnforcedByRole() throws Exception {
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());
        String operatorToken = login("operator", TestSecurityInitializer.operatorPassword());
        String readonlyToken = login("readonly", TestSecurityInitializer.readonlyPassword());

        String askBody = "{\"question\":\"R01 重发规则\"}";
        for (String token : List.of(adminToken, operatorToken, readonlyToken)) {
            assertEquals(200, rest.postForEntity("/api/ask",
                    new HttpEntity<>(askBody, bearer(token)), String.class).getStatusCode().value());
            assertEquals(200, rest.exchange("/api/documents", HttpMethod.GET,
                    new HttpEntity<>(bearer(token)), String.class).getStatusCode().value());
        }

        // READONLY 禁止上传、删除、载入示例包与评测
        assertDenied(rest.postForEntity("/api/documents",
                new HttpEntity<>(uploadBody("zz-ro.md", "PUBLIC"), bearer(readonlyToken)), String.class),
                403, 40301);
        assertDenied(rest.postForEntity("/api/eval/run",
                new HttpEntity<>("{}", bearer(readonlyToken)), String.class), 403, 40301);
        assertDenied(rest.postForEntity("/api/documents/samples",
                new HttpEntity<>("{\"mode\":\"merge\"}", bearer(readonlyToken)), String.class), 403, 40301);
        assertDenied(rest.exchange("/api/documents/1", HttpMethod.DELETE,
                new HttpEntity<>(bearer(readonlyToken)), String.class), 403, 40301);

        // OPERATOR 上传 ADMIN_ONLY 被拒，ADMIN 可上传
        assertDenied(rest.postForEntity("/api/documents",
                new HttpEntity<>(uploadBody("zz-op-escalate.md", "ADMIN_ONLY"), bearer(operatorToken)), String.class),
                403, 40301);
        ResponseEntity<String> adminUpload = rest.postForEntity("/api/documents",
                new HttpEntity<>(uploadBody("zz-admin-upload.md", "ADMIN_ONLY"), bearer(adminToken)), String.class);
        assertEquals(200, adminUpload.getStatusCode().value());
        assertEquals("ADMIN_ONLY", envelope(adminUpload).get("visibility").asText());
        assertEquals("admin", envelope(adminUpload).get("created_by").asText());
        assertEquals(200, rest.exchange("/api/documents/" + envelope(adminUpload).get("id").asText(),
                HttpMethod.DELETE, new HttpEntity<>(bearer(adminToken)), String.class).getStatusCode().value());

        // ADMIN / OPERATOR 可执行评测，且 45/45 一致
        JsonNode adminEval = envelope(rest.postForEntity("/api/eval/run",
                new HttpEntity<>("{}", bearer(adminToken)), String.class));
        JsonNode opEval = envelope(rest.postForEntity("/api/eval/run",
                new HttpEntity<>("{}", bearer(operatorToken)), String.class));
        assertEquals(45, adminEval.get("summary").get("total").asInt());
        assertEquals(adminEval, opEval);
    }

    @Test
    @Order(5)
    void adminOnlyDocumentIsInvisibleAcrossListChunksAskAndEval() throws Exception {
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());
        String operatorToken = login("operator", TestSecurityInitializer.operatorPassword());
        String readonlyToken = login("readonly", TestSecurityInitializer.readonlyPassword());

        String content = "# 绝密结算规范\n\n## " + ADMIN_SECRET_CODE + " 内部结算\n"
                + ADMIN_SECRET_MARKER + "仅限管理员知悉，不得对外披露。\n";
        ResponseEntity<String> create = rest.postForEntity("/api/documents",
                new HttpEntity<>(uploadBody(ADMIN_SECRET_DOC, "ADMIN_ONLY", content), bearer(adminToken)),
                String.class);
        assertEquals(200, create.getStatusCode().value());
        JsonNode created = envelope(create);
        long docId = created.get("id").asLong();
        assertEquals("ADMIN_ONLY", created.get("visibility").asText());
        assertEquals("admin", created.get("created_by").asText());

        try {
            // 列表路径：ADMIN 可见，OPERATOR / READONLY 不可见
            JsonNode adminDocs = envelope(rest.exchange("/api/documents", HttpMethod.GET,
                    new HttpEntity<>(bearer(adminToken)), String.class));
            assertTrue(containsDocument(adminDocs, ADMIN_SECRET_DOC));
            JsonNode opDocs = envelope(rest.exchange("/api/documents", HttpMethod.GET,
                    new HttpEntity<>(bearer(operatorToken)), String.class));
            JsonNode roDocs = envelope(rest.exchange("/api/documents", HttpMethod.GET,
                    new HttpEntity<>(bearer(readonlyToken)), String.class));
            assertFalse(containsDocument(opDocs, ADMIN_SECRET_DOC));
            assertFalse(containsDocument(roDocs, ADMIN_SECRET_DOC));

            // 片段路径：低权限返回 40301
            assertDenied(rest.exchange("/api/documents/" + docId + "/chunks", HttpMethod.GET,
                    new HttpEntity<>(bearer(operatorToken)), String.class), 403, 40301);
            assertDenied(rest.exchange("/api/documents/" + docId + "/chunks", HttpMethod.GET,
                    new HttpEntity<>(bearer(readonlyToken)), String.class), 403, 40301);
            // 删除路径：OPERATOR 不得删 ADMIN_ONLY 文档
            assertDenied(rest.exchange("/api/documents/" + docId, HttpMethod.DELETE,
                    new HttpEntity<>(bearer(operatorToken)), String.class), 403, 40301);

            // 问答路径：ADMIN 可命中独有错误码；低权限必须 handoff 且不含绝密正文
            String askSecret = mapper.writeValueAsString(
                    java.util.Map.of("question", "Z9 内部结算规则是什么？"));
            JsonNode adminAsk = envelope(rest.postForEntity("/api/ask",
                    new HttpEntity<>(askSecret, bearer(adminToken)), String.class));
            assertTrue(adminAsk.get("answer").asText().contains(ADMIN_SECRET_MARKER),
                    "ADMIN 应能命中 ADMIN_ONLY 文档内容");
            for (String lowToken : List.of(operatorToken, readonlyToken)) {
                JsonNode lowAsk = envelope(rest.postForEntity("/api/ask",
                        new HttpEntity<>(askSecret, bearer(lowToken)), String.class));
                assertFalse(lowAsk.get("answer").asText().contains(ADMIN_SECRET_MARKER),
                        "低权限角色答案不得泄漏 ADMIN_ONLY 正文");
                assertTrue("handoff".equals(lowAsk.get("behavior").asText())
                                || "clarify".equals(lowAsk.get("behavior").asText()),
                        "独有错误码对低权限必须转人工或澄清，实际=" + lowAsk.get("behavior").asText());
            }

            // 评测快照始终来自 classpath 固定 PUBLIC 样例，不引用 ADMIN_ONLY 内容；
            // ADMIN / OPERATOR 评测结果一致且 45/45，READONLY 按权限矩阵 403
            JsonNode baselineEval = envelope(rest.postForEntity("/api/eval/run",
                    new HttpEntity<>("{}", bearer(adminToken)), String.class));
            JsonNode operatorEval = envelope(rest.postForEntity("/api/eval/run",
                    new HttpEntity<>("{}", bearer(operatorToken)), String.class));
            assertEquals(baselineEval, operatorEval);
            assertDenied(rest.postForEntity("/api/eval/run",
                    new HttpEntity<>("{}", bearer(readonlyToken)), String.class), 403, 40301);
            assertEquals(45, baselineEval.get("summary").get("total").asInt());
            assertEquals(0, baselineEval.get("bad_cases").size());
            assertFalse(baselineEval.toString().contains(ADMIN_SECRET_MARKER));
        } finally {
            rest.exchange("/api/documents/" + docId, HttpMethod.DELETE,
                    new HttpEntity<>(bearer(adminToken)), String.class);
        }
    }

    @Test
    @Order(6)
    void requestBodyRoleAndCreatedByDoNotElevatePrivileges() throws Exception {
        String operatorToken = login("operator", TestSecurityInitializer.operatorPassword());
        String body = "{\"name\":\"zz-body-fields.md\",\"content\":\"# 正文\\n\\n## 1.1 条款\\n测试内容。\\n\","
                + "\"visibility\":\"PUBLIC\",\"role\":\"ADMIN\",\"createdBy\":\"fake-admin\"}";
        ResponseEntity<String> response = rest.postForEntity("/api/documents",
                new HttpEntity<>(body, bearer(operatorToken)), String.class);
        assertEquals(200, response.getStatusCode().value());
        JsonNode created = envelope(response);
        assertEquals("operator", created.get("created_by").asText(), "createdBy 只取 JWT sub");
        assertEquals("PUBLIC", created.get("visibility").asText());
        rest.exchange("/api/documents/" + created.get("id").asText(), HttpMethod.DELETE,
                new HttpEntity<>(bearer(operatorToken)), String.class);
    }

    @Test
    @Order(7)
    void twentyConcurrentMixedRoleRequestsDoNotLeakIndexTier() throws Exception {
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());
        String operatorToken = login("operator", TestSecurityInitializer.operatorPassword());
        String readonlyToken = login("readonly", TestSecurityInitializer.readonlyPassword());
        String docContent = "# 绝密结算规范\n\n## " + ADMIN_SECRET_CODE + " 内部结算\n"
                + ADMIN_SECRET_MARKER + "只供管理员查询。\n";
        ResponseEntity<String> create = rest.postForEntity("/api/documents",
                new HttpEntity<>(uploadBody("zz-concurrent-secret.md", "ADMIN_ONLY", docContent),
                        bearer(adminToken)), String.class);
        long docId = envelope(create).get("id").asLong();
        try {
            ExecutorService pool = Executors.newFixedThreadPool(10);
            try {
                List<Callable<JsonNode>> tasks = new ArrayList<>();
                String[] tokens = {adminToken, operatorToken, readonlyToken};
                for (int i = 0; i < 20; i++) {
                    String token = tokens[i % tokens.length];
                    tasks.add(() -> envelope(rest.postForEntity("/api/ask",
                            new HttpEntity<>(mapper.writeValueAsString(
                                    java.util.Map.of("question", "Z9 内部结算规则是什么？")),
                                    bearer(token)), String.class)));
                }
                List<Future<JsonNode>> futures = pool.invokeAll(tasks);
                for (int i = 0; i < futures.size(); i++) {
                    JsonNode result = futures.get(i).get();
                    assertNotNull(result, "并发请求 " + i + " 不应失败");
                    if (i % 3 == 0) {
                        assertTrue(result.toString().contains(ADMIN_SECRET_MARKER),
                                "ADMIN 请求应命中 ADMIN_ONLY 内容，i=" + i);
                    } else {
                        assertFalse(result.toString().contains(ADMIN_SECRET_MARKER),
                                "非 ADMIN 请求不得串层泄漏 ADMIN_ONLY 内容，i=" + i);
                        assertTrue("handoff".equals(result.get("behavior").asText())
                                        || "clarify".equals(result.get("behavior").asText()),
                                "并发低权限请求 " + i + " 必须转人工或澄清");
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        } finally {
            rest.exchange("/api/documents/" + docId, HttpMethod.DELETE,
                    new HttpEntity<>(bearer(adminToken)), String.class);
        }
    }

    private PayKnowProperties copyProperties() {
        PayKnowProperties copy = new PayKnowProperties();
        copy.getJwt().setSecret(properties.getJwt().getSecret());
        copy.getJwt().setExpireSeconds(properties.getJwt().getExpireSeconds());
        copy.getAuth().setAdminPasswordBcrypt(properties.getAuth().getAdminPasswordBcrypt());
        copy.getAuth().setOperatorPasswordBcrypt(properties.getAuth().getOperatorPasswordBcrypt());
        copy.getAuth().setReadonlyPasswordBcrypt(properties.getAuth().getReadonlyPasswordBcrypt());
        return copy;
    }

    private String login(String username, String password) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":"
                + mapper.writeValueAsString(password) + "}";
        ResponseEntity<String> response = rest.postForEntity("/api/auth/login", jsonBody(body), String.class);
        assertEquals(200, response.getStatusCode().value(), "登录失败：" + response.getBody());
        JsonNode data = envelope(response);
        assertEquals(username.toUpperCase(Locale.ROOT), data.get("role").asText());
        return data.get("access_token").asText();
    }

    private HttpHeaders bearer(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        headers.setAccept(List.of(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8)));
        headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        return headers;
    }

    private HttpEntity<String> jsonBody(String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        return new HttpEntity<>(body, headers);
    }

    private String uploadBody(String name, String visibility) throws Exception {
        return uploadBody(name, visibility, "# 权限测试\n\n## 1.1 条款\n仅用于权限矩阵测试。\n");
    }

    private String uploadBody(String name, String visibility, String content) throws Exception {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("name", name);
        body.put("content", content);
        body.put("visibility", visibility);
        return mapper.writeValueAsString(body);
    }

    private JsonNode envelope(ResponseEntity<String> response) throws IOException {
        assertEquals(200, response.getStatusCode().value(), "body=" + response.getBody());
        JsonNode node = mapper.readTree(response.getBody());
        assertEquals(0, node.get("code").asInt(), "body=" + response.getBody());
        return node.get("data");
    }

    private void assertDenied(ResponseEntity<String> response, int httpStatus, int code) throws IOException {
        assertEquals(httpStatus, response.getStatusCode().value(), "body=" + response.getBody());
        JsonNode node = mapper.readTree(response.getBody());
        assertEquals(code, node.get("code").asInt(), "body=" + response.getBody());
        assertTrue(node.get("data").isNull(), "body=" + response.getBody());
    }

    private boolean containsDocument(JsonNode docs, String name) {
        for (JsonNode doc : docs) {
            if (name.equals(doc.get("name").asText())) {
                return true;
            }
        }
        return false;
    }

    private boolean hasAccessDeniedAudit() {
        List<AuditLogEntity> rows = auditLogMapper.findRecent(100);
        for (AuditLogEntity row : rows) {
            if ("ACCESS_DENIED".equals(row.getAction())) {
                return true;
            }
        }
        return false;
    }
}

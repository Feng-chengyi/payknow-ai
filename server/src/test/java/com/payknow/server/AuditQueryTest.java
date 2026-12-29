package com.payknow.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payknow.server.config.PayKnowProperties;
import com.payknow.server.entity.AuditLogEntity;
import com.payknow.server.mapper.AuditLogMapper;
import com.payknow.server.mapper.QaRecordMapper;
import com.payknow.server.security.UserPrincipal;
import com.payknow.server.service.AuditService;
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
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P4 审计日志查询与埋点验收（独立 H2 内存库，避免与其他 SpringBootTest 上下文互相污染）。
 *
 * <p>覆盖：READONLY 40301 + ACCESS_DENIED、ADMIN 全量 / OPERATOR 仅自己、
 * 分页与条件过滤、QUERY_AUDIT 落表、detail 脱敏与长度截断、
 * 全量操作埋点、评测 /api/eval/run 对 qa_records 与 audit_logs 零写入。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=jdbc:h2:mem:payknow_audit;DB_CLOSE_DELAY=-1")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AuditQueryTest {

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private AuditLogMapper auditLogMapper;

    @Autowired
    private QaRecordMapper qaRecordMapper;

    @Autowired
    private AuditService auditService;

    @Autowired
    private PayKnowProperties properties;

    @Test
    @Order(1)
    void readonlyIsForbiddenAndWritesAccessDeniedAudit() throws Exception {
        String readonlyToken = login("readonly", TestSecurityInitializer.readonlyPassword());
        ResponseEntity<String> response = rest.exchange("/api/audit-logs", HttpMethod.GET,
                new HttpEntity<>(bearer(readonlyToken)), String.class);
        assertEquals(403, response.getStatusCode().value(), "body=" + response.getBody());
        JsonNode error = mapper.readTree(response.getBody());
        assertEquals(40301, error.get("code").asInt(), "body=" + response.getBody());
        assertTrue(error.get("data").isNull(), "body=" + response.getBody());

        List<AuditLogEntity> denied = allRows().stream()
                .filter(r -> "ACCESS_DENIED".equals(r.getAction()) && "READONLY".equals(r.getRole()))
                .toList();
        assertFalse(denied.isEmpty(), "READONLY 越权查询必须写 ACCESS_DENIED 审计");
        assertTrue(denied.get(denied.size() - 1).getDetail().contains("/api/audit-logs"));
        assertEquals("readonly", denied.get(denied.size() - 1).getActor());
    }

    @Test
    @Order(2)
    void adminSeesAllAndOperatorSeesOnlyOwnEvenWithActorParam() throws Exception {
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());
        String operatorToken = login("operator", TestSecurityInitializer.operatorPassword());

        upload(adminToken, "audit-admin.md", "PUBLIC");
        upload(operatorToken, "audit-operator.md", "OPERATIONS");
        ask(adminToken, "退票原因代码 R01 是什么意思？应该怎么处置？");
        ask(operatorToken, "通知发送失败最多可以重发几次？");

        JsonNode adminPage = envelope(rest.exchange("/api/audit-logs?size=100", HttpMethod.GET,
                new HttpEntity<>(bearer(adminToken)), String.class));
        JsonNode operatorPage = envelope(rest.exchange("/api/audit-logs?size=100&actor=admin",
                HttpMethod.GET, new HttpEntity<>(bearer(operatorToken)), String.class));

        Set<String> adminActors = new HashSet<>();
        for (JsonNode item : adminPage.get("items")) {
            adminActors.add(item.get("actor").asText());
        }
        assertTrue(adminActors.contains("admin"), "ADMIN 应看到自己的审计");
        assertTrue(adminActors.contains("operator"), "ADMIN 应看到 OPERATOR 的审计");
        assertTrue(adminActors.contains("readonly"), "ADMIN 应看到 READONLY 的拒绝审计");

        long operatorRowsInAdminView = 0;
        for (JsonNode item : adminPage.get("items")) {
            if ("operator".equals(item.get("actor").asText())) {
                operatorRowsInAdminView++;
            }
        }
        assertEquals(operatorRowsInAdminView, operatorPage.get("total").asInt(),
                "OPERATOR 即使传 actor=admin 也只应看到自己的审计");
        for (JsonNode item : operatorPage.get("items")) {
            assertEquals("operator", item.get("actor").asText(),
                    "OPERATOR 视图中出现他人审计");
            assertTrue(item.has("event_time") && item.has("role") && item.has("scene")
                    && item.has("action") && item.has("detail") && item.has("ip") && item.has("result"),
                    "审计条目必须包含全部契约字段");
        }
    }

    @Test
    @Order(3)
    void paginationAndConditionFiltersAreExact() throws Exception {
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());
        for (int i = 0; i < 5; i++) {
            ask(adminToken, "退票原因代码 R01 是什么意思？应该怎么处置？");
        }

        JsonNode page1 = envelope(rest.exchange("/api/audit-logs?action=ASK&page=1&size=2",
                HttpMethod.GET, new HttpEntity<>(bearer(adminToken)), String.class));
        JsonNode page2 = envelope(rest.exchange("/api/audit-logs?action=ASK&page=2&size=2",
                HttpMethod.GET, new HttpEntity<>(bearer(adminToken)), String.class));
        assertEquals(1, page1.get("page").asInt());
        assertEquals(2, page1.get("size").asInt());
        assertEquals(2, page1.get("items").size());
        assertEquals(2, page2.get("items").size());
        assertTrue(page1.get("total").asInt() >= 5);
        assertTrue(page1.get("items").get(0).get("id").asLong()
                > page1.get("items").get(1).get("id").asLong(), "默认按 id 降序");
        assertTrue(page1.get("items").get(1).get("id").asLong()
                > page2.get("items").get(0).get("id").asLong(), "第二页应接在第一页之后");
        for (JsonNode item : page1.get("items")) {
            assertEquals("ASK", item.get("action").asText());
        }

        JsonNode byActor = envelope(rest.exchange("/api/audit-logs?action=UPLOAD_DOCUMENT&actor=admin",
                HttpMethod.GET, new HttpEntity<>(bearer(adminToken)), String.class));
        assertTrue(byActor.get("total").asInt() >= 1);
        for (JsonNode item : byActor.get("items")) {
            assertEquals("UPLOAD_DOCUMENT", item.get("action").asText());
            assertEquals("admin", item.get("actor").asText());
        }

        String today = LocalDate.now().toString();
        JsonNode todayRows = envelope(rest.exchange("/api/audit-logs?from=" + today + "&to=" + today
                + "&action=ASK", HttpMethod.GET, new HttpEntity<>(bearer(adminToken)), String.class));
        assertEquals(page1.get("total").asInt(), todayRows.get("total").asInt(),
                "from/to 按当天应覆盖全部当日 ASK 审计");

        JsonNode futureRows = envelope(rest.exchange("/api/audit-logs?from=2099-01-01",
                HttpMethod.GET, new HttpEntity<>(bearer(adminToken)), String.class));
        assertEquals(0, futureRows.get("total").asInt());
        assertEquals(0, futureRows.get("items").size());

        JsonNode clamped = envelope(rest.exchange("/api/audit-logs?page=0&size=999",
                HttpMethod.GET, new HttpEntity<>(bearer(adminToken)), String.class));
        assertEquals(1, clamped.get("page").asInt());
        assertEquals(100, clamped.get("size").asInt(), "size 必须有上限防大页");
    }

    @Test
    @Order(4)
    void queryAuditIsPersistedAndSecretsAreRedactedAndBounded() throws Exception {
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());
        int before = countByAction("QUERY_AUDIT");
        envelope(rest.exchange("/api/audit-logs?size=1", HttpMethod.GET,
                new HttpEntity<>(bearer(adminToken)), String.class));
        assertEquals(before + 1, countByAction("QUERY_AUDIT"),
                "每次查询自身须追加一条 QUERY_AUDIT（append-only）");

        String secretPayload = "model=demo apiKey=sk-SUPERSECRET1234567890 password=plain-secret"
                + " Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJhZG1pbiJ9.signaturepart12345\n注入"
                + "x".repeat(2000);
        auditService.record(new UserPrincipal("admin", "ADMIN"), "SYSTEM", "MODEL_CALL",
                secretPayload, "200");
        AuditLogEntity latest = auditLogMapper.findRecent(1).get(0);
        assertEquals("MODEL_CALL", latest.getAction());
        assertTrue(latest.getDetail().length() <= 1024, "detail 必须做长度截断");
        assertTrue(latest.getDetail().contains("***"), "敏感键值须脱敏为 ***");
        assertFalse(latest.getDetail().contains("sk-SUPERSECRET1234567890"));
        assertFalse(latest.getDetail().contains("plain-secret"));
        assertFalse(latest.getDetail().contains("eyJhbGciOiJIUzI1NiJ9"));
        assertFalse(latest.getDetail().contains("\n"), "detail 须剥离换行防日志注入");

        // 全表扫描：运行期 JWT 密钥与演示密码绝不能出现在审计 detail 中
        for (AuditLogEntity row : allRows()) {
            String detail = row.getDetail() == null ? "" : row.getDetail();
            assertFalse(detail.contains(properties.getJwt().getSecret()), "审计中不得出现 JWT 密钥");
            assertFalse(detail.contains(TestSecurityInitializer.adminPassword()), "审计中不得出现明文密码");
            assertFalse(detail.contains(TestSecurityInitializer.operatorPassword()), "审计中不得出现明文密码");
        }
    }

    @Test
    @Order(5)
    void operationAuditCoversRequiredActionsAndEvalNeverWritesTables() throws Exception {
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());
        String docName = "audit-delete-target.md";
        JsonNode uploaded = upload(adminToken, docName, "PUBLIC");
        long docId = uploaded.get("id").asLong();
        rest.exchange("/api/documents/" + docId, HttpMethod.DELETE,
                new HttpEntity<>(bearer(adminToken)), String.class);
        ResponseEntity<String> samplesResponse = rest.exchange("/api/documents/samples", HttpMethod.POST,
                new HttpEntity<>("{\"mode\":\"merge\",\"scene\":\"payment\"}", bearer(adminToken)), String.class);
        envelope(samplesResponse);

        Set<String> actions = new HashSet<>();
        for (AuditLogEntity row : allRows()) {
            actions.add(row.getAction());
        }
        assertTrue(actions.contains("LOGIN"), "缺少 LOGIN 审计");
        assertTrue(actions.contains("ASK"), "缺少 ASK 审计");
        assertTrue(actions.contains("UPLOAD_DOCUMENT"), "缺少 UPLOAD_DOCUMENT 审计");
        assertTrue(actions.contains("DELETE_DOCUMENT"), "缺少 DELETE_DOCUMENT 审计");
        assertTrue(actions.contains("LOAD_SAMPLES"), "缺少 LOAD_SAMPLES 审计");
        assertTrue(actions.contains("QUERY_AUDIT"), "缺少 QUERY_AUDIT 审计");
        assertTrue(actions.contains("ACCESS_DENIED"), "缺少 ACCESS_DENIED 审计");

        // 评测必须使用 classpath 隔离快照，绝不写 qa_records 或 audit_logs
        int qaBefore = qaRecordMapper.countAll();
        int auditBefore = allRows().size();
        JsonNode evalResponse = envelope(rest.exchange("/api/eval/run", HttpMethod.POST,
                new HttpEntity<>("{\"scene\":\"payment\"}", bearer(adminToken)), String.class));
        assertEquals(45, evalResponse.get("summary").get("total").asInt());
        assertEquals(45, evalResponse.get("summary").get("passed").asInt());
        assertEquals(qaBefore, qaRecordMapper.countAll(), "/api/eval/run 绝不能写 qa_records");
        assertEquals(auditBefore, allRows().size(), "/api/eval/run 绝不能写 audit_logs");
    }

    private String login(String username, String password) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":"
                + mapper.writeValueAsString(password) + "}";
        ResponseEntity<String> response = rest.postForEntity("/api/auth/login", jsonBody(body), String.class);
        assertEquals(200, response.getStatusCode().value(), "body=" + response.getBody());
        JsonNode data = envelope(response);
        assertEquals(username.toUpperCase(Locale.ROOT), data.get("role").asText());
        return data.get("access_token").asText();
    }

    private JsonNode upload(String token, String name, String visibility) throws Exception {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("name", name);
        body.put("content", "# 审计测试\n\n## 1.1 条款\n仅用于 P4 审计埋点验收。\n");
        body.put("visibility", visibility);
        ResponseEntity<String> response = rest.exchange("/api/documents", HttpMethod.POST,
                new HttpEntity<>(mapper.writeValueAsString(body), bearer(token)), String.class);
        return envelope(response);
    }

    private JsonNode ask(String token, String question) throws Exception {
        String body = "{\"question\":" + mapper.writeValueAsString(question) + ",\"scene\":\"payment\"}";
        ResponseEntity<String> response = rest.exchange("/api/ask", HttpMethod.POST,
                new HttpEntity<>(body, bearer(token)), String.class);
        return envelope(response);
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

    private JsonNode envelope(ResponseEntity<String> response) throws IOException {
        assertEquals(200, response.getStatusCode().value(), "body=" + response.getBody());
        JsonNode node = mapper.readTree(response.getBody());
        assertEquals(0, node.get("code").asInt(), "body=" + response.getBody());
        return node.get("data");
    }

    private List<AuditLogEntity> allRows() {
        return new ArrayList<>(auditLogMapper.findRecent(10000));
    }

    private int countByAction(String action) {
        return auditLogMapper.countByFilter(null, null, null, action);
    }
}

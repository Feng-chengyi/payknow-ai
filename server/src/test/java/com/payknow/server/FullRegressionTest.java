package com.payknow.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payknow.server.entity.QaRecordEntity;
import com.payknow.server.mapper.AuditLogMapper;
import com.payknow.server.mapper.QaRecordMapper;
import com.payknow.server.security.UserPrincipal;
import com.payknow.server.service.RetrievalIndex;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P5 全量端到端回归：在一条连续业务链路上串联 P0–P4 的所有关键不变量。
 *
 * <p>链路：三角色登录 → ADMIN 上传新文档（含条款号与错误码）→ 校验切分入库与
 * RetrievalIndex 三档快照重建 → ADMIN 提问得到带引用答案与 qa_records 落表 →
 * 越权角色被 401/403 拒绝 → 评测 45/45 且对 qa_records/audit_logs 零写入 →
 * 审计三角色权限矩阵 → 带 Origin 的 OPTIONS 预检 200 且不放宽鉴权。
 *
 * <p>另含 H2 MySQL 兼容模式验证：执行 schema-mysql.sql 与 LIMIT/OFFSET 分页，
 * 仅证明 DDL 与分页语法在兼容模式可执行，真实 MySQL 8 实例未联调。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=jdbc:h2:mem:payknow_full_regression;DB_CLOSE_DELAY=-1")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FullRegressionTest {

    private static final String ORIGIN = "http://127.0.0.1:18080";
    private static final String NEW_DOC_NAME = "zz-p5-regression.md";
    private static final String NEW_DOC_CONTENT = "# P5 回归测试制度\n\n"
            + "## 9.1 特殊错误码处置\n"
            + "遇到错误码 **Q07** 时，必须先核对交易流水，再转人工复核，不得自动赔付。\n";
    private static final String NEW_QUESTION = "错误码 Q07 应该怎么处置？";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private RetrievalIndex retrievalIndex;

    @Autowired
    private QaRecordMapper qaRecordMapper;

    @Autowired
    private AuditLogMapper auditLogMapper;

    @Test
    @Order(1)
    void endToEndBusinessFlow() throws Exception {
        // 1. 三角色登录
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());
        String operatorToken = login("operator", TestSecurityInitializer.operatorPassword());
        String readonlyToken = login("readonly", TestSecurityInitializer.readonlyPassword());

        // 2. ADMIN 上传含条款号 9.1 与错误码 Q07 的新文档（PUBLIC，便于三角色共享检索验证）
        JsonNode uploaded = envelope(rest.exchange("/api/documents", HttpMethod.POST,
                new HttpEntity<>(uploadBody(NEW_DOC_NAME, NEW_DOC_CONTENT, "PUBLIC"), bearer(adminToken)),
                String.class));
        long docId = uploaded.get("id").asLong();
        assertEquals(NEW_DOC_NAME, uploaded.get("name").asText());
        assertEquals("PUBLIC", uploaded.get("visibility").asText());
        assertEquals("admin", uploaded.get("created_by").asText(), "created_by 只取 JWT sub");
        assertTrue(uploaded.get("chunk_count").asInt() >= 1, "切分后应至少产生 1 个 chunk");

        // 3. 校验切分入库与 RetrievalIndex 三档快照原子重建（含新错误码 Q07）
        JsonNode chunks = envelope(rest.exchange("/api/documents/" + docId + "/chunks", HttpMethod.GET,
                new HttpEntity<>(bearer(adminToken)), String.class));
        assertFalse(chunks.isEmpty(), "切分结果不应为空");
        boolean found91 = false;
        for (JsonNode chunk : chunks) {
            if ("9.1".equals(chunk.get("clause").asText())
                    && chunk.get("text").asText().contains("Q07")) {
                found91 = true;
            }
        }
        assertTrue(found91, "新文档应切分出 9.1 条款且包含 Q07");
        assertTrue(retrievalIndex.snapshotFor(new UserPrincipal("admin", "ADMIN")).knownCodes().contains("Q07"));
        assertTrue(retrievalIndex.snapshotFor(new UserPrincipal("operator", "OPERATOR")).knownCodes().contains("Q07"));
        assertTrue(retrievalIndex.snapshotFor(new UserPrincipal("readonly", "READONLY")).knownCodes().contains("Q07"));

        // 4. ADMIN 提问得到带引用答案；未配置模型时 route=local / model_status=DISABLED，qa_records 落表
        int qaBefore = qaRecordMapper.countAll();
        JsonNode askData = envelope(rest.exchange("/api/ask", HttpMethod.POST,
                new HttpEntity<>(askBody(NEW_QUESTION), bearer(adminToken)), String.class));
        assertEquals("answer", askData.get("behavior").asText());
        assertEquals("local", askData.get("route").asText());
        assertEquals("DISABLED", askData.get("model_status").asText());
        assertEquals(askData.get("answer").asText(), askData.get("local_answer").asText(),
                "未配置模型时最终展示答案等于本地摘录");
        assertFalse(askData.get("citations").isEmpty(), "必须带引用");
        boolean citedNewDoc = false;
        for (JsonNode citation : askData.get("citations")) {
            if (NEW_DOC_NAME.equals(citation.get("document").asText())
                    && "9.1".equals(citation.get("clause").asText())) {
                citedNewDoc = true;
            }
        }
        assertTrue(citedNewDoc, "答案应引用新上传文档的 9.1 条款，实际 citations=" + askData.get("citations"));
        assertEquals(qaBefore + 1, qaRecordMapper.countAll(), "/api/ask 必须落表 qa_records");
        QaRecordEntity record = qaRecordMapper.findRecent(1).get(0);
        assertEquals("admin", record.getUserId());
        assertEquals("ADMIN", record.getRole());
        assertEquals("local", record.getRoute());
        assertEquals("DISABLED", record.getModelStatus());
        assertEquals(askData.get("answer").asText(), record.getAnswer());

        // 5. 越权角色与匿名请求被拒（401/403），且 ADMIN_ONLY 文档四路径隔离仍生效
        assertDenied(rest.exchange("/api/ask", HttpMethod.POST,
                new HttpEntity<>(askBody(NEW_QUESTION), jsonHeaders()), String.class), 401, 40102);
        assertDenied(rest.exchange("/api/eval/run", HttpMethod.POST,
                new HttpEntity<>("{\"scene\":\"payment\"}", bearer(readonlyToken)), String.class), 403, 40301);
        assertDenied(rest.exchange("/api/documents", HttpMethod.POST,
                new HttpEntity<>(uploadBody("zz-readonly.md", NEW_DOC_CONTENT, "PUBLIC"), bearer(readonlyToken)),
                String.class), 403, 40301);
        assertDenied(rest.exchange("/api/documents", HttpMethod.POST,
                new HttpEntity<>(uploadBody("zz-op-admin-only.md", NEW_DOC_CONTENT, "ADMIN_ONLY"), bearer(operatorToken)),
                String.class), 403, 40301);

        JsonNode adminOnly = envelope(rest.exchange("/api/documents", HttpMethod.POST,
                new HttpEntity<>(uploadBody("zz-p5-admin-only.md", NEW_DOC_CONTENT, "ADMIN_ONLY"), bearer(adminToken)),
                String.class));
        long adminOnlyId = adminOnly.get("id").asLong();
        assertDenied(rest.exchange("/api/documents/" + adminOnlyId + "/chunks", HttpMethod.GET,
                new HttpEntity<>(bearer(operatorToken)), String.class), 403, 40301);
        assertDenied(rest.exchange("/api/documents/" + adminOnlyId, HttpMethod.DELETE,
                new HttpEntity<>(bearer(operatorToken)), String.class), 403, 40301);
        assertDenied(rest.exchange("/api/audit-logs", HttpMethod.GET,
                new HttpEntity<>(bearer(readonlyToken)), String.class), 403, 40301);

        // 评测必须完全不受业务表新增文档影响，且对 qa_records / audit_logs 零写入
        int qaBeforeEval = qaRecordMapper.countAll();
        int auditBeforeEval = auditLogMapper.countAll();
        JsonNode evalData = envelope(rest.exchange("/api/eval/run", HttpMethod.POST,
                new HttpEntity<>("{\"scene\":\"payment\"}", bearer(adminToken)), String.class));
        assertEquals(45, evalData.get("summary").get("total").asInt());
        assertEquals(45, evalData.get("summary").get("passed").asInt());
        assertEquals(qaBeforeEval, qaRecordMapper.countAll(), "评测绝不写 qa_records");
        assertEquals(auditBeforeEval, auditLogMapper.countAll(), "评测绝不写 audit_logs");

        // 6. 审计查询三角色矩阵：ADMIN 全量且含全部关键动作，OPERATOR 仅自己，READONLY 40301
        JsonNode adminAudit = envelope(rest.exchange("/api/audit-logs?size=100", HttpMethod.GET,
                new HttpEntity<>(bearer(adminToken)), String.class));
        JsonNode operatorAudit = envelope(rest.exchange("/api/audit-logs?size=100&actor=admin",
                HttpMethod.GET, new HttpEntity<>(bearer(operatorToken)), String.class));
        Set<String> actions = new HashSet<>();
        Set<String> actors = new HashSet<>();
        for (JsonNode row : adminAudit.get("items")) {
            actions.add(row.get("action").asText());
            actors.add(row.get("actor").asText());
        }
        assertTrue(actions.contains("LOGIN"));
        assertTrue(actions.contains("UPLOAD_DOCUMENT"));
        assertTrue(actions.contains("ASK"));
        assertTrue(actions.contains("ACCESS_DENIED"));
        assertTrue(actors.contains("admin") && actors.contains("operator") && actors.contains("readonly"));
        for (JsonNode row : operatorAudit.get("items")) {
            assertEquals("operator", row.get("actor").asText(), "OPERATOR 只应看到自己的审计");
        }
        assertTrue(operatorAudit.get("total").asInt() >= 1);

        // 7. 带 Origin 的 OPTIONS 预检 200，且带 Origin 无 Token 的真实请求仍 40102
        HttpHeaders preflight = new HttpHeaders();
        preflight.setOrigin(ORIGIN);
        preflight.setAccessControlRequestMethod(HttpMethod.POST);
        preflight.setAccessControlRequestHeaders(List.of("authorization", "content-type"));
        ResponseEntity<String> preflightResponse = rest.exchange("/api/ask", HttpMethod.OPTIONS,
                new HttpEntity<>(preflight), String.class);
        assertEquals(200, preflightResponse.getStatusCode().value());
        assertEquals(ORIGIN, preflightResponse.getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
        HttpHeaders originNoToken = new HttpHeaders();
        originNoToken.setOrigin(ORIGIN);
        originNoToken.setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        assertDenied(rest.exchange("/api/ask", HttpMethod.POST,
                new HttpEntity<>(askBody(NEW_QUESTION), originNoToken), String.class), 401, 40102);
    }

    @Test
    @Order(2)
    void mysqlSchemaAndPaginationWorkInH2MysqlCompatibilityMode() throws Exception {
        // 说明：本用例仅在 H2 MODE=MySQL 下验证 schema-mysql.sql 与 LIMIT/OFFSET 分页，
        // 真实 MySQL 8 实例未联调，不可将其表述为 MySQL 实例已验证。
        String url = "jdbc:h2:mem:payknow_mysql_mode;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        String ddl;
        try (InputStream in = new ClassPathResource("db/schema-mysql.sql").getInputStream()) {
            ddl = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        StringBuilder statements = new StringBuilder();
        for (String line : ddl.split("\n")) {
            if (!line.trim().startsWith("--")) {
                statements.append(line).append('\n');
            }
        }
        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            for (String raw : statements.toString().split(";")) {
                String statement = raw.trim();
                if (!statement.isEmpty()) {
                    try (Statement st = connection.createStatement()) {
                        st.execute(statement);
                    }
                }
            }
            Set<String> tables = new HashSet<>();
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'")) {
                while (rs.next()) {
                    tables.add(rs.getString(1));
                }
            }
            assertEquals(Set.of("documents", "chunks", "qa_records", "audit_logs"), tables,
                    "MySQL DDL 在 H2 MySQL 模式下应建出四张表");

            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO documents (name, content, source_type, visibility) VALUES (?, ?, ?, ?)")) {
                ps.setString(1, "mysql-mode.md");
                ps.setString(2, "# MySQL 模式验证\n\n## 1.1 条款\nQ07 测试。\n");
                ps.setString(3, "UPLOADED");
                ps.setString(4, "PUBLIC");
                assertEquals(1, ps.executeUpdate());
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO chunks (document_id, sequence, document_name, heading_path, clause, text)"
                            + " VALUES (?, ?, ?, ?, ?, ?)")) {
                ps.setLong(1, 1L);
                ps.setInt(2, 0);
                ps.setString(3, "mysql-mode.md");
                ps.setString(4, "1.1 条款");
                ps.setString(5, "1.1");
                ps.setString(6, "Q07 测试。");
                assertEquals(1, ps.executeUpdate());
            }
            for (int i = 1; i <= 5; i++) {
                try (PreparedStatement ps = connection.prepareStatement(
                        "INSERT INTO audit_logs (event_time, actor, role, scene, action, detail, ip, result)"
                                + " VALUES (CURRENT_TIMESTAMP, ?, ?, ?, ?, ?, ?, ?)")) {
                    ps.setString(1, "admin");
                    ps.setString(2, "ADMIN");
                    ps.setString(3, "SYSTEM");
                    ps.setString(4, "ASK");
                    ps.setString(5, "mysql-mode-" + i);
                    ps.setString(6, "127.0.0.1");
                    ps.setString(7, "200");
                    assertEquals(1, ps.executeUpdate());
                }
            }
            // 与 AuditLogMapper.xml 相同的 LIMIT/OFFSET 分页形态
            List<String> page = new ArrayList<>();
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT detail FROM audit_logs WHERE action = 'ASK'"
                                 + " ORDER BY id DESC LIMIT 2 OFFSET 1")) {
                while (rs.next()) {
                    page.add(rs.getString(1));
                }
            }
            assertEquals(List.of("mysql-mode-4", "mysql-mode-3"), page,
                    "LIMIT/OFFSET 分页应按 id 降序取第 2、3 条");
        }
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

    private String uploadBody(String name, String content, String visibility) throws Exception {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("name", name);
        body.put("content", content);
        body.put("visibility", visibility);
        return mapper.writeValueAsString(body);
    }

    private String askBody(String question) throws Exception {
        return "{\"question\":" + mapper.writeValueAsString(question) + ",\"scene\":\"payment\"}";
    }

    private HttpHeaders bearer(String token) {
        HttpHeaders headers = jsonHeaders();
        headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        return headers;
    }

    private HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        headers.setAccept(List.of(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8)));
        return headers;
    }

    private HttpEntity<String> jsonBody(String body) {
        return new HttpEntity<>(body, jsonHeaders());
    }

    private JsonNode envelope(ResponseEntity<String> response) throws Exception {
        assertEquals(200, response.getStatusCode().value(), "body=" + response.getBody());
        JsonNode node = mapper.readTree(response.getBody());
        assertEquals(0, node.get("code").asInt(), "body=" + response.getBody());
        return node.get("data");
    }

    private void assertDenied(ResponseEntity<String> response, int httpStatus, int code) throws Exception {
        assertEquals(httpStatus, response.getStatusCode().value(), "body=" + response.getBody());
        JsonNode node = mapper.readTree(response.getBody());
        assertEquals(code, node.get("code").asInt(), "body=" + response.getBody());
        assertTrue(node.get("data").isNull(), "body=" + response.getBody());
    }
}

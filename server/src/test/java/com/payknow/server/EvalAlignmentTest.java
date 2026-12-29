package com.payknow.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1 黄金门禁与反作弊验收（全部通过 HTTP 接口调用，验证真实 API 契约）。
 *
 * <p>严格按 golden/comparison_spec 执行：除浮点 1e-4 外零容差；
 * 反作弊覆盖 1/2/3/6/7（4/5 属 P2/P3 范围）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=jdbc:h2:mem:payknow_eval;DB_CLOSE_DELAY=-1")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class EvalAlignmentTest {

    @Autowired
    private TestRestTemplate rest;

    private final ObjectMapper mapper = new ObjectMapper();
    private volatile String adminToken;

    @Test
    @Order(1)
    void goldenEvalPaymentMatchesExactly() throws IOException {
        JsonNode golden = loadJson("golden/eval-payment.json").get("eval");
        JsonNode actual = post("/api/eval/run", "{}");
        int assertions = GoldenAssert.compare(golden, actual, "eval-payment");
        JsonNode summary = actual.get("summary");
        assertEquals(45, summary.get("total").asInt());
        assertEquals(45, summary.get("passed").asInt());
        assertEquals(1.0, summary.get("handoff_recall").asDouble(), 1e-4);
        assertEquals(1.0, summary.get("citation_hit_rate").asDouble(), 1e-4);
        assertEquals(0.0, summary.get("false_handoff_rate").asDouble(), 1e-4);
        assertEquals(0, actual.get("bad_cases").size());
        assertTrue(assertions >= 472, "eval-payment 黄金比对断言数=" + assertions);
    }

    @Test
    @Order(2)
    void goldenAskPayment49QuestionsMatchExactly() throws IOException {
        JsonNode entries = loadJson("golden/ask-payment.json").get("entries");
        assertEquals(49, entries.size());
        int assertions = 0;
        int checked = 0;
        String currentScene = "payment";
        for (JsonNode entry : entries) {
            String scene = entry.get("scene").asText();
            if (!scene.equals(currentScene)) {
                post("/api/documents/samples", "{\"mode\":\"replace\",\"scene\":\"" + scene + "\"}");
                currentScene = scene;
            }
            String body = "{\"question\":" + mapper.writeValueAsString(entry.get("question").asText()) + "}";
            JsonNode full = post("/api/ask", body);
            // P3 允许 route/model_status/fallback_reason 随模型三态变化，其余字段仍零容差
            assertEquals("local", full.get("route").asText());
            assertEquals("DISABLED", full.get("model_status").asText());
            assertions += GoldenAssert.compare(entry.get("result"), stripModelDiagnostics(full),
                    "ask[" + scene + "|" + entry.get("question").asText() + "]");
            checked++;
        }
        // 恢复 payment 场景，避免影响后续门禁
        post("/api/documents/samples", "{\"mode\":\"replace\",\"scene\":\"payment\"}");
        assertEquals(49, checked);
        assertTrue(assertions >= 884, "ask-payment 49 问黄金比对断言数=" + assertions);
    }

    @Test
    @Order(3)
    void goldenChunksPaymentMatchesExactly() throws IOException {
        JsonNode golden = loadJson("golden/chunks-payment.json").get("chunks");
        JsonNode docs = get("/api/documents");
        assertEquals(3, docs.size());
        ArrayNode actual = mapper.createArrayNode();
        for (JsonNode doc : docs) {
            JsonNode chunks = get("/api/documents/" + doc.get("id").asText() + "/chunks");
            for (JsonNode chunk : chunks) {
                ObjectNode row = mapper.createObjectNode();
                row.put("sequence", chunk.get("sequence").asInt());
                row.put("document", chunk.get("document").asText());
                row.put("heading_path", chunk.get("heading_path").asText());
                row.put("clause", chunk.get("clause").asText());
                row.put("text", chunk.get("text").asText());
                actual.add(row);
            }
        }
        int assertions = GoldenAssert.compare(golden, actual, "chunks-payment");
        assertEquals(25, actual.size());
        assertTrue(assertions > 100, "chunks-payment 黄金比对断言数=" + assertions);
    }

    @Test
    @Order(4)
    void antiCheat1InterferenceDocumentDoesNotAffectEval() throws IOException {
        JsonNode golden = loadJson("golden/eval-payment.json").get("eval");
        String interference = "# 干扰文档\n\n## 1.1 干扰条款\n"
                + "R01/3.1/3.2/不得/禁止/重发/未定义 这些词故意混入，用来验证评测与业务库隔离。\n";
        String body = "{\"name\":\"zz-interference.md\",\"content\":" + mapper.writeValueAsString(interference) + "}";
        JsonNode uploaded = post("/api/documents", body);
        assertEquals("zz-interference.md", uploaded.get("name").asText());
        try {
            JsonNode actual = post("/api/eval/run", "{}");
            int assertions = GoldenAssert.compare(golden, actual, "eval-after-interference");
            assertTrue(assertions >= 472, "上传干扰文档后评测仍逐项全等，断言数=" + assertions);
        } finally {
            delete("/api/documents/" + uploaded.get("id").asText());
        }
    }

    @Test
    @Order(5)
    void antiCheat2DocumentsUnchangedAcrossEval() throws IOException {
        JsonNode before = get("/api/documents");
        post("/api/eval/run", "{}");
        JsonNode after = get("/api/documents");
        assertEquals(before.size(), after.size());
        for (int i = 0; i < before.size(); i++) {
            JsonNode a = before.get(i);
            JsonNode b = after.get(i);
            assertEquals(a.get("name").asText(), b.get("name").asText());
            assertEquals(a.get("version").asInt(), b.get("version").asInt());
            assertEquals(a.get("chunk_count").asInt(), b.get("chunk_count").asInt());
        }
    }

    @Test
    @Order(6)
    void antiCheat3EmptyBusinessKnowledgeStillEvaluates() throws IOException {
        JsonNode docs = get("/api/documents");
        for (JsonNode doc : docs) {
            delete("/api/documents/" + doc.get("id").asText());
        }
        assertEquals(0, get("/api/documents").size());
        JsonNode emptyAsk = post("/api/ask", "{\"question\":\"退票原因代码 R01 是什么意思？\"}");
        assertEquals("handoff", emptyAsk.get("behavior").asText());
        assertEquals("知识库为空：尚未载入任何文档，无出处不回答",
                emptyAsk.get("handoff").get("reason").asText());
        JsonNode golden = loadJson("golden/eval-payment.json").get("eval");
        int assertions = GoldenAssert.compare(golden, post("/api/eval/run", "{}"), "eval-with-empty-db");
        assertTrue(assertions >= 472, "业务库清空后评测仍 45/45 全等，断言数=" + assertions);
        post("/api/documents/samples", "{\"mode\":\"replace\",\"scene\":\"payment\"}");
        assertEquals(3, get("/api/documents").size());
    }

    @Test
    @Order(7)
    void antiCheat6DeterminismAnd20ConcurrentAsks() throws IOException {
        JsonNode askGolden = loadJson("golden/ask-payment.json").get("entries");
        JsonNode r01 = null;
        JsonNode x12 = null;
        for (JsonNode entry : askGolden) {
            if ("错误码 X12 代表什么？能重发吗？".equals(entry.get("question").asText())) {
                x12 = entry.get("result");
            }
            if ("退票原因代码 R01 是什么意思？应该怎么处置？".equals(entry.get("question").asText())) {
                r01 = entry.get("result");
            }
        }
        assertNotNull(r01);
        assertNotNull(x12);
        String r01Body = "{\"question\":\"退票原因代码 R01 是什么意思？应该怎么处置？\"}";
        String x12Body = "{\"question\":\"错误码 X12 代表什么？能重发吗？\"}";
        for (int i = 0; i < 3; i++) {
            GoldenAssert.compare(r01, stripModelDiagnostics(post("/api/ask", r01Body)), "repeat[" + i + "]");
        }
        ExecutorService pool = Executors.newFixedThreadPool(10);
        try {
            List<Callable<JsonNode>> tasks = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                String body = (i % 2 == 0) ? r01Body : x12Body;
                tasks.add(() -> post("/api/ask", body));
            }
            List<Future<JsonNode>> futures = pool.invokeAll(tasks);
            for (int i = 0; i < futures.size(); i++) {
                JsonNode expected = (i % 2 == 0) ? r01 : x12;
                GoldenAssert.compare(expected, stripModelDiagnostics(futures.get(i).get()), "concurrent[" + i + "]");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("并发测试被中断", e);
        } catch (Exception e) {
            throw new IllegalStateException("并发测试失败", e);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Order(8)
    void antiCheat7ServiceAndComplianceBadCasesMatchJsBaseline() throws IOException {
        JsonNode baseline = loadJson("node-baseline.json").get("eval");
        JsonNode service = post("/api/eval/run", "{\"scene\":\"service\"}");
        int serviceAssertions = GoldenAssert.compare(baseline.get("service"), service, "eval-service");
        assertEquals("4/5", service.get("summary").get("passed").asInt() + "/"
                + service.get("summary").get("total").asInt());
        assertEquals(1, service.get("bad_cases").size());
        assertEquals("svc-003", service.get("bad_cases").get(0).get("id").asText());

        JsonNode compliance = post("/api/eval/run", "{\"scene\":\"compliance\"}");
        int complianceAssertions = GoldenAssert.compare(baseline.get("compliance"), compliance, "eval-compliance");
        assertEquals("3/4", compliance.get("summary").get("passed").asInt() + "/"
                + compliance.get("summary").get("total").asInt());
        assertEquals(1, compliance.get("bad_cases").size());
        assertEquals("cmp-003", compliance.get("bad_cases").get(0).get("id").asText());
        assertTrue(serviceAssertions + complianceAssertions >= 139,
                "service/compliance 评测逐条对齐 JS 基线，断言数=" + (serviceAssertions + complianceAssertions));
    }

    @Test
    @Order(9)
    void cleanupRestorePaymentState() {
        JsonNode docs = post("/api/documents/samples", "{\"mode\":\"replace\",\"scene\":\"payment\"}");
        assertEquals(3, docs.size());
        int chunks = 0;
        for (JsonNode doc : docs) {
            chunks += get("/api/documents/" + doc.get("id").asText() + "/chunks").size();
        }
        assertEquals(25, chunks);
    }

    /** P3 模型诊断字段与 local_answer 可变；未配置模型时先断言 answer == local_answer，再剔除这些字段严格比对。 */
    private JsonNode stripModelDiagnostics(JsonNode full) {
        if (full.has("local_answer")) {
            assertEquals(full.get("answer"), full.get("local_answer"),
                    "未配置模型时 answer 应与 local_answer 全等");
        }
        ObjectNode copy = (ObjectNode) full.deepCopy();
        copy.remove("route");
        copy.remove("model_status");
        copy.remove("fallback_reason");
        copy.remove("local_answer");
        return copy;
    }

    /** P2 启用 JWT 后，P1 黄金门禁以 ADMIN 身份调用全部接口，保证业务断言不变。 */
    private synchronized String adminToken() {
        if (adminToken != null) {
            return adminToken;
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        String loginBody;
        try {
            loginBody = "{\"username\":\"admin\",\"password\":"
                    + mapper.writeValueAsString(TestSecurityInitializer.adminPassword()) + "}";
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("构造登录请求失败", e);
        }
        ResponseEntity<String> response = rest.postForEntity("/api/auth/login",
                new HttpEntity<>(loginBody, headers), String.class);
        adminToken = parseEnvelope(response).get("access_token").asText();
        return adminToken;
    }

    private HttpHeaders authHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8)));
        headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken());
        return headers;
    }

    private JsonNode post(String path, String body) {
        HttpHeaders headers = authHeaders();
        headers.setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        ResponseEntity<String> response = rest.postForEntity(path,
                new HttpEntity<>(body == null ? "{}" : body, headers), String.class);
        return parseEnvelope(response);
    }

    private JsonNode get(String path) {
        ResponseEntity<String> response = rest.exchange(path,
                org.springframework.http.HttpMethod.GET, new HttpEntity<>(authHeaders()), String.class);
        return parseEnvelope(response);
    }

    private JsonNode delete(String path) {
        ResponseEntity<String> response = rest.exchange(path,
                org.springframework.http.HttpMethod.DELETE,
                new HttpEntity<>(authHeaders()), String.class);
        return parseEnvelope(response);
    }

    private JsonNode parseEnvelope(ResponseEntity<String> response) {
        assertEquals(200, response.getStatusCode().value(), "HTTP 状态应为 200，body=" + response.getBody());
        try {
            JsonNode envelope = mapper.readTree(response.getBody());
            assertEquals(0, envelope.get("code").asInt(), "业务 code 应为 0，body=" + response.getBody());
            assertEquals("ok", envelope.get("message").asText());
            return envelope.get("data");
        } catch (IOException e) {
            throw new IllegalStateException("解析响应 JSON 失败：" + response.getBody(), e);
        }
    }

    private JsonNode loadJson(String resource) throws IOException {
        try (InputStream inputStream = getClass().getClassLoader().getResourceAsStream(resource)) {
            assertTrue(inputStream != null, "测试资源不存在：" + resource);
            return mapper.readTree(new String(inputStream.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
}

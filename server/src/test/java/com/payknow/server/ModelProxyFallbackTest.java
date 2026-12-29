package com.payknow.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.payknow.server.entity.AuditLogEntity;
import com.payknow.server.entity.QaRecordEntity;
import com.payknow.server.mapper.AuditLogMapper;
import com.payknow.server.mapper.QaRecordMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3 模型代理降级与引用校验验收（内置 stub HTTP Server，反作弊 4 的第二、三态）。
 *
 * <p>用 com.sun.net.httpserver.HttpServer 模拟 200 含 [1]、200 无引用、401、429、超时；
 * 断言黄金 behavior/answer/citations 恒定，仅 route/model_status/fallback_reason 可变；
 * 同时验证 ADMIN_ONLY 片段绝不出现在发往外部模型的 prompt 中，且 /api/config/model 绝不回显 apiKey。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.datasource.url=jdbc:h2:mem:payknow_model_stub;DB_CLOSE_DELAY=-1",
                "payknow.model.route-mode=auto",
                "payknow.model.timeout-ms=400"
        })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ModelProxyFallbackTest {

    private static final String MID_QUESTION = "客户说支付结果通知没收到，排查第一步做什么？";
    private static final String STUB_MODEL_ANSWER = "结论：按条款处置 [1]";
    private static final String STUB_API_KEY = "stub-key-" + UUID.randomUUID().toString().replace("-", "");

    private enum StubBehavior {
        SUCCESS_WITH_CITATION, SUCCESS_NO_CITATION, HTTP_401, HTTP_429, TIMEOUT, HTTP_404
    }

    private static final HttpServer STUB;
    private static final ExecutorService STUB_POOL = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "model-stub");
        thread.setDaemon(true);
        return thread;
    });

    private static volatile StubBehavior behavior = StubBehavior.SUCCESS_WITH_CITATION;
    private static volatile String lastRequestBody = "";
    private static volatile String lastAuthorization = "";

    static {
        try {
            STUB = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            STUB.createContext("/chat/completions", ModelProxyFallbackTest::handleStub);
            STUB.setExecutor(STUB_POOL);
            STUB.start();
        } catch (IOException e) {
            throw new IllegalStateException("启动模型 stub 失败", e);
        }
    }

    @DynamicPropertySource
    static void registerStubProperties(DynamicPropertyRegistry registry) {
        registry.add("payknow.model.base-url",
                () -> "http://127.0.0.1:" + STUB.getAddress().getPort());
        registry.add("payknow.model.api-key", () -> STUB_API_KEY);
        registry.add("payknow.model.model-name", () -> "stub-model");
    }

    @AfterAll
    static void stopStub() {
        STUB.stop(0);
        STUB_POOL.shutdownNow();
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private QaRecordMapper qaRecordMapper;

    @Autowired
    private AuditLogMapper auditLogMapper;


    @Test
    @Order(1)
    void stubSuccessWithCitationReturnsModelStatusAndRealUsage() throws Exception {
        behavior = StubBehavior.SUCCESS_WITH_CITATION;
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());
        int before = qaRecordMapper.countAll();

        JsonNode actual = ask(adminToken, MID_QUESTION);
        assertEquals("model", actual.get("route").asText());
        assertEquals("SUCCESS", actual.get("model_status").asText());
        assertNull(actual.get("fallback_reason"));
        assertGoldenSuccess(loadGoldenResult(MID_QUESTION), actual);

        QaRecordEntity record = qaRecordMapper.findRecent(1).get(0);
        assertEquals(before + 1, qaRecordMapper.countAll());
        assertEquals("model", record.getRoute());
        assertEquals("SUCCESS", record.getModelStatus());
        assertEquals(120, record.getPromptTokens());
        assertEquals(30, record.getCompletionTokens());
        assertEquals(150, record.getTotalTokens());
        assertTrue(record.getModelDurationMs() >= 0);
        assertNotNull(record.getEstimatedTokens());
        assertTrue(record.getEstimatedTokens() > 0);
        assertEquals(STUB_MODEL_ANSWER, record.getAnswer(), "qa_records.answer 存最终展示答案（模型文本）");
        assertEquals("Bearer " + STUB_API_KEY, lastAuthorization);

        // P4 MODEL_CALL 审计：记录模型名与状态，绝不记录 API Key 或 prompt 正文
        List<AuditLogEntity> auditRows = auditLogMapper.findRecent(100);
        AuditLogEntity modelCall = null;
        for (AuditLogEntity row : auditRows) {
            if ("MODEL_CALL".equals(row.getAction())) {
                modelCall = row;
            }
        }
        assertNotNull(modelCall, "/api/ask 触发模型调用后必须写 MODEL_CALL 审计");
        assertTrue(modelCall.getDetail().contains("status=SUCCESS"));
        assertTrue(modelCall.getDetail().contains("model=stub-model"));
        for (AuditLogEntity row : auditRows) {
            assertTrue(row.getDetail() == null || !row.getDetail().contains(STUB_API_KEY),
                    "审计日志不得出现模型 API Key");
        }
    }

    @Test
    @Order(2)
    void stubSuccessWithoutCitationFallsBackToLocalExcerpt() throws Exception {
        behavior = StubBehavior.SUCCESS_NO_CITATION;
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());

        JsonNode actual = ask(adminToken, MID_QUESTION);
        assertEquals("model", actual.get("route").asText());
        assertEquals("NO_CITATION", actual.get("model_status").asText());
        assertEquals("模型回答没标引用编号，按规矩扔掉了，上面是本地摘录。",
                actual.get("fallback_reason").asText());
        assertGoldenCoreEquals(loadGoldenResult(MID_QUESTION), actual);

        QaRecordEntity record = qaRecordMapper.findRecent(1).get(0);
        assertEquals("NO_CITATION", record.getModelStatus());
        assertNull(record.getTotalTokens());
        assertNotNull(record.getAnswer());
    }

    @Test
    @Order(3)
    void http401And429MapToFailedWithChineseReason() throws Exception {
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());

        behavior = StubBehavior.HTTP_401;
        JsonNode unauthorized = ask(adminToken, MID_QUESTION);
        assertEquals("model", unauthorized.get("route").asText());
        assertEquals("FAILED", unauthorized.get("model_status").asText());
        assertTrue(unauthorized.get("fallback_reason").asText().contains("HTTP 401"));
        assertGoldenCoreEquals(loadGoldenResult(MID_QUESTION), unauthorized);

        behavior = StubBehavior.HTTP_429;
        JsonNode limited = ask(adminToken, MID_QUESTION);
        assertEquals("FAILED", limited.get("model_status").asText());
        assertTrue(limited.get("fallback_reason").asText().contains("HTTP 429"));
        assertGoldenCoreEquals(loadGoldenResult(MID_QUESTION), limited);

        behavior = StubBehavior.HTTP_404;
        JsonNode notFound = ask(adminToken, MID_QUESTION);
        assertEquals("FAILED", notFound.get("model_status").asText());
        assertTrue(notFound.get("fallback_reason").asText().contains("HTTP 404"));
    }

    @Test
    @Order(4)
    void timeoutMapsToTimeoutWithChineseReason() throws Exception {
        behavior = StubBehavior.TIMEOUT;
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());

        JsonNode actual = ask(adminToken, MID_QUESTION);
        assertEquals("model", actual.get("route").asText());
        assertEquals("TIMEOUT", actual.get("model_status").asText());
        assertTrue(actual.get("fallback_reason").asText().contains("API 调用超时"));
        assertGoldenCoreEquals(loadGoldenResult(MID_QUESTION), actual);

        QaRecordEntity record = qaRecordMapper.findRecent(1).get(0);
        assertEquals("TIMEOUT", record.getModelStatus());
    }

    @Test
    @Order(5)
    void adminOnlyContentNeverEntersModelPromptAndConfigHidesApiKey() throws Exception {
        behavior = StubBehavior.SUCCESS_WITH_CITATION;
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());
        String operatorToken = login("operator", TestSecurityInitializer.operatorPassword());
        String readonlyToken = login("readonly", TestSecurityInitializer.readonlyPassword());

        String secretContent = "# 绝密结算规范\n\n## Z9 内部结算\n绝密结算口令不得对外披露。\n";
        String uploadBody = mapper.writeValueAsString(java.util.Map.of(
                "name", "zz-prompt-isolation.md", "content", secretContent, "visibility", "ADMIN_ONLY"));
        ResponseEntity<String> create = rest.postForEntity("/api/documents",
                new HttpEntity<>(uploadBody, headers(adminToken)), String.class);
        assertEquals(200, create.getStatusCode().value());
        long docId = mapper.readTree(create.getBody()).get("data").get("id").asLong();
        try {
            JsonNode operatorAsk = ask(operatorToken, MID_QUESTION);
            assertFalse(lastRequestBody.contains("绝密结算口令"), "OPERATOR 的 ADMIN_ONLY 片段不得进入 prompt");
            assertFalse(lastRequestBody.contains("zz-prompt-isolation.md"), "prompt 不得包含 ADMIN_ONLY 文档名");
            assertGoldenSuccess(loadGoldenResult(MID_QUESTION), operatorAsk);

            // READONLY 强制 local，不调用模型；请求体伪造 mode 无效
            String forged = "{\"question\":" + mapper.writeValueAsString(MID_QUESTION)
                    + ",\"mode\":\"model\",\"route\":\"model\"}";
            JsonNode roAsk = askRaw(readonlyToken, forged);
            assertEquals("local", roAsk.get("route").asText());
            assertEquals("DISABLED", roAsk.get("model_status").asText());
            assertGoldenCoreEquals(loadGoldenResult(MID_QUESTION), roAsk);

            // /api/config/model：仅 ADMIN，不含 apiKey
            ResponseEntity<String> config = rest.exchange("/api/config/model", HttpMethod.GET,
                    new HttpEntity<>(headers(adminToken)), String.class);
            assertEquals(200, config.getStatusCode().value());
            String configBody = config.getBody();
            assertFalse(configBody.contains("api_key"), "响应不得出现 api_key 字段");
            assertFalse(configBody.contains("apiKey"), "响应不得出现 apiKey 字段");
            assertFalse(configBody.contains(STUB_API_KEY), "响应不得回显 API Key");
            JsonNode cfg = mapper.readTree(configBody).get("data");
            assertTrue(cfg.get("configured").asBoolean());
            assertEquals("127.0.0.1", cfg.get("base_url_host").asText());
            assertEquals("stub-model", cfg.get("model").asText());
            assertEquals("auto", cfg.get("route_mode").asText());
            assertEquals(0.10, cfg.get("thresholds").get("low").asDouble(), 1e-4);
            assertEquals(0.35, cfg.get("thresholds").get("high").asDouble(), 1e-4);
            assertEquals(0.01, cfg.get("price_per_1k_tokens").asDouble(), 1e-4);

            assertDenied(rest.exchange("/api/config/model", HttpMethod.GET,
                    new HttpEntity<>(headers(operatorToken)), String.class));
            assertDenied(rest.exchange("/api/config/model", HttpMethod.GET,
                    new HttpEntity<>(headers(readonlyToken)), String.class));
        } finally {
            rest.exchange("/api/documents/" + docId, HttpMethod.DELETE,
                    new HttpEntity<>(headers(adminToken)), String.class);
        }
    }

    @Test
    @Order(6)
    void evalRemains45145AndNeverWritesQaRecordsAcrossModelStates() throws Exception {
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());
        for (StubBehavior state : List.of(StubBehavior.SUCCESS_WITH_CITATION,
                StubBehavior.SUCCESS_NO_CITATION, StubBehavior.HTTP_401)) {
            behavior = state;
            int before = qaRecordMapper.countAll();
            JsonNode askResult = ask(adminToken, MID_QUESTION);
            if (state == StubBehavior.SUCCESS_WITH_CITATION) {
                assertGoldenSuccess(loadGoldenResult(MID_QUESTION), askResult);
            } else {
                assertGoldenCoreEquals(loadGoldenResult(MID_QUESTION), askResult);
            }
            assertEquals(before + 1, qaRecordMapper.countAll());

            ResponseEntity<String> eval = rest.exchange("/api/eval/run", HttpMethod.POST,
                    new HttpEntity<>("{}", headers(adminToken)), String.class);
            assertEquals(200, eval.getStatusCode().value());
            JsonNode summary = mapper.readTree(eval.getBody()).get("data").get("summary");
            assertEquals(45, summary.get("total").asInt());
            assertEquals(45, summary.get("passed").asInt());
            assertEquals(before + 1, qaRecordMapper.countAll(), "评测运行不得写 qa_records");
        }
    }

    private static void handleStub(HttpExchange exchange) throws IOException {
        lastAuthorization = exchange.getRequestHeaders().getFirst("Authorization") == null
                ? "" : exchange.getRequestHeaders().getFirst("Authorization");
        try (InputStream input = exchange.getRequestBody()) {
            lastRequestBody = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        StubBehavior current = behavior;
        if (current == StubBehavior.TIMEOUT) {
            try {
                Thread.sleep(900);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        int status = switch (current) {
            case HTTP_401 -> 401;
            case HTTP_429 -> 429;
            case HTTP_404 -> 404;
            default -> 200;
        };
        String body = switch (current) {
            case SUCCESS_WITH_CITATION -> "{\"choices\":[{\"message\":{\"content\":\"" + STUB_MODEL_ANSWER + "\"}}],"
                    + "\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":30,\"total_tokens\":150}}";
            case SUCCESS_NO_CITATION -> "{\"choices\":[{\"message\":{\"content\":\"结论：按条款处置，没有引用编号\"}}]}";
            default -> "{\"error\":\"stub error\"}";
        };
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (java.io.OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private String login(String username, String password) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        String body = "{\"username\":\"" + username + "\",\"password\":"
                + mapper.writeValueAsString(password) + "}";
        ResponseEntity<String> response = rest.postForEntity("/api/auth/login",
                new HttpEntity<>(body, headers), String.class);
        assertEquals(200, response.getStatusCode().value());
        return mapper.readTree(response.getBody()).get("data").get("access_token").asText();
    }

    private HttpHeaders headers(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        headers.setAccept(List.of(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8)));
        headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        return headers;
    }

    private JsonNode ask(String token, String question) throws Exception {
        return askRaw(token, "{\"question\":" + mapper.writeValueAsString(question) + "}");
    }

    private JsonNode askRaw(String token, String body) throws Exception {
        ResponseEntity<String> response = rest.postForEntity("/api/ask",
                new HttpEntity<>(body, headers(token)), String.class);
        assertEquals(200, response.getStatusCode().value(), response.getBody());
        JsonNode envelope = mapper.readTree(response.getBody());
        assertEquals(0, envelope.get("code").asInt());
        return envelope.get("data");
    }

    private void assertDenied(ResponseEntity<String> response) throws IOException {
        assertEquals(403, response.getStatusCode().value(), response.getBody());
        assertEquals(40301, mapper.readTree(response.getBody()).get("code").asInt());
    }

    private JsonNode loadGoldenResult(String question) throws Exception {
        try (InputStream input = getClass().getClassLoader().getResourceAsStream("golden/ask-payment.json")) {
            assertNotNull(input);
            JsonNode entries = mapper.readTree(input).get("entries");
            for (JsonNode entry : entries) {
                if (question.equals(entry.get("question").asText())) {
                    return entry.get("result");
                }
            }
        }
        throw new IllegalStateException("黄金快照中找不到问题：" + question);
    }

    /** 降级态（DISABLED/FAILED/TIMEOUT/NO_CITATION）：answer 与 local_answer 均与黄金全等。 */
    private void assertGoldenCoreEquals(JsonNode golden, JsonNode actual) {
        assertEquals(golden.get("answer"), actual.get("answer"), "降级态 answer 应为本地摘录");
        assertEquals(golden.get("answer"), actual.get("local_answer"), "local_answer 应始终为本地摘录");
        GoldenAssert.compare(golden, stripDiagnostics(actual),
                "antiCheat4-fallback[" + golden.get("behavior").asText() + "]");
    }

    /** 成功态：local_answer 与本地判定字段均与黄金全等，answer 为通过引用校验的模型文本。 */
    private void assertGoldenSuccess(JsonNode golden, JsonNode actual) {
        assertEquals(STUB_MODEL_ANSWER, actual.get("answer").asText(), "成功态 answer 应为模型文本");
        assertTrue(java.util.regex.Pattern.compile("\\[(\\d+)\\]")
                .matcher(actual.get("answer").asText()).find(), "模型文本必须含合法引用编号");
        assertEquals(golden.get("answer"), actual.get("local_answer"), "local_answer 仍为黄金本地摘录");
        ObjectNode actualCore = stripDiagnostics(actual);
        actualCore.set("answer", actual.get("local_answer"));
        GoldenAssert.compare(golden, actualCore,
                "antiCheat4-success[" + golden.get("behavior").asText() + "]");
    }

    private ObjectNode stripDiagnostics(JsonNode full) {
        ObjectNode copy = (ObjectNode) full.deepCopy();
        copy.remove("route");
        copy.remove("model_status");
        copy.remove("fallback_reason");
        copy.remove("local_answer");
        return copy;
    }
}

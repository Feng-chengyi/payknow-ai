package com.payknow.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payknow.server.config.ModelProxyProperties;
import com.payknow.server.dto.CitationVO;
import com.payknow.server.entity.QaRecordEntity;
import com.payknow.server.mapper.QaRecordMapper;
import com.payknow.server.security.UserPrincipal;
import com.payknow.server.service.ModelProxyService;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3 引用校验与未配置模型降级验收（反作弊 4 的第一态）。
 *
 * <p>覆盖：routeDecision 决策表、buildModelMessages 逐字对齐、usage 估算、
 * 未配置时 route=local / model_status=DISABLED、READONLY 强制 local、
 * 请求体伪造 mode/route 无效、qa_records 落表与 /api/eval/run 零写入。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=jdbc:h2:mem:payknow_citation;DB_CLOSE_DELAY=-1")
class CitationValidationTest {

    private static final String R01_QUESTION = "退票原因代码 R01 是什么意思？应该怎么处置？";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private ModelProxyService modelProxyService;

    @Autowired
    private ModelProxyProperties modelProperties;

    @Autowired
    private QaRecordMapper qaRecordMapper;

    @Test
    void routeDecisionMatchesJsAndReadOnlyIsForcedLocal() {
        assertFalse(modelProperties.isConfigured(), "未配置模型时不得视为 configured");

        ModelProxyProperties configured = new ModelProxyProperties();
        configured.setBaseUrl("http://127.0.0.1:9999");
        configured.setApiKey("test-only-key");
        configured.setModelName("stub-model");
        ModelProxyService decisionService = new ModelProxyService(configured);

        assertEquals("local", decisionService.routeDecision("高置信：直接回答",
                new UserPrincipal("admin", "ADMIN"), "auto").route());
        assertEquals("model", decisionService.routeDecision("中置信：带引用回答，口径不一致时转人工确认",
                new UserPrincipal("admin", "ADMIN"), "auto").route());
        assertEquals("DISABLED", decisionService.routeDecision("中置信：带引用回答，口径不一致时转人工确认",
                new UserPrincipal("readonly", "READONLY"), "model").modelStatus());
        assertEquals("DISABLED", decisionService.routeDecision(null,
                new UserPrincipal("readonly", "READONLY"), "model").modelStatus());

        configured.setRouteMode("local");
        assertEquals("local", decisionService.routeDecision("中置信：带引用回答，口径不一致时转人工确认",
                new UserPrincipal("admin", "ADMIN"), "model").route());
        configured.setRouteMode("model");
        assertEquals("model", decisionService.routeDecision("高置信：直接回答",
                new UserPrincipal("admin", "ADMIN"), "auto").route());

        configured.setRouteMode("invalid");
        assertThrows(IllegalStateException.class, configured::validate);
        configured.setRouteMode("auto");
        configured.setBaseUrl("not-a-url");
        assertThrows(IllegalStateException.class, configured::validate);
    }

    @Test
    void buildModelMessagesAndEstimatedTokensMatchJsExactly() {
        CitationVO citation = new CitationVO();
        citation.setDocument("01-退票处置示例制度.md");
        citation.setClause("2.1");
        citation.setHeadingPath("01-退票处置示例制度.md > 2.1 退票原因代码");
        citation.setText("R01 表示退票原因代码，按流程处置。");

        List<Map<String, String>> messages = modelProxyService.buildModelMessages(R01_QUESTION, List.of(citation));
        assertEquals(2, messages.size());
        assertEquals("system", messages.get(0).get("role"));
        assertTrue(messages.get(0).get("content").startsWith("你是企业知识库助手。只能依据用户给出的检索片段回答"));
        assertEquals("user", messages.get(1).get("role"));
        assertEquals("问题：" + R01_QUESTION + "\n\n检索片段（只能依据这些片段）：\n"
                + "[1] 《01-退票处置示例制度.md》§2.1（01-退票处置示例制度.md > 2.1 退票原因代码）\n"
                + "R01 表示退票原因代码，按流程处置。", messages.get(1).get("content"));
        assertEquals((int) Math.ceil((R01_QUESTION.length() + citation.getText().length() + "结论 [1]".length()) / 1.5),
                modelProxyService.estimatedTokens(R01_QUESTION, List.of(citation), "结论 [1]"));
    }

    @Test
    void unconfiguredModelStillMatchesGoldenAndPersistsQaRecord() throws Exception {
        String adminToken = login("admin", TestSecurityInitializer.adminPassword());
        String readonlyToken = login("readonly", TestSecurityInitializer.readonlyPassword());

        JsonNode golden = loadGoldenResult(R01_QUESTION);
        int before = qaRecordMapper.countAll();

        // 未配置态：ADMIN 正常提问，仅 route/model_status/fallback_reason 可变
        JsonNode actual = ask(adminToken, "{\"question\":" + mapper.writeValueAsString(R01_QUESTION) + "}");
        assertEquals("local", actual.get("route").asText());
        assertEquals("DISABLED", actual.get("model_status").asText());
        assertGoldenCoreEquals(golden, actual);
        assertEquals(before + 1, qaRecordMapper.countAll());
        QaRecordEntity record = qaRecordMapper.findRecent(1).get(0);
        assertEquals("local", record.getRoute());
        assertEquals("DISABLED", record.getModelStatus());
        assertEquals("admin", record.getUserId());
        assertEquals("ADMIN", record.getRole());
        assertEquals(R01_QUESTION, record.getQuestion());
        assertNotNull(record.getEstimatedTokens());
        assertTrue(record.getEstimatedTokens() > 0);
        assertNull(record.getTotalTokens(), "估算 tokens 与真实 usage 分列，不混填");
        assertNotNull(record.getCitationsJson());

        // READONLY 强制 local 且请求体伪造 mode/route 无效
        String forgedBody = "{\"question\":" + mapper.writeValueAsString(R01_QUESTION)
                + ",\"mode\":\"model\",\"route\":\"model\",\"role\":\"ADMIN\"}";
        JsonNode roActual = ask(readonlyToken, forgedBody);
        assertEquals("local", roActual.get("route").asText());
        assertEquals("DISABLED", roActual.get("model_status").asText());
        assertGoldenCoreEquals(golden, roActual);
        QaRecordEntity roRecord = qaRecordMapper.findRecent(1).get(0);
        assertEquals("READONLY", roRecord.getRole());
        assertEquals("readonly", roRecord.getUserId());

        // /api/eval/run 绝不写 qa_records
        int beforeEval = qaRecordMapper.countAll();
        ResponseEntity<String> evalResponse = rest.exchange("/api/eval/run", HttpMethod.POST,
                new HttpEntity<>("{}", headers(adminToken)), String.class);
        assertEquals(200, evalResponse.getStatusCode().value());
        assertEquals(45, mapper.readTree(evalResponse.getBody()).get("data").get("summary").get("passed").asInt());
        assertEquals(beforeEval, qaRecordMapper.countAll(), "评测运行不得写 qa_records");
    }

    private String login(String username, String password) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":"
                + mapper.writeValueAsString(password) + "}";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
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

    private JsonNode ask(String token, String body) throws Exception {
        ResponseEntity<String> response = rest.postForEntity("/api/ask",
                new HttpEntity<>(body, headers(token)), String.class);
        assertEquals(200, response.getStatusCode().value(), response.getBody());
        JsonNode envelope = mapper.readTree(response.getBody());
        assertEquals(0, envelope.get("code").asInt());
        return envelope.get("data");
    }

    private JsonNode loadGoldenResult(String question) throws Exception {
        JsonNode entries = mapper.readTree(getClass().getClassLoader()
                .getResourceAsStream("golden/ask-payment.json")).get("entries");
        for (JsonNode entry : entries) {
            if (question.equals(entry.get("question").asText())) {
                return entry.get("result");
            }
        }
        throw new IllegalStateException("黄金快照中找不到问题：" + question);
    }

    /** 未配置态：answer 与 local_answer 均与黄金全等，仅剔除模型诊断字段后严格零容差。 */
    private void assertGoldenCoreEquals(JsonNode golden, JsonNode actual) {
        if (actual.has("local_answer")) {
            assertEquals(golden.get("answer"), actual.get("local_answer"));
            assertEquals(golden.get("answer"), actual.get("answer"));
        } else {
            assertEquals(golden.get("answer"), actual.get("answer"));
        }
        com.fasterxml.jackson.databind.node.ObjectNode copy =
                (com.fasterxml.jackson.databind.node.ObjectNode) actual.deepCopy();
        copy.remove("route");
        copy.remove("model_status");
        copy.remove("fallback_reason");
        copy.remove("local_answer");
        GoldenAssert.compare(golden, copy, "antiCheat4[" + golden.get("behavior").asText() + "]");
    }
}

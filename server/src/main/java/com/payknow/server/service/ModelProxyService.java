package com.payknow.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payknow.server.config.ModelProxyProperties;
import com.payknow.server.dto.CitationVO;
import com.payknow.server.security.UserPrincipal;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模型代理与引用校验，与 web/app.js:299-305、423-438、495-514 逐字对齐。
 *
 * <p>安全边界：出站 prompt 只包含当前角色快照的检索片段，绝不把 ADMIN_ONLY 内容发往外部模型；
 * READONLY 强制 local；请求体中的 mode/route 字段一律忽略，路由模式只认服务端环境变量。
 * API Key 只写入出站 Authorization 头，绝不出现在日志、异常或返回值中。
 */
@Service
public class ModelProxyService {

    /** 与 JS callModel 中的 /\[(\d+)\]/ 完全一致。 */
    private static final Pattern CITATION_MARKER = Pattern.compile("\\[(\\d+)\\]");
    private static final String SYSTEM_PROMPT =
            "你是企业知识库助手。只能依据用户给出的检索片段回答，禁止使用片段之外的知识，禁止编造制度、数字或处置结论。"
                    + "每个关键结论后必须标注引用编号，如 [1]。若片段不足以回答，直接回复：知识库依据不足，建议转人工。"
                    + "按「结论 / 依据 / 下一步」三段输出，简洁、口语化但专业。";

    private final ModelProxyProperties properties;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ModelProxyService(ModelProxyProperties properties) {
        this.properties = properties;
        this.properties.validate();
    }

    /** 路由决策：仅对 behavior=answer 调用，handoff / clarify 绝不进入本方法。 */
    public RouteDecision routeDecision(String tier, UserPrincipal user, String requestMode) {
        if (user != null && user.isReadOnly()) {
            return new RouteDecision("local", "DISABLED", null, "只读角色禁止选择模型");
        }
        String mode = properties.getRouteMode();
        boolean configured = properties.isConfigured();
        if (!configured) {
            return new RouteDecision("local", "DISABLED", "未配置模型，本地摘录", "未配置模型");
        }
        if ("local".equals(mode)) {
            return new RouteDecision("local", "DISABLED", "路由策略：始终本地摘录", "路由策略：始终本地摘录");
        }
        if ("model".equals(mode)) {
            return new RouteDecision("model", "NOT_CALLED", null, "路由策略：始终模型生成");
        }
        if (tier != null && tier.startsWith("高")) {
            return new RouteDecision("local", "NOT_CALLED",
                    "高置信，本地摘录足够，省模型成本", "高置信，本地摘录足够，省模型成本");
        }
        return new RouteDecision("model", "NOT_CALLED", null, "中置信，路由模型生成并校验引用");
    }

    /** 与 JS buildModelMessages 逐字一致，sources 使用传入的当前角色引用列表。 */
    public List<Map<String, String>> buildModelMessages(String question, List<CitationVO> citations) {
        StringBuilder sources = new StringBuilder();
        for (int i = 0; i < citations.size(); i++) {
            if (i > 0) {
                sources.append("\n\n");
            }
            CitationVO citation = citations.get(i);
            sources.append("[").append(i + 1).append("] 《").append(citation.getDocument())
                    .append("》§").append(citation.getClause())
                    .append("（").append(citation.getHeadingPath()).append("）\n")
                    .append(citation.getText());
        }
        return List.of(
                Map.of("role", "system", "content", SYSTEM_PROMPT),
                Map.of("role", "user", "content",
                        "问题：" + question + "\n\n检索片段（只能依据这些片段）：\n" + sources));
    }

    /**
     * 调用模型并校验引用编号；任何失败都返回对应 status 与中文 fallback_reason，由调用方降级本地摘录。
     *
     * @param question  用户问题
     * @param citations 当前角色快照产生的引用（即允许发往模型的全部片段）
     * @return 模型调用结果与用量
     */
    public ModelCallResult callModel(String question, List<CitationVO> citations) {
        long started = System.nanoTime();
        String url = normalizeBaseUrl(properties.getBaseUrl());
        try {
            Map<String, Object> requestBody = new LinkedHashMap<>();
            requestBody.put("model", properties.getModelName());
            requestBody.put("temperature", 0);
            requestBody.put("messages", buildModelMessages(question, citations));

            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(properties.getTimeoutMs()))
                    .build();
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(properties.getTimeoutMs()))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + properties.getApiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(requestBody), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long durationMs = elapsedMillis(started);
            if (response.statusCode() != 200) {
                return ModelCallResult.failed(friendlyApiError(response.statusCode()), durationMs);
            }

            JsonNode body = objectMapper.readTree(response.body());
            JsonNode contentNode = body.path("choices").path(0).path("message").path("content");
            String text = contentNode.isTextual() ? contentNode.asText() : "";
            if (text.isBlank()) {
                return ModelCallResult.failed("模型返回为空，已降级为本地抽取式回答。", durationMs);
            }
            if (!hasValidCitation(text, citations.size())) {
                return ModelCallResult.noCitation("模型回答没标引用编号，按规矩扔掉了，上面是本地摘录。", durationMs);
            }

            JsonNode usage = body.path("usage");
            Integer promptTokens = intOrNull(usage, "prompt_tokens");
            Integer completionTokens = intOrNull(usage, "completion_tokens");
            Integer totalTokens = intOrNull(usage, "total_tokens");
            return ModelCallResult.success(text.trim(), durationMs,
                    promptTokens, completionTokens, totalTokens);
        } catch (java.net.http.HttpTimeoutException e) {
            return ModelCallResult.timeout(friendlyTimeout(), elapsedMillis(started));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ModelCallResult.timeout(friendlyTimeout(), elapsedMillis(started));
        } catch (IOException e) {
            return ModelCallResult.failed(friendlyApiError(0), elapsedMillis(started));
        } catch (Exception e) {
            return ModelCallResult.failed("模型响应解析失败，已降级为本地抽取式回答。", elapsedMillis(started));
        }
    }

    /** JS usage 估算：ceil((question.length + Σcitation.text.length + answer.length) / 1.5)。 */
    public int estimatedTokens(String question, List<CitationVO> citations, String answer) {
        int chars = question == null ? 0 : question.length();
        if (citations != null) {
            for (CitationVO citation : citations) {
                chars += citation.getText() == null ? 0 : citation.getText().length();
            }
        }
        chars += answer == null ? 0 : answer.length();
        return (int) Math.ceil(chars / 1.5);
    }

    private String normalizeBaseUrl(String baseUrl) {
        String trimmed = baseUrl == null ? "" : baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.endsWith("/chat/completions") ? trimmed : trimmed + "/chat/completions";
    }

    /** 与 JS callModel 的引用校验一致：存在 1 <= n <= citations.size() 的 [n]。 */
    private boolean hasValidCitation(String text, int citationCount) {
        Matcher matcher = CITATION_MARKER.matcher(text);
        while (matcher.find()) {
            int n = Integer.parseInt(matcher.group(1));
            if (n >= 1 && n <= citationCount) {
                return true;
            }
        }
        return false;
    }

    /** 与 JS friendlyApiError 逐字对齐，仅超时秒数按配置动态显示。 */
    private String friendlyTimeout() {
        long seconds = Math.max(1, properties.getTimeoutMs() / 1000);
        return "API 调用超时（" + seconds + " 秒未响应），已降级为本地抽取式回答。可检查网络或换一个模型再试。";
    }

    /** 与 JS friendlyApiError 逐字对齐。 */
    private String friendlyApiError(int status) {
        if (status == 401 || status == 403) {
            return "API 密钥无效或无权限（HTTP " + status + "），已降级为本地抽取式回答。请核对密钥与模型开通情况。";
        }
        if (status == 404) {
            return "接口地址或模型不存在（HTTP 404），已降级为本地抽取式回答。请核对 Base URL 与模型名拼写。";
        }
        if (status == 429) {
            return "API 限流或额度不足（HTTP 429），已降级为本地抽取式回答。请稍后再试或检查账号额度。";
        }
        if (status > 0) {
            return "API 调用失败（HTTP " + status + "），已降级为本地抽取式回答。";
        }
        return "无法连接 API（网络错误或服务商未允许浏览器跨域直连），已降级为本地抽取式回答。";
    }

    private Integer intOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isNumber() ? value.asInt() : null;
    }

    private long elapsedMillis(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }

    /** 路由决策结果。 */
    public record RouteDecision(String route, String modelStatus, String fallbackReason, String routeReason) {
    }

    /** 模型调用结果；answer 为 null 表示必须降级为本地摘录。 */
    public record ModelCallResult(String answer,
                                  String modelStatus,
                                  String fallbackReason,
                                  Integer promptTokens,
                                  Integer completionTokens,
                                  Integer totalTokens,
                                  long durationMs) {

        public static ModelCallResult success(String answer, long durationMs,
                                              Integer promptTokens, Integer completionTokens, Integer totalTokens) {
            return new ModelCallResult(answer, "SUCCESS", null,
                    promptTokens, completionTokens, totalTokens, durationMs);
        }

        public static ModelCallResult noCitation(String reason, long durationMs) {
            return new ModelCallResult(null, "NO_CITATION", reason, null, null, null, durationMs);
        }

        public static ModelCallResult timeout(String reason, long durationMs) {
            return new ModelCallResult(null, "TIMEOUT", reason, null, null, null, durationMs);
        }

        public static ModelCallResult failed(String reason, long durationMs) {
            return new ModelCallResult(null, "FAILED", reason, null, null, null, durationMs);
        }
    }
}

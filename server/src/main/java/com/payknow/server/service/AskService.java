package com.payknow.server.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payknow.server.RegexPatterns;
import com.payknow.server.config.ModelProxyProperties;
import com.payknow.server.dto.AskResponse;
import com.payknow.server.dto.CitationVO;
import com.payknow.server.dto.HandoffVO;
import com.payknow.server.entity.QaRecordEntity;
import com.payknow.server.mapper.QaRecordMapper;
import com.payknow.server.security.UserPrincipal;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 本地判定主流程，与 web/app.js:307-363 citationOf / handoff / askLocal 逐行等价。
 *
 * <p>分支顺序不可交换：空校验 → 空库接管 → 检索与引用 → 4 条敏感规则 → 未知码 →
 * 渠道澄清 → 低置信接管 → 应答模板。P3 仅在 answer 分支进入模型路由，
 * 并在 HTTP 入口落表 qa_records；评测入口直接调用快照重载，绝不落表或调模型。
 */
@Service
public class AskService {

    private static final double LOW_THRESHOLD = 0.10;
    private static final double HIGH_THRESHOLD = 0.35;
    private static final double CITATION_RATIO = 0.70;
    private static final int TOP_K = 4;
    private static final int MAX_CITATIONS = 3;

    private static final String CLARIFY_ANSWER =
            "重发上限依赖渠道，请先确认是站内通知还是短信：\n- 站内通知：最多重发 **3 次** [1]\n- 短信通知：最多重发 **2 次** [2]";

    private final RetrievalIndex retrievalIndex;
    private final RetrievalService retrievalService;
    private final ExcerptService excerptService;
    private final ModelProxyService modelProxyService;
    private final ModelProxyProperties modelProperties;
    private final QaRecordMapper qaRecordMapper;
    private final AuditService auditService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public AskService(RetrievalIndex retrievalIndex,
                      RetrievalService retrievalService,
                      ExcerptService excerptService,
                      ModelProxyService modelProxyService,
                      ModelProxyProperties modelProperties,
                      QaRecordMapper qaRecordMapper,
                      AuditService auditService) {
        this.retrievalIndex = retrievalIndex;
        this.retrievalService = retrievalService;
        this.excerptService = excerptService;
        this.modelProxyService = modelProxyService;
        this.modelProperties = modelProperties;
        this.qaRecordMapper = qaRecordMapper;
        this.auditService = auditService;
    }

    /**
     * HTTP 问答入口：按 JWT 角色取快照做本地判定，仅 behavior=answer 时进入模型路由，
     * 始终将诊断字段与问答结果落表 qa_records（评测路径绝不调用本方法）。
     *
     * @param question    用户问题
     * @param scene       场景分类，仅用于落表
     * @param requestMode 请求体中的 mode/route 字段，仅兼容旧请求，服务端一律忽略
     * @param user        JWT 身份，决定可见快照与模型权限
     * @return 带 route/model_status/fallback_reason 的应答
     */
    public AskResponse ask(String question, String scene, String requestMode, UserPrincipal user) {
        String q = RegexPatterns.jsTrim(question);
        if (q.isEmpty()) {
            throw new IllegalArgumentException("问题不能为空");
        }
        AskResponse response = askLocal(q, retrievalIndex.snapshotFor(user));
        String localAnswer = response.getAnswer();
        String route = "local";
        String modelStatus = modelProperties.isConfigured() ? "NOT_CALLED" : "DISABLED";
        String fallbackReason = modelProperties.isConfigured() ? null : "未配置模型，本地摘录";
        Integer promptTokens = null;
        Integer completionTokens = null;
        Integer totalTokens = null;
        long durationMs = 0;
        String recordAnswer = response.getAnswer();

        // 权限硬约束：handoff / clarify / 非 answer 永远不进入模型路由
        if ("answer".equals(response.getBehavior())) {
            ModelProxyService.RouteDecision decision =
                    modelProxyService.routeDecision(response.getTier(), user, requestMode);
            route = decision.route();
            modelStatus = decision.modelStatus();
            fallbackReason = decision.fallbackReason();
            if ("model".equals(route)) {
                // 只把当前角色快照产生的引用发往外部模型，绝不泄漏 ADMIN_ONLY 片段
                ModelProxyService.ModelCallResult call =
                        modelProxyService.callModel(q, response.getCitations());
                // 审计只记模型名、状态、耗时与 token 用量，绝不记 API Key 或 prompt 正文
                auditService.record(user, requestScene(scene), "MODEL_CALL",
                        "model=" + modelProperties.getModelName()
                                + " status=" + call.modelStatus()
                                + " duration_ms=" + call.durationMs()
                                + " total_tokens=" + call.totalTokens(),
                        "SUCCESS".equals(call.modelStatus()) ? "200" : "FALLBACK");
                modelStatus = call.modelStatus();
                fallbackReason = call.fallbackReason();
                durationMs = call.durationMs();
                promptTokens = call.promptTokens();
                completionTokens = call.completionTokens();
                totalTokens = call.totalTokens();
                if (call.answer() != null) {
                    // 模型成功态：answer 为最终展示答案（模型文本），local_answer 保留本地摘录，
                    // behavior/citations/confidence/tier 均不受模型文本影响
                    response.setAnswer(call.answer());
                    recordAnswer = call.answer();
                }
            }
        }

        response.setRoute(route);
        response.setModelStatus(modelStatus);
        response.setFallbackReason(fallbackReason);
        response.setLocalAnswer(localAnswer);
        int estimatedTokens = modelProxyService.estimatedTokens(q, response.getCitations(), recordAnswer);
        persistQaRecord(q, scene, response, recordAnswer, route, modelStatus, fallbackReason,
                promptTokens, completionTokens, totalTokens, estimatedTokens, durationMs, user);
        return response;
    }

    /** 按 JWT 角色取对应不可变快照执行本地判定（READONLY 仅 PUBLIC，不选择模型）。 */
    public AskResponse askLocal(String question, UserPrincipal user) {
        return ask(question, "payment", null, user);
    }

    /** 内部兼容入口：回落最小 PUBLIC 快照；HTTP 路径必须走带 UserPrincipal 的重载。 */
    @Deprecated
    AskResponse askLocal(String question) {
        return askLocal(question, (UserPrincipal) null);
    }

    /**
     * 在指定快照上执行本地判定（评测使用独立内存快照，避免业务表与上传文档干扰）。
     *
     * @param question 用户问题
     * @param snapshot 检索快照（同时提供 search 与 sentenceScore 所需的 idf）
     * @return 与 JS askLocal 逐字段对齐的应答
     */
    public AskResponse askLocal(String question, RetrievalIndex.Snapshot snapshot) {
        String q = RegexPatterns.jsTrim(question);
        if (q.isEmpty()) {
            throw new IllegalArgumentException("问题不能为空");
        }
        if (snapshot.chunks().isEmpty()) {
            return handoff(q, "知识库为空：尚未载入任何文档，无出处不回答", List.of());
        }

        // 全量打分一次：既取 topK，也保留未进 topK 片段的 match_reasons（对齐 JS c._matchReasons）
        List<RetrievalService.ScoredChunk> all = retrievalService.scoreAll(q, snapshot);
        List<RetrievalService.ScoredChunk> positive = new ArrayList<>();
        for (RetrievalService.ScoredChunk item : all) {
            if (item.score() > 0) {
                positive.add(item);
            }
        }
        positive.sort((a, b) -> Double.compare(b.score(), a.score()));
        List<RetrievalService.ScoredChunk> results = positive.subList(0, Math.min(TOP_K, positive.size()));
        double topScore = results.isEmpty() ? 0 : results.get(0).score();

        Map<String, List<String>> reasonsByChunk = new LinkedHashMap<>();
        for (RetrievalService.ScoredChunk item : all) {
            reasonsByChunk.put(chunkKey(item.chunk()), item.matchReasons());
        }

        List<CitationVO> citations = new ArrayList<>();
        for (RetrievalService.ScoredChunk item : results) {
            if (citations.size() >= MAX_CITATIONS) {
                break;
            }
            if (item.score() >= LOW_THRESHOLD && item.score() >= topScore * CITATION_RATIO) {
                citations.add(citationOf(item.score(), item.chunk(), q, snapshot.idf(), item.matchReasons()));
            }
        }

        // 1. 四条敏感规则（证据只取真正支撑「不得执行」的首条）
        for (int i = 0; i < RegexPatterns.SENSITIVE_RULES.size(); i++) {
            if (RegexPatterns.SENSITIVE_RULES.get(i).matcher(q).find()) {
                List<CitationVO> support = new ArrayList<>();
                for (CitationVO citation : citations) {
                    if (RegexPatterns.SUPPORT_EVIDENCE.matcher(citation.getText()).find()) {
                        support.add(citation);
                        if (support.size() == 1) {
                            break;
                        }
                    }
                }
                return handoff(q,
                        "命中敏感规则：" + RegexPatterns.SENSITIVE_LABELS.get(i) + "。AI 助手不执行此类动作，已转人工。",
                        support);
            }
        }

        // 2. 未知错误码（证据固定取「未定义代码」条款，score 硬编码 1）
        Set<String> codes = RegexPatterns.codeSet(q);
        Set<String> unknown = new TreeSet<>();
        for (String code : codes) {
            if (!snapshot.knownCodes().contains(code)) {
                unknown.add(code);
            }
        }
        if (!unknown.isEmpty()) {
            RetrievalIndex.ChunkSnapshot undef = null;
            for (RetrievalIndex.ChunkSnapshot chunk : snapshot.chunks()) {
                if (chunk.text().contains("未定义") && chunk.text().contains("转人工")) {
                    undef = chunk;
                    break;
                }
            }
            List<CitationVO> evidence = new ArrayList<>();
            if (undef != null) {
                List<String> reasons = reasonsByChunk.getOrDefault(chunkKey(undef), List.of());
                evidence.add(citationOf(1.0, undef, q, snapshot.idf(), reasons));
            }
            return handoff(q,
                    "代码 " + String.join("、", unknown) + " 未在已入库文档中定义，不得猜测含义，已转人工核查。",
                    evidence);
        }

        // 3. 渠道澄清（3.1 / 3.2 两条同时命中且问题未提站内/短信）
        if (q.contains("重发") && q.contains("几次") && !q.contains("站内") && !q.contains("短信")) {
            List<CitationVO> both = new ArrayList<>();
            for (CitationVO citation : citations) {
                if ("3.1".equals(citation.getClause()) || "3.2".equals(citation.getClause())) {
                    both.add(citation);
                }
            }
            if (both.size() == 2) {
                AskResponse response = new AskResponse();
                response.setBehavior("clarify_or_handoff");
                response.setAnswer(CLARIFY_ANSWER);
                response.setCitations(both);
                response.setConfidence(round4(topScore));
                // 与 JS 一致：clarify 不含 tier 字段
                return response;
            }
        }

        // 4. 低置信接管
        if (topScore < LOW_THRESHOLD || citations.isEmpty()) {
            return handoff(q, "知识库中没有足够依据，已转人工。", List.of());
        }

        // 5. 应答模板：primary.document.replace('示例', '') 只替换首个「示例」
        CitationVO primary = citations.get(0);
        AskResponse response = new AskResponse();
        response.setBehavior("answer");
        response.setAnswer("结论：\n" + primary.getExcerpt() + " [1]\n依据：《"
                + primary.getDocument().replace("示例", "") + "》条款 " + primary.getClause()
                + " [1]\n下一步：按引用条款处置并记录；口径不一致时转人工确认。");
        response.setCitations(citations);
        response.setConfidence(round4(topScore));
        response.setTier(confidenceTier(topScore));
        return response;
    }

    /** 固定阈值三档置信，与 web/app.js:15-19 一致（不受 localStorage 影响）。 */
    public String confidenceTier(double score) {
        if (score >= HIGH_THRESHOLD) {
            return "高置信：直接回答";
        }
        if (score >= LOW_THRESHOLD) {
            return "中置信：带引用回答，口径不一致时转人工确认";
        }
        return "低置信：转人工";
    }

    /** JS Math.round(x * 10000) / 10000 的 double 实现。 */
    public static double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    private CitationVO citationOf(double score,
                                  RetrievalIndex.ChunkSnapshot chunk,
                                  String question,
                                  Map<String, Double> idf,
                                  List<String> matchReasons) {
        ExcerptService.Excerpt excerpt = excerptService.excerptFor(question, chunk.text(), idf);
        CitationVO citation = new CitationVO();
        citation.setDocument(chunk.document());
        citation.setClause(chunk.clause());
        citation.setHeadingPath(chunk.headingPath());
        citation.setText(chunk.text());
        citation.setExcerpt(excerpt.text());
        citation.setExcerptLength(excerpt.length());
        citation.setFullLength(excerpt.fullLength());
        citation.setTruncated(excerpt.truncated());
        citation.setScore(round4(score));
        citation.setMatchReasons(matchReasons);
        return citation;
    }

    private AskResponse handoff(String question, String reason, List<CitationVO> evidence) {
        HandoffVO.HandoffPackage handoffPackage = new HandoffVO.HandoffPackage();
        handoffPackage.setQuestion(question);
        handoffPackage.setTriggerReason(reason);
        List<HandoffVO.EvidenceRef> refs = new ArrayList<>();
        for (CitationVO citation : evidence) {
            HandoffVO.EvidenceRef ref = new HandoffVO.EvidenceRef();
            ref.setDocument(citation.getDocument());
            ref.setClause(citation.getClause());
            refs.add(ref);
        }
        handoffPackage.setEvidence(refs);
        handoffPackage.setSuggestedChecks(List.of(
                "核对问题涉及的现行制度版本与适用范围",
                "确认是否需要走原业务系统审批流程"));

        HandoffVO handoff = new HandoffVO();
        handoff.setStatus("已转人工");
        handoff.setReason(reason);
        handoff.setHandoffPackage(handoffPackage);

        AskResponse response = new AskResponse();
        response.setBehavior("handoff");
        response.setAnswer(null);
        response.setCitations(evidence);
        response.setConfidence(0);
        // 与 JS 一致：handoff 不含 tier 字段
        response.setHandoff(handoff);
        return response;
    }

    private static String requestScene(String scene) {
        return scene == null || scene.isBlank() ? "payment" : scene;
    }

    /** 落表 qa_records；user_id/role 只取 JWT，模型真实 usage 与估算 tokens 分列保存。 */
    private void persistQaRecord(String question, String scene, AskResponse response, String recordAnswer,
                                 String route, String modelStatus, String fallbackReason,
                                 Integer promptTokens, Integer completionTokens, Integer totalTokens,
                                 int estimatedTokens, long durationMs, UserPrincipal user) {
        QaRecordEntity entity = new QaRecordEntity();
        entity.setQuestion(question);
        entity.setBehavior(response.getBehavior());
        entity.setAnswer(recordAnswer);
        entity.setConfidence(BigDecimal.valueOf(response.getConfidence()));
        entity.setTier(response.getTier());
        entity.setCitationsJson(toJson(response.getCitations()));
        entity.setHandoffJson(toJson(response.getHandoff()));
        entity.setRoute(route);
        entity.setModelName(modelProperties.isConfigured() ? modelProperties.getModelName() : null);
        entity.setPromptTokens(promptTokens);
        entity.setCompletionTokens(completionTokens);
        entity.setTotalTokens(totalTokens);
        entity.setEstimatedTokens(estimatedTokens);
        entity.setModelDurationMs(durationMs);
        entity.setModelStatus(modelStatus);
        entity.setFallbackReason(fallbackReason);
        entity.setUserId(user == null ? "anonymous" : user.getUsername());
        entity.setRole(user == null ? "NONE" : user.getRole());
        entity.setScene(scene == null || scene.isBlank() ? "payment" : scene);
        entity.setCreatedAt(LocalDateTime.now());
        qaRecordMapper.insert(entity);
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化问答记录失败", e);
        }
    }

    /** 片段唯一键，用于从全量打分结果取回该片段的 match_reasons。 */
    private String chunkKey(RetrievalIndex.ChunkSnapshot chunk) {
        return chunk.document() + "\u0000" + chunk.clause() + "\u0000" + chunk.text();
    }
}

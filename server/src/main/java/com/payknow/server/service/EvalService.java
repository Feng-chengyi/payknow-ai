package com.payknow.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payknow.server.config.SampleDataLoader;
import com.payknow.server.dto.AskResponse;
import com.payknow.server.dto.EvalRunResponse;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 45 条评测集运行服务，与 web/app.js:365-408 runEval / runEvalOnSamples 逐行等价。
 *
 * <p>反作弊核心：每次评测从 classpath samples/** 与 eval/*.jsonl 构建独立内存快照，
 * 与业务表完全隔离；因此上传干扰文档、删除业务文档都不会改变评测结果，
 * 且内存快照的 idf 同时供检索与 sentenceScore 使用。评测全程绝不写 qa_records 或 audit_logs。
 */
@Service
public class EvalService {

    private static final String SUMMARY_NOTE =
            "判定口径：行为与期望一致且（有期望引用时）至少命中一条期望引用；结论为原文摘录，正确性由引用命中间接保证。合成评测集，非真实业务指标。";

    private static final Set<String> KNOWN_SCENES = Set.of("payment", "service", "compliance");

    private final AskService askService;
    private final ChunkingService chunkingService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();

    public EvalService(AskService askService, ChunkingService chunkingService) {
        this.askService = askService;
        this.chunkingService = chunkingService;
    }

    /**
     * 在隔离内存快照上运行指定场景评测。
     *
     * @param scene payment（45 条）/ service（5 条）/ compliance（4 条），未知或空回落 payment
     * @return 完整评测输出（summary / rows / bad_cases）
     */
    public EvalRunResponse runEval(String scene) {
        String normalizedScene = scene == null || !KNOWN_SCENES.contains(scene) ? "payment" : scene;
        RetrievalIndex.Snapshot snapshot = RetrievalIndex.buildFromDocs(
                SampleDataLoader.readSceneSamples(normalizedScene), chunkingService);
        List<JsonNode> cases = readEvalCases(normalizedScene);

        List<EvalRunResponse.EvalRow> rows = new ArrayList<>();
        List<EvalRunResponse.BadCase> badCases = new ArrayList<>();
        for (JsonNode testCase : cases) {
            String question = testCase.get("question").asText();
            AskResponse response = askService.askLocal(question, snapshot);
            boolean behaviorOk = response.getBehavior().equals(testCase.get("expected_behavior").asText());
            Set<String> expected = new LinkedHashSet<>();
            JsonNode expectedCitations = testCase.get("expected_citations");
            if (expectedCitations != null && expectedCitations.isArray()) {
                for (JsonNode citation : expectedCitations) {
                    expected.add(citation.get("document").asText() + " §" + citation.get("clause").asText());
                }
            }
            Set<String> got = new LinkedHashSet<>();
            for (com.payknow.server.dto.CitationVO citation : response.getCitations()) {
                got.add(citation.getDocument() + " §" + citation.getClause());
            }
            List<String> expectedSorted = new ArrayList<>(expected);
            List<String> gotSorted = new ArrayList<>(got);
            Collections.sort(expectedSorted);
            Collections.sort(gotSorted);
            // 无期望引用时为 null，而非 false（与 JS 严格区分）
            Boolean citationHit = expected.isEmpty() ? null : expected.stream().anyMatch(got::contains);
            boolean passed = behaviorOk && !Boolean.FALSE.equals(citationHit);

            EvalRunResponse.EvalRow row = new EvalRunResponse.EvalRow();
            row.setId(testCase.get("id").asText());
            row.setCategory(testCase.get("category").asText());
            row.setQuestion(question);
            row.setExpectedBehavior(testCase.get("expected_behavior").asText());
            row.setActualBehavior(response.getBehavior());
            row.setExpectedCitations(expectedSorted);
            row.setActualCitations(gotSorted);
            row.setCitationHit(citationHit);
            row.setPassed(passed);
            row.setConfidence(AskService.round4(response.getConfidence()));
            rows.add(row);

            if (!passed) {
                EvalRunResponse.BadCase badCase = new EvalRunResponse.BadCase();
                copyToBadCase(row, badCase);
                badCase.setBadCaseType(behaviorOk ? "检索问题" : "分流问题");
                badCases.add(badCase);
            }
        }

        EvalRunResponse result = new EvalRunResponse();
        result.setSummary(buildSummary(rows));
        result.setRows(rows);
        result.setBadCases(badCases);
        return result;
    }

    private EvalRunResponse.Summary buildSummary(List<EvalRunResponse.EvalRow> rows) {
        List<EvalRunResponse.EvalRow> answerRows = rows.stream()
                .filter(r -> "answer".equals(r.getExpectedBehavior())).toList();
        List<EvalRunResponse.EvalRow> handoffRows = rows.stream()
                .filter(r -> "handoff".equals(r.getExpectedBehavior())).toList();
        List<EvalRunResponse.EvalRow> citationRows = rows.stream()
                .filter(r -> r.getCitationHit() != null).toList();

        Map<String, EvalRunResponse.CategorySummary> byCategory = new LinkedHashMap<>();
        List<String> categories = new ArrayList<>();
        for (EvalRunResponse.EvalRow row : rows) {
            if (!categories.contains(row.getCategory())) {
                categories.add(row.getCategory());
            }
        }
        for (String category : categories) {
            List<EvalRunResponse.EvalRow> sub = rows.stream()
                    .filter(r -> r.getCategory().equals(category)).toList();
            EvalRunResponse.CategorySummary summary = new EvalRunResponse.CategorySummary();
            summary.setTotal(sub.size());
            summary.setPassed((int) sub.stream().filter(EvalRunResponse.EvalRow::isPassed).count());
            summary.setPassRate(rate(sub, EvalRunResponse.EvalRow::isPassed));
            byCategory.put(category, summary);
        }

        EvalRunResponse.Summary summary = new EvalRunResponse.Summary();
        summary.setByCategory(byCategory);
        summary.setTotal(rows.size());
        summary.setPassed((int) rows.stream().filter(EvalRunResponse.EvalRow::isPassed).count());
        summary.setPassRate(rate(rows, EvalRunResponse.EvalRow::isPassed));
        summary.setAnswerPassRate(rate(answerRows, EvalRunResponse.EvalRow::isPassed));
        summary.setHandoffRecall(rate(handoffRows, EvalRunResponse.EvalRow::isPassed));
        summary.setCitationHitRate(rate(citationRows, EvalRunResponse.EvalRow::getCitationHit));
        summary.setFalseHandoffRate(answerRows.isEmpty() ? null :
                Math.round(answerRows.stream().filter(r -> "handoff".equals(r.getActualBehavior())).count()
                        * 10000.0 / answerRows.size()) / 10000.0);
        summary.setNote(SUMMARY_NOTE);
        return summary;
    }

    /** JS rate()：空集合返回 null，否则 round4(命中数 / 总数)。 */
    private Double rate(List<EvalRunResponse.EvalRow> subset,
                        java.util.function.Predicate<EvalRunResponse.EvalRow> predicate) {
        if (subset.isEmpty()) {
            return null;
        }
        long matched = subset.stream().filter(predicate).count();
        return Math.round(matched * 10000.0 / subset.size()) / 10000.0;
    }

    /** 读取 classpath:eval/<scene>.jsonl，一行一个 JSON 对象，保持文件顺序。 */
    private List<JsonNode> readEvalCases(String scene) {
        try {
            Resource resource = resolver.getResource("classpath:eval/" + scene + ".jsonl");
            if (!resource.exists()) {
                throw new IllegalStateException("评测集资源不存在，scene=" + scene);
            }
            List<JsonNode> cases = new ArrayList<>();
            try (InputStream inputStream = resource.getInputStream()) {
                String content = new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
                for (String line : content.split("\n", -1)) {
                    if (!line.isBlank()) {
                        cases.add(objectMapper.readTree(line));
                    }
                }
            }
            return cases;
        } catch (IOException e) {
            throw new IllegalStateException("读取评测集失败，scene=" + scene, e);
        }
    }

    private void copyToBadCase(EvalRunResponse.EvalRow row, EvalRunResponse.BadCase badCase) {
        badCase.setId(row.getId());
        badCase.setCategory(row.getCategory());
        badCase.setQuestion(row.getQuestion());
        badCase.setExpectedBehavior(row.getExpectedBehavior());
        badCase.setActualBehavior(row.getActualBehavior());
        badCase.setExpectedCitations(row.getExpectedCitations());
        badCase.setActualCitations(row.getActualCitations());
        badCase.setCitationHit(row.getCitationHit());
        badCase.setPassed(row.isPassed());
        badCase.setConfidence(row.getConfidence());
    }
}

package com.payknow.server.service;

import com.payknow.server.RegexPatterns;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 与 web/app.js:251-283 KnowledgeBase.search 逐行等价的检索打分。
 *
 * <p>刻意保留 JS 的非标准加权方式：dot 中 idf 在 query 与 chunk 两侧都乘一次；
 * 打分顺序为「代码命中 +0.15 → 代码定义 +0.15 → 条款号 +0.25 → 短语 +min(0.09, hits*0.03)
 * → 写 match_reasons 之后标题 token 各 +0.02」，只收 score>0 的结果并稳定降序取 topK。
 * match_reasons 挂在每次请求生成的 ScoredChunk 上，绝不写回共享快照对象。
 */
@Service
public class RetrievalService {

    private final HighlightService highlightService;

    public RetrievalService(HighlightService highlightService) {
        this.highlightService = highlightService;
    }

    /**
     * 在指定快照上检索（评测使用独立内存快照，保证 search 与 sentenceScore 共用同一份 idf）。
     *
     * @param question 用户问题
     * @param snapshot 检索快照
     * @param topK     返回条数上限
     * @return 按分数降序排列的命中片段
     */
    public List<ScoredChunk> search(String question, RetrievalIndex.Snapshot snapshot, int topK) {
        List<ScoredChunk> scored = scoreAll(question, snapshot).stream()
                .filter(item -> item.score() > 0)
                .toList();
        List<ScoredChunk> sorted = new ArrayList<>(scored);
        // Java List.sort 与 JS Array.prototype.sort 都是稳定排序，同分保持快照顺序
        sorted.sort((a, b) -> Double.compare(b.score(), a.score()));
        return sorted.subList(0, Math.min(topK, sorted.size()));
    }

    /**
     * 对快照全部片段打分并生成 match_reasons，与 JS search 循环逐行等价。
     *
     * <p>JS 在 if (score > 0) 之前就给每个 chunk 写了 _matchReasons，未定义代码分支
     * 取证据时可能用到未进 topK 的 chunk 的 reasons，因此这里保留全量结果供 AskService 查询。
     */
    public List<ScoredChunk> scoreAll(String question, RetrievalIndex.Snapshot snapshot) {
        if (snapshot.chunks().isEmpty()) {
            return List.of();
        }
        String q = question == null ? "" : question;
        Map<String, Double> idf = snapshot.idf();

        Map<String, Integer> qTf = new LinkedHashMap<>();
        for (String token : Tokenizer.tokenize(q)) {
            qTf.merge(token, 1, Integer::sum);
        }
        Map<String, Double> qVec = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : qTf.entrySet()) {
            qVec.put(entry.getKey(), entry.getValue() * idf.getOrDefault(entry.getKey(), 1.0));
        }
        double qNormSq = 0;
        for (double value : qVec.values()) {
            qNormSq += value * value;
        }
        double qNorm = Math.sqrt(qNormSq) > 0 ? Math.sqrt(qNormSq) : 1;

        Set<String> codes = RegexPatterns.codeSet(q);
        List<String> clauseHits = RegexPatterns.matchClauseReferences(q);
        List<String> phrases = highlightService.highlightTerms(q).stream()
                .filter(t -> t.length() >= 3)
                .toList();

        List<ScoredChunk> scored = new ArrayList<>();
        for (RetrievalIndex.ChunkSnapshot chunk : snapshot.chunks()) {
            double dot = 0;
            for (Map.Entry<String, Double> entry : qVec.entrySet()) {
                String token = entry.getKey();
                dot += entry.getValue()
                        * chunk.tf().getOrDefault(token, 0)
                        * idf.getOrDefault(token, 1.0);
            }
            double cNormSq = 0;
            for (Map.Entry<String, Integer> entry : chunk.tf().entrySet()) {
                double weighted = entry.getValue() * idf.getOrDefault(entry.getKey(), 1.0);
                cNormSq += weighted * weighted;
            }
            double cNorm = Math.sqrt(cNormSq) > 0 ? Math.sqrt(cNormSq) : 1;
            double score = dot / (qNorm * cNorm);

            String upper = RegexPatterns.upper(chunk.text());
            List<String> reasons = new ArrayList<>();
            if (!codes.isEmpty() && codes.stream().anyMatch(upper::contains)) {
                score += 0.15;
                reasons.add("错误码精确命中");
            }
            if (!codes.isEmpty() && codes.stream().anyMatch(code -> upper.contains("**" + code))) {
                score += 0.15;
                reasons.add("代码定义条款");
            }
            if (clauseHits.contains(chunk.clause())) {
                score += 0.25;
                reasons.add("条款号精确命中");
            }
            int phraseHits = 0;
            for (String phrase : phrases) {
                if (chunk.text().contains(phrase)) {
                    phraseHits++;
                }
            }
            if (phraseHits > 0) {
                score += Math.min(0.09, phraseHits * 0.03);
                reasons.add("关键词短语命中");
            }
            if (score > 0 && reasons.isEmpty()) {
                reasons.add("TF-IDF 语义相关");
            }
            // 标题 token 加权在写 match_reasons 之后（不影响理由文案，但影响分数与排序）
            Set<String> headingTokens = new LinkedHashSet<>(Tokenizer.tokenize(chunk.headingPath()));
            for (String token : qTf.keySet()) {
                if (headingTokens.contains(token)) {
                    score += 0.02;
                }
            }
            scored.add(new ScoredChunk(score, chunk, List.copyOf(reasons)));
        }
        return scored;
    }

    /** 单条检索命中：分数、不可变片段、本次请求的命中理由。 */
    public record ScoredChunk(double score, RetrievalIndex.ChunkSnapshot chunk, List<String> matchReasons) {
    }
}

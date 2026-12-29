package com.payknow.server.service;

import com.payknow.server.RegexPatterns;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;

/**
 * 句子级摘录服务，与 web/app.js:121-193 splitUnits / sentenceScore / excerptFor 等价。
 *
 * <p>设计意图：「条款定出处、句子定展示」——先用句子打分选出最相关句，
 * 再在不跨错误码条目的前提下向后/向前扩展，最后按高亮词位置做窗口截断。
 * idf 由调用方（当前检索快照）传入，确保评测隔离快照与 search 使用同一份 idf。
 */
@Service
public class ExcerptService {

    private final HighlightService highlightService;

    public ExcerptService(HighlightService highlightService) {
        this.highlightService = highlightService;
    }

    /**
     * 将正文拆成带原始 0-based 行号的句子单元。
     *
     * @param text 条款正文
     * @return 单元列表（顺序与 JS 一致）
     */
    public List<Unit> splitUnits(String text) {
        List<Unit> units = new ArrayList<>();
        String source = text == null ? "" : text;
        String[] lines = source.split("\n", -1);
        for (int lineIdx = 0; lineIdx < lines.length; lineIdx++) {
            String line = RegexPatterns.jsTrim(lines[lineIdx]);
            if (line.isEmpty() || RegexPatterns.HEADING_1_6.matcher(line).find()) {
                continue;
            }
            line = RegexPatterns.QUOTE_PREFIX.matcher(line).replaceFirst("");
            Matcher sentenceMatcher = RegexPatterns.UNIT_SENTENCE.matcher(line);
            boolean matched = false;
            while (sentenceMatcher.find()) {
                matched = true;
                String trimmed = RegexPatterns.jsTrim(sentenceMatcher.group());
                if (!trimmed.isEmpty()) {
                    units.add(new Unit(trimmed, lineIdx));
                }
            }
            if (!matched) {
                String trimmed = RegexPatterns.jsTrim(line);
                if (!trimmed.isEmpty()) {
                    units.add(new Unit(trimmed, lineIdx));
                }
            }
        }
        return units;
    }

    /**
     * 句子打分：token 交集按 idf 累加后除以 token 数平方根，再加错误码与高亮词加权。
     *
     * @param unitText 句子文本
     * @param question 用户问题
     * @param idf      当前检索快照的 idf 表（缺失词回退 1.0）
     * @return 句子得分
     */
    public double sentenceScore(String unitText, String question, Map<String, Double> idf) {
        Set<String> qTokens = new LinkedHashSet<>(Tokenizer.tokenize(question));
        Set<String> uTokens = new LinkedHashSet<>(Tokenizer.tokenize(unitText));
        double score = 0;
        for (String token : qTokens) {
            if (uTokens.contains(token)) {
                score += idf.getOrDefault(token, 1.0);
            }
        }
        score /= Math.sqrt(Math.max(uTokens.size(), 1));
        String upper = RegexPatterns.upper(unitText);
        for (String code : RegexPatterns.matchCodes(question)) {
            if (upper.contains("**" + code)) {
                score += 12;
            } else if (upper.contains(code)) {
                score += 8;
            }
        }
        for (String term : highlightService.highlightTerms(question)) {
            if (term.length() >= 2 && unitText.contains(term)) {
                score += 0.6;
            }
        }
        return score;
    }

    /** 默认截断窗口 210，与 web/app.js:150 一致。 */
    public Excerpt excerptFor(String question, String text, Map<String, Double> idf) {
        return excerptFor(question, text, idf, 210);
    }

    /**
     * 生成摘录及四项元信息（text / length / fullLength / truncated）。
     *
     * @param question 用户问题
     * @param text     条款正文
     * @param idf      当前检索快照的 idf 表
     * @param maxLen   最大展示长度，默认 210
     * @return 摘录结果
     */
    public Excerpt excerptFor(String question, String text, Map<String, Double> idf, int maxLen) {
        String source = text == null ? "" : text;
        String q = question == null ? "" : question;
        List<Unit> units = splitUnits(source);
        int fullLength = RegexPatterns.replaceJsWhitespace(source, "").length();
        if (units.isEmpty()) {
            return new Excerpt("", 0, fullLength, false);
        }

        int best = 0;
        double bestScore = -1;
        for (int i = 0; i < units.size(); i++) {
            double score = sentenceScore(units.get(i).text(), q, idf);
            if (score > bestScore) {
                bestScore = score;
                best = i;
            }
        }

        Set<String> qCodes = RegexPatterns.codeSet(q);
        int start = best;
        int end = best;
        while (end + 1 < units.size()
                && currentLength(units, start, end) < 130
                && !blocked(units.get(end + 1), qCodes)
                && currentLength(units, start, end) + units.get(end + 1).text().length() <= maxLen) {
            end++;
        }
        while (start - 1 >= 0
                && currentLength(units, start, end) < 130
                && !blocked(units.get(start - 1), qCodes)
                && units.get(start - 1).line() == units.get(start).line()
                && currentLength(units, start, end) + units.get(start - 1).text().length() <= maxLen) {
            start--;
        }

        StringBuilder out = new StringBuilder();
        for (int i = start; i <= end; i++) {
            Unit unit = units.get(i);
            String piece = unit.text();
            if (i == start && start > 0) {
                piece = RegexPatterns.BULLET_PREFIX.matcher(piece).replaceFirst("");
            }
            if (i > start && unit.line() != units.get(i - 1).line()) {
                out.append('\n');
            }
            out.append(piece);
        }

        String result = out.toString();
        boolean sliced = false;
        if (result.length() > maxLen) {
            sliced = true;
            int idx = -1;
            for (String term : highlightService.highlightTerms(q)) {
                int found = result.toUpperCase(java.util.Locale.ROOT).indexOf(term.toUpperCase(java.util.Locale.ROOT));
                if (found >= 0) {
                    idx = found;
                    break;
                }
            }
            int from = Math.max(0, (idx >= 0 ? idx : 0) - 60);
            // JS String.slice(from, from + maxLen) 会自动夹紧上界，Java substring 必须显式夹紧
            result = result.substring(from, Math.min(from + maxLen, result.length()));
            result = RegexPatterns.BULLET_PREFIX.matcher(result).replaceFirst("");
            if (countOccurrences(result, "**") % 2 == 1) {
                result = result.replace("**", "");
            }
            if (countOccurrences(result, "`") % 2 == 1) {
                result = result.replace("`", "");
            }
            result = (from > 0 ? "… " : "") + result + " …";
        } else {
            if (start > 0) {
                result = "… " + result;
            }
            if (end < units.size() - 1) {
                result += " …";
            }
        }
        int length = RegexPatterns.MARKDOWN_LENGTH_STRIP.matcher(result).replaceAll("").length();
        return new Excerpt(result, length, fullLength, sliced || start > 0 || end < units.size() - 1);
    }

    /** 计算 units[start..end] 的句子长度之和（UTF-16 code unit）。 */
    private int currentLength(List<Unit> units, int start, int end) {
        int total = 0;
        for (int i = start; i <= end; i++) {
            total += units.get(i).text().length();
        }
        return total;
    }

    /** 防止摘录跨到问题中未提及的其他错误码条目（如问 R01 不带出 R02 的处置）。 */
    private boolean blocked(Unit unit, Set<String> qCodes) {
        for (String code : RegexPatterns.matchCodes(unit.text())) {
            if (!qCodes.contains(code)) {
                return true;
            }
        }
        return false;
    }

    private int countOccurrences(String text, String token) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(token, index)) >= 0) {
            count++;
            index += token.length();
        }
        return count;
    }

    /** 句子单元，保留原始 0-based 行号以判断是否跨行。 */
    public record Unit(String text, int line) {
    }

    /** 摘录结果，四项字段逐字对齐 web/app.js:192。 */
    public record Excerpt(String text, int length, int fullLength, boolean truncated) {
    }
}

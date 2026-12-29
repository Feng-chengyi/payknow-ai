package com.payknow.server.service;

import com.payknow.server.RegexPatterns;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 与 web/app.js:42-53 highlightTerms 逐行等价的高亮词抽取。
 *
 * <p>注意三处易错点：① 只有 CODE_RE 那一遍转大写，去停用词与 2–8 字片段取自原大小写；
 * ② 15 个固定词按 question.contains 判断；③ 用 LinkedHashSet 去重后仅按长度降序稳定排序。
 */
@Service
public class HighlightService {

    private static final List<String> FIXED_TERMS = List.of(
            "退票", "处置", "通知", "排查", "重发", "渠道", "站内", "短信",
            "余额", "冻结", "时限", "版本", "生效", "新规", "记录");

    /** 返回按长度降序排列的高亮词列表。 */
    public List<String> highlightTerms(String question) {
        String source = question == null ? "" : question;
        Set<String> terms = new LinkedHashSet<>();
        // 第一遍：仅这一遍对问题转大写，抽取 ASCII 边界错误码
        for (String code : RegexPatterns.matchCodes(RegexPatterns.upper(source))) {
            terms.add(code);
        }
        // 第二遍：原大小写去停用词，保留 2~8 字片段（长度按 UTF-16 code unit）
        String cleaned = RegexPatterns.STOPWORDS.matcher(source).replaceAll(" ");
        for (String seg : RegexPatterns.splitJsWhitespace(cleaned)) {
            if (seg.length() >= 2 && seg.length() <= 8) {
                terms.add(seg);
            }
        }
        // 第三遍：固定领域词按包含关系加入
        for (String fixed : FIXED_TERMS) {
            if (source.contains(fixed)) {
                terms.add(fixed);
            }
        }
        List<String> ordered = new ArrayList<>(terms);
        // Java List.sort 是稳定排序，等价于 JS [...terms].sort((a,b)=>b.length-a.length)
        ordered.sort(Comparator.comparingInt(String::length).reversed());
        return ordered;
    }
}

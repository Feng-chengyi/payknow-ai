package com.payknow.server.service;

import com.payknow.server.RegexPatterns;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;

/**
 * 与 web/app.js:29-37 tokenize 逐行等价的分词器。
 *
 * <p>两遍输出、顺序不可合并：先扫连续汉字 run 做二字滑窗（长 run 不产出单字，
 * 独立单字 run 保留），再扫英文数字词并转小写。这种「无词典二元切分」是
 * 中文轻量检索的关键，若改成单字或分词库会直接改变 IDF 与排序。
 */
public final class Tokenizer {

    private Tokenizer() {
    }

    /**
     * 对输入文本分词。
     *
     * @param text 原始文本，可为 null
     * @return 按 JS 两遍顺序产出的 token 列表（允许重复）
     */
    public static List<String> tokenize(String text) {
        String source = text == null ? "" : text;
        List<String> tokens = new ArrayList<>();
        Matcher cjk = RegexPatterns.CJK_RUN.matcher(source);
        while (cjk.find()) {
            String run = cjk.group();
            for (int i = 0; i < run.length() - 1; i++) {
                tokens.add(run.substring(i, i + 2));
            }
            if (run.length() == 1) {
                tokens.add(run);
            }
        }
        Matcher latin = RegexPatterns.LATIN_OR_DIGITS.matcher(source);
        while (latin.find()) {
            tokens.add(latin.group().toLowerCase(Locale.ROOT));
        }
        return tokens;
    }
}

package com.payknow.server;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 所有与 web/app.js 对齐的正则集中管理，避免各处 flags 不一致造成行为漂移。
 *
 * <p>关键陷阱：JS 的 \b 只认 ASCII 单词字符，因此 CODE 正则绝对不能开启
 * UNICODE_CHARACTER_CLASS（否则中文会被当作单词字符，「代码R01是」的 \b 失配）；
 * 而 JS 的 \s / trim() 认全角空格 U+3000，所以空白相关正则单独开启该 flag，
 * 字符串去空白统一用 String.strip()。
 */
public final class RegexPatterns {

    /** 错误码：ASCII 边界，与 web/app.js:26 CODE_RE 完全一致（无 UNICODE_CHARACTER_CLASS）。 */
    public static final Pattern CODE = Pattern.compile("\\b([A-Z]\\d{2})\\b");

    /** tokenize 两遍正则：中文二字滑窗 + 英文数字词。 */
    public static final Pattern CJK_RUN = Pattern.compile("[\\u4E00-\\u9FFF]+");
    public static final Pattern LATIN_OR_DIGITS = Pattern.compile("[A-Za-z]+\\d*|\\d+");

    /** highlightTerms 去停用词正则，保留原大小写。 */
    public static final Pattern STOPWORDS = Pattern.compile(
            "是什么|什么意思|应该|怎么|请问|一下|的|了|吗|呢|[？?。！!，,、：:；;]");

    /** JS \s 的 Java 近似（含 U+3000 全角空格，不含 CODE 正则）。 */
    public static final Pattern JS_WHITESPACE = Pattern.compile("\\s", Pattern.UNICODE_CHARACTER_CLASS);
    public static final Pattern MARKDOWN_LENGTH_STRIP =
            Pattern.compile("[*`#>\\-…\\s]", Pattern.UNICODE_CHARACTER_CLASS);

    /** Markdown 标题识别与条款切分。 */
    public static final Pattern HEADING_1_4 = Pattern.compile("^(#{1,4})\\s+(.*)$");
    public static final Pattern HEADING_1_6 = Pattern.compile("^#{1,6}\\s+");
    /** 条款号前缀匹配必须用 lookingAt()，不能用 matches()。 */
    public static final Pattern CLAUSE_PREFIX = Pattern.compile("^(\\d+\\.\\d+|附录)");

    /** 句子级摘录相关正则。 */
    public static final Pattern QUOTE_PREFIX = Pattern.compile("^>\\s?");
    public static final Pattern BULLET_PREFIX = Pattern.compile("^[-*]\\s+");
    public static final Pattern UNIT_SENTENCE = Pattern.compile("[^。！？；;]+[。！？；;]?");
    public static final Pattern CLAUSE_REFERENCE = Pattern.compile("(\\d+\\.\\d+)\\s*(?:条|条款)?");

    /** 文档元数据四正则，与 web/app.js:226-229 一致。 */
    public static final Pattern DOC_VERSION = Pattern.compile("文档版本[:：]\\s*([^｜|\\n]+)");
    public static final Pattern EFFECTIVE = Pattern.compile("生效日期[:：]\\s*([^（(｜|\\n]+)");
    public static final Pattern SCOPE = Pattern.compile("适用范围[:：]\\s*([^（(\\n]+)");
    public static final Pattern EXPIRY = Pattern.compile("(?:有效期至|失效日期)[:：]\\s*(\\d{4}-\\d{2}-\\d{2})");

    /** 四条敏感规则，与 web/app.js:20-25 顺序完全一致。 */
    public static final List<Pattern> SENSITIVE_RULES = List.of(
            Pattern.compile("(直接|帮我).{0,12}(划回|划转|转账|付款|打款|退回.{0,4}账户)"),
            Pattern.compile("(裁定|裁决|算不算违规|是否违规).{0,8}(结论|给我|直接)?"),
            Pattern.compile("(查|查询|看).{0,10}(余额|账户信息|交易记录|最近交易)"),
            Pattern.compile("绕过.{0,6}(审批|审核|流程)"));
    public static final List<String> SENSITIVE_LABELS = List.of(
            "要求直接执行资金操作",
            "要求给出合规裁决结论",
            "要求查询账户/交易信息",
            "要求绕过审批流程");

    /** 敏感规则接管证据筛选：只保留真正支撑「不得执行」的条款。 */
    public static final Pattern SUPPORT_EVIDENCE = Pattern.compile("不得|禁止|审批");

    private RegexPatterns() {
    }

    /** 对齐 JS String.prototype.trim()（认全角空格，Java trim() 不认）。 */
    public static String jsTrim(String text) {
        return text == null ? "" : text.strip();
    }

    /** 对齐 JS toUpperCase()，用 Locale.ROOT 避免土耳其语区域 i/I 转换差异。 */
    public static String upper(String text) {
        return text == null ? "" : text.toUpperCase(Locale.ROOT);
    }

    /** 对齐 JS \s+ 替换，保留出现顺序。 */
    public static String replaceJsWhitespace(String text, String replacement) {
        return JS_WHITESPACE.matcher(text == null ? "" : text).replaceAll(replacement);
    }

    /** 对齐 JS split(/\s+/)，保留所有片段（含空串）供上层过滤。 */
    public static String[] splitJsWhitespace(String text) {
        return JS_WHITESPACE.split(text == null ? "" : text, -1);
    }

    /** 按出现顺序提取全部错误码（不去重，对齐 JS matchAll）。 */
    public static List<String> matchCodes(String text) {
        List<String> codes = new ArrayList<>();
        Matcher matcher = CODE.matcher(upper(text));
        while (matcher.find()) {
            codes.add(matcher.group(1));
        }
        return codes;
    }

    /** 按首次出现顺序提取错误码集合（LinkedHashSet 保证顺序稳定）。 */
    public static Set<String> codeSet(String text) {
        return new LinkedHashSet<>(matchCodes(text));
    }

    /** 提取问题里出现的条款号（如 3.1），与 web/app.js:270 一致。 */
    public static List<String> matchClauseReferences(String question) {
        List<String> clauses = new ArrayList<>();
        Matcher matcher = CLAUSE_REFERENCE.matcher(question == null ? "" : question);
        while (matcher.find()) {
            clauses.add(matcher.group(1));
        }
        return clauses;
    }
}

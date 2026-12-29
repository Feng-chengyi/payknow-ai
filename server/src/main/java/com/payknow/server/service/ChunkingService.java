package com.payknow.server.service;

import com.payknow.server.RegexPatterns;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;

/**
 * 文档切分与元数据抽取服务，供 P0 种子加载、P1 上传文档与评测内存快照共同复用。
 *
 * <p>唯一实现来自 web/app.js:195-212 chunkDocument 与 :226-229 元数据正则，
 * 消除多处拷贝导致的行为漂移；clause 使用 lookingAt() 前缀匹配，
 * 不可用 matches()（「附录：版本变更示例」必须抽成「附录」）。
 */
@Service
public class ChunkingService {

    /**
     * 按 Markdown 标题层级切分条款片段，sequence 从 0 起与 JS flatMap 顺序一致。
     *
     * @param documentName 文档名（作为无标题前缀时的 headingPath 与 clause 回退）
     * @param content      文档 UTF-8 正文
     * @return 有序片段草稿列表
     */
    public List<ChunkDraft> split(String documentName, String content) {
        List<ChunkDraft> chunks = new ArrayList<>();
        List<String> headingPath = new ArrayList<>();
        List<String> buffer = new ArrayList<>();
        String source = content == null ? "" : content;

        for (String line : source.split("\n", -1)) {
            Matcher headingMatcher = RegexPatterns.HEADING_1_4.matcher(line);
            if (headingMatcher.matches()) {
                flush(documentName, headingPath, buffer, chunks);
                buffer.clear();
                int level = headingMatcher.group(1).length();
                while (headingPath.size() > level - 1) {
                    headingPath.remove(headingPath.size() - 1);
                }
                headingPath.add(RegexPatterns.jsTrim(headingMatcher.group(2)));
            } else {
                buffer.add(line);
            }
        }
        flush(documentName, headingPath, buffer, chunks);
        return chunks;
    }

    /** 将当前缓冲整理为一个条款片段；空缓冲不产出。 */
    private void flush(String documentName,
                       List<String> headingPath,
                       List<String> buffer,
                       List<ChunkDraft> chunks) {
        String text = String.join("\n", buffer).trim();
        if (text.isEmpty()) {
            return;
        }
        String heading = headingPath.isEmpty() ? documentName : headingPath.get(headingPath.size() - 1);
        String joinedPath = headingPath.isEmpty() ? documentName : String.join(" / ", headingPath);
        String clause = extractClause(heading);
        chunks.add(new ChunkDraft(joinedPath, clause, text));
    }

    /** 条款号前缀匹配，对齐 JS heading.match(/^(\d+\.\d+|附录)/)。 */
    public String extractClause(String heading) {
        Matcher matcher = RegexPatterns.CLAUSE_PREFIX.matcher(heading == null ? "" : heading);
        return matcher.lookingAt() ? matcher.group(1) : heading;
    }

    /** 从正文抽取版本、生效日期、适用范围与失效日期，元数据缺省为 null。 */
    public DocumentMeta extractMeta(String content) {
        String source = content == null ? "" : content;
        String docVersion = null;
        String effectiveLabel = null;
        String scope = null;
        LocalDate expiryDate = null;

        Matcher versionMatcher = RegexPatterns.DOC_VERSION.matcher(source);
        if (versionMatcher.find()) {
            docVersion = RegexPatterns.jsTrim(versionMatcher.group(1));
        }
        Matcher effectiveMatcher = RegexPatterns.EFFECTIVE.matcher(source);
        if (effectiveMatcher.find()) {
            effectiveLabel = RegexPatterns.jsTrim(effectiveMatcher.group(1));
        }
        Matcher scopeMatcher = RegexPatterns.SCOPE.matcher(source);
        if (scopeMatcher.find()) {
            scope = RegexPatterns.jsTrim(scopeMatcher.group(1));
        }
        Matcher expiryMatcher = RegexPatterns.EXPIRY.matcher(source);
        if (expiryMatcher.find()) {
            try {
                expiryDate = LocalDate.parse(expiryMatcher.group(1));
            } catch (DateTimeParseException e) {
                throw new IllegalStateException("文档失效日期格式非法：" + expiryMatcher.group(1), e);
            }
        }
        return new DocumentMeta(docVersion, effectiveLabel, scope, expiryDate);
    }

    /** 条款切分中间结果。 */
    public record ChunkDraft(String headingPath, String clause, String text) {
    }

    /** 正文元数据抽取结果。 */
    public record DocumentMeta(String docVersion, String effectiveLabel, String scope, LocalDate expiryDate) {
    }
}

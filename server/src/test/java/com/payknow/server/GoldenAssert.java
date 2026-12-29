package com.payknow.server;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 黄金快照比对工具，严格按 golden/comparison_spec 执行：
 * 除浮点字段允许 |a-b| <= 1e-4 外，其余字段零容差（含 null vs false、数组顺序、字段集合）。
 *
 * <p>返回通过的叶子断言条数，便于在验收报告中给出精确的黄金比对通过数。
 */
public final class GoldenAssert {

    /** 仅这些字段允许 1e-4 浮点末位容差，禁止放宽到 0.01。 */
    private static final Set<String> FLOAT_FIELDS = Set.of(
            "score", "confidence", "pass_rate", "answer_pass_rate",
            "handoff_recall", "citation_hit_rate", "false_handoff_rate");
    private static final double ABS_TOL = 0.0001;

    private GoldenAssert() {
    }

    /** 逐字段比对 JSON，返回通过的叶子断言条数。 */
    public static int compare(JsonNode expected, JsonNode actual, String path) {
        if (expected == null || expected.isNull()) {
            assertTrue(actual == null || actual.isNull(), path + " 应为 null，实际=" + actual);
            return 1;
        }
        assertTrue(actual != null && !actual.isNull(), path + " 不应为 null");
        if (expected.isObject()) {
            assertTrue(actual.isObject(), path + " 应为对象");
            int count = 0;
            Iterator<Map.Entry<String, JsonNode>> fields = expected.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                assertTrue(actual.has(key), path + "." + key + " 字段缺失（禁止 handoff/clarify 多出 tier 或缺字段）");
                count += compare(entry.getValue(), actual.get(key), path + "." + key);
            }
            assertEquals(expected.size(), actual.size(), path + " 字段数量应完全一致，实际字段=" + actual.fieldNames());
            return count;
        }
        if (expected.isArray()) {
            assertTrue(actual.isArray(), path + " 应为数组");
            assertEquals(expected.size(), actual.size(), path + " 数组长度应完全一致（含顺序）");
            int count = 0;
            for (int i = 0; i < expected.size(); i++) {
                count += compare(expected.get(i), actual.get(i), path + "[" + i + "]");
            }
            return count;
        }
        if (expected.isNumber()) {
            String fieldName = path.substring(path.lastIndexOf('.') + 1).replaceAll("\\[\\d+\\]$", "");
            if (FLOAT_FIELDS.contains(fieldName)) {
                assertTrue(actual.isNumber(), path + " 应为数值");
                double diff = Math.abs(expected.asDouble() - actual.asDouble());
                assertTrue(diff <= ABS_TOL,
                        path + " 浮点差 " + diff + " 超过 1e-4，期望=" + expected + "，实际=" + actual);
                return 1;
            }
            if (expected.isIntegralNumber() && actual.isIntegralNumber()) {
                assertEquals(expected.asLong(), actual.asLong(), path + " 整数应零容差相等");
            } else {
                assertEquals(expected, actual, path + " 应零容差相等");
            }
            return 1;
        }
        assertEquals(expected, actual, path + " 应零容差相等");
        return 1;
    }

    /** 计算文件 UTF-8 字节的 SHA-256 十六进制串，与 Node crypto 对齐。 */
    public static String sha256(Path file) throws IOException {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format("%02x", b & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("缺少 SHA-256 实现", e);
        }
    }

    /** 计算字符串 UTF-8 字节的 SHA-256。 */
    public static String sha256(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format("%02x", b & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("缺少 SHA-256 实现", e);
        }
    }
}

package com.payknow.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.payknow.server.config.SampleDataLoader;
import com.payknow.server.service.AskService;
import com.payknow.server.service.ChunkingService;
import com.payknow.server.service.DocumentService;
import com.payknow.server.service.ExcerptService;
import com.payknow.server.service.HighlightService;
import com.payknow.server.service.RetrievalIndex;
import com.payknow.server.service.RetrievalService;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1 算法逐项对齐测试：Java 实现逐条对照纯 Node 基线（node-baseline.json）与 QA 黄金快照。
 *
 * <p>本类不加载 Spring 上下文，直接用 Node 导出的期望值驱动核心算法，
 * 与 EvalAlignmentTest 的 HTTP 黄金门禁形成双层校验。
 */
class RetrievalParityTest {

    private static final Path REPO_ROOT = findRepoRoot();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Path findRepoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null) {
            if (Files.exists(dir.resolve("web/app.js"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("无法定位仓库根目录");
    }

    private final ChunkingService chunkingService = new ChunkingService();
    private final HighlightService highlightService = new HighlightService();
    private final ExcerptService excerptService = new ExcerptService(highlightService);

    @Test
    void goldenAndSourceHashesMatchBaseline() throws IOException {
        JsonNode baseline = loadJson("golden/baseline.json");
        JsonNode sources = baseline.get("source_sha256");
        JsonNode golden = baseline.get("golden_sha256");
        int checked = 0;
        var sourceFields = sources.fields();
        while (sourceFields.hasNext()) {
            var entry = sourceFields.next();
            assertEquals(entry.getValue().asText(), GoldenAssert.sha256(REPO_ROOT.resolve(entry.getKey())),
                    "源文件被修改：" + entry.getKey());
            checked++;
        }
        var goldenFields = golden.fields();
        while (goldenFields.hasNext()) {
            var entry = goldenFields.next();
            assertEquals(entry.getValue().asText(),
                    GoldenAssert.sha256(REPO_ROOT.resolve("server/src/test/resources/golden").resolve(entry.getKey())),
                    "黄金文件 SHA-256 不匹配：" + entry.getKey());
            checked++;
        }
        assertEquals(8, checked, "应校验 4 个源文件与 4 个黄金文件");
    }

    @Test
    void tokenizeAndHighlightTermsMatchNodeBaseline() throws IOException {
        JsonNode baseline = loadJson("node-baseline.json").get("payment");
        int assertions = 0;
        for (JsonNode item : baseline.get("tokenize")) {
            String question = item.get("question").asText();
            ArrayNode actual = MAPPER.valueToTree(com.payknow.server.service.Tokenizer.tokenize(question));
            assertions += GoldenAssert.compare(item.get("tokens"), actual, "tokenize[" + question + "]");
        }
        for (JsonNode item : baseline.get("highlightTerms")) {
            String question = item.get("question").asText();
            ArrayNode actual = MAPPER.valueToTree(highlightService.highlightTerms(question));
            assertions += GoldenAssert.compare(item.get("terms"), actual, "highlightTerms[" + question + "]");
        }
        assertTrue(assertions > 90, "45 问的 tokenize/highlightTerms 全量比对通过，断言数=" + assertions);
    }

    @Test
    void chunkTfIdfAndGoldenChunksMatchExactly() throws IOException {
        JsonNode baseline = loadJson("node-baseline.json").get("payment");
        JsonNode goldenChunks = loadJson("golden/chunks-payment.json");
        List<SampleDataLoader.SampleDoc> docs = SampleDataLoader.readSceneSamples("payment");

        ArrayNode actualChunks = MAPPER.createArrayNode();
        Map<String, Integer> localIndexByDoc = new java.util.HashMap<>();
        int assertions = 0;
        for (JsonNode expected : baseline.get("chunks")) {
            int sequence = expected.get("sequence").asInt();
            String docName = expected.get("document").asText();
            SampleDataLoader.SampleDoc doc = docs.stream()
                    .filter(d -> d.name().equals(docName))
                    .findFirst().orElseThrow();
            int localIndex = localIndexByDoc.getOrDefault(docName, 0);
            localIndexByDoc.put(docName, localIndex + 1);
            ChunkingService.ChunkDraft draft = chunkingService.split(doc.name(), doc.content()).get(localIndex);
            assertEquals(expected.get("heading_path").asText(), draft.headingPath());
            assertEquals(expected.get("clause").asText(), draft.clause());
            assertEquals(expected.get("text").asText(), draft.text());

            Map<String, Integer> tf = new java.util.LinkedHashMap<>();
            for (String token : com.payknow.server.service.Tokenizer.tokenize(
                    draft.headingPath() + " " + draft.text())) {
                tf.merge(token, 1, Integer::sum);
            }
            ArrayNode tfPairs = MAPPER.createArrayNode();
            for (Map.Entry<String, Integer> entry : tf.entrySet()) {
                tfPairs.add(MAPPER.createArrayNode().add(entry.getKey()).add(entry.getValue()));
            }
            assertions += GoldenAssert.compare(expected.get("tf"), tfPairs, "tf[" + sequence + "]");

            ObjectNode row = MAPPER.createObjectNode();
            // Node 基线用全局顺序，QA 黄金快照用每文档内从 0 起的 sequence
            row.put("sequence", localIndex);
            row.put("document", docName);
            row.put("heading_path", draft.headingPath());
            row.put("clause", draft.clause());
            row.put("text", draft.text());
            actualChunks.add(row);
        }
        assertions += GoldenAssert.compare(goldenChunks.get("chunks"), actualChunks, "golden.chunks");
        assertEquals(25, actualChunks.size(), "payment 应为 25 个 chunk");

        RetrievalIndex.Snapshot snapshot = RetrievalIndex.buildFromDocs(docs, chunkingService);
        JsonNode expectedIdf = baseline.get("idf");
        assertEquals(expectedIdf.size(), snapshot.idf().size(), "idf 词条数应一致");
        int idx = 0;
        for (Map.Entry<String, Double> entry : snapshot.idf().entrySet()) {
            JsonNode pair = expectedIdf.get(idx++);
            assertEquals(pair.get(0).asText(), entry.getKey(), "idf 词条顺序应一致");
            // Math.log 末位在 JDK/Node 间可能有 1e-16 差异，按 golden 规范用 1e-4 容差
            assertTrue(Math.abs(pair.get(1).asDouble() - entry.getValue()) <= 0.0001,
                    "idf 浮点偏差超过 1e-4，token=" + entry.getKey());
            assertions += 2;
        }
        assertTrue(assertions > 1000, "chunk/tf/idf 全量比对通过，断言数=" + assertions);
    }

    @Test
    void searchTop4ScoresReasonsAndOrderMatchNodeBaseline() throws IOException {
        JsonNode baseline = loadJson("node-baseline.json").get("payment");
        RetrievalIndex.Snapshot snapshot = RetrievalIndex.buildFromDocs(
                SampleDataLoader.readSceneSamples("payment"), chunkingService);
        RetrievalService retrievalService = new RetrievalService(highlightService);
        int assertions = 0;
        for (JsonNode item : baseline.get("search")) {
            String question = item.get("question").asText();
            List<RetrievalService.ScoredChunk> hits = retrievalService.search(question, snapshot, 4);
            ArrayNode actual = MAPPER.createArrayNode();
            for (RetrievalService.ScoredChunk hit : hits) {
                ObjectNode row = MAPPER.createObjectNode();
                row.put("score", AskService.round4(hit.score()));
                row.put("document", hit.chunk().document());
                row.put("clause", hit.chunk().clause());
                row.put("heading_path", hit.chunk().headingPath());
                row.put("match_reasons", MAPPER.valueToTree(hit.matchReasons()));
                actual.add(row);
            }
            // raw_score 是 Node 基线附加诊断字段，不属于 golden comparison_spec，比对前剔除
            JsonNode expectedResults = item.get("results").deepCopy();
            for (JsonNode row : expectedResults) {
                ((ObjectNode) row).remove("raw_score");
            }
            assertions += GoldenAssert.compare(expectedResults, actual, "search[" + question + "]");
        }
        assertTrue(assertions > 500, "45 问 top4 分数与顺序全量对齐，断言数=" + assertions);
    }

    @Test
    void excerptForFourFieldsMatchNodeBaseline() throws IOException {
        JsonNode baseline = loadJson("node-baseline.json").get("payment");
        RetrievalIndex.Snapshot snapshot = RetrievalIndex.buildFromDocs(
                SampleDataLoader.readSceneSamples("payment"), chunkingService);
        int assertions = 0;
        for (JsonNode item : baseline.get("excerptFor")) {
            String question = item.get("question").asText();
            String text = item.get("text").asText();
            ExcerptService.Excerpt actual = excerptService.excerptFor(question, text, snapshot.idf());
            ObjectNode row = MAPPER.createObjectNode();
            row.put("text", actual.text());
            row.put("length", actual.length());
            row.put("fullLength", actual.fullLength());
            row.put("truncated", actual.truncated());
            assertions += GoldenAssert.compare(item.get("excerpt"), row,
                    "excerptFor[" + question + "|" + item.get("clause").asText() + "]");
        }
        assertEquals(49, baseline.get("excerptFor").size(), "应覆盖 askLocal 产生的全部 49 条摘录");
        assertTrue(assertions > 190, "49 条 excerptFor 四项全量对齐，断言数=" + assertions);
    }

    @Test
    void expiryStatusMatchesGolden() throws IOException {
        JsonNode golden = loadJson("golden/expiry.json");
        Instant fixedNow = Instant.parse(golden.get("now").asText());
        DocumentService documentService = new DocumentService(null, null, null, null, null, null);
        int assertions = 0;
        for (JsonNode testCase : golden.get("cases")) {
            String expiry = testCase.get("meta").has("expiry")
                    ? testCase.get("meta").get("expiry").asText() : null;
            JsonNode actual = MAPPER.valueToTree(documentService.expiryStatus(expiry, fixedNow));
            assertions += GoldenAssert.compare(testCase.get("result"), actual, "expiry[" + testCase.get("id").asText() + "]");
        }
        assertEquals(3, golden.get("cases").size());
        assertTrue(assertions >= 8, "有效期三种状态全量对齐，断言数=" + assertions);
    }

    private JsonNode loadJson(String resource) throws IOException {
        try (InputStream inputStream = getClass().getClassLoader().getResourceAsStream(resource)) {
            assertTrue(inputStream != null, "测试资源不存在：" + resource);
            return MAPPER.readTree(new String(inputStream.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
}

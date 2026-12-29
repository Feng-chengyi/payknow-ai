package com.payknow.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payknow.server.config.SampleDataLoader;
import com.payknow.server.entity.ChunkEntity;
import com.payknow.server.entity.DocumentEntity;
import com.payknow.server.mapper.ChunkMapper;
import com.payknow.server.mapper.DocumentMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0 数据底座验收测试。
 *
 * <p>核心反漂移保证：samples/manifest.json 的 SHA-256 由 extract_samples.js 直接从 web/data.js
 * 计算得到，因此「数据库正文 SHA-256 == manifest SHA-256」等价于「数据库正文与 web/data.js 逐字相同」。
 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:payknow_seed;DB_CLOSE_DELAY=-1")
class SchemaAndSeedTest {

    private static final Pattern CREATE_TABLE_PATTERN = Pattern.compile(
            "(?s)CREATE TABLE IF NOT EXISTS\\s+(\\w+)\\s*\\((.*?)\\)\\s*(?:ENGINE=|;)");
    private static final Set<String> EXPECTED_TABLES = Set.of(
            "DOCUMENTS", "CHUNKS", "QA_RECORDS", "AUDIT_LOGS");

    @Autowired
    private DataSource dataSource;

    @Autowired
    private DocumentMapper documentMapper;

    @Autowired
    private ChunkMapper chunkMapper;

    @Autowired
    private SampleDataLoader sampleDataLoader;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();

    @Test
    void allFourTablesExistInH2() throws SQLException {
        Set<String> actualTables = new HashSet<>();
        try (Connection connection = dataSource.getConnection();
             ResultSet tables = connection.getMetaData().getTables(null, "PUBLIC", null, new String[]{"TABLE"})) {
            while (tables.next()) {
                actualTables.add(tables.getString("TABLE_NAME").toUpperCase());
            }
        }
        assertTrue(actualTables.containsAll(EXPECTED_TABLES),
                "H2 应存在四张表，实际=" + actualTables);
    }

    @Test
    void paymentSeedMatchesWebDataJsByteForByteAndIsIdempotent() throws IOException {
        JsonNode manifest = readManifest();
        JsonNode payment = manifest.get("scenes").get("payment");
        JsonNode expectedDocs = payment.get("docs");

        // 1. 文档数、chunk 总数与逐文档切分数（8 / 11 / 6）
        List<DocumentEntity> docs = documentMapper.findByScene("payment");
        assertEquals(3, docs.size(), "payment 场景应内置 3 份文档");
        assertEquals(25, sumChunks(docs), "payment 场景切分后应共 25 个 chunk");
        assertEquals(8, expectedDocs.get(0).get("chunkCount").asInt());
        assertEquals(11, expectedDocs.get(1).get("chunkCount").asInt());
        assertEquals(6, expectedDocs.get(2).get("chunkCount").asInt());

        for (JsonNode expectedDoc : expectedDocs) {
            String name = expectedDoc.get("name").asText();
            DocumentEntity actual = documentMapper.findByName(name);
            assertNotNull(actual, "应存在文档：" + name);

            // 2. 正文 SHA-256 与 web/data.js 原文逐字一致
            assertEquals(expectedDoc.get("sha256").asText(), sha256(actual.getContent()),
                    "文档正文必须与 web/data.js 原文逐字相同：" + name);

            // 3. 元数据与 web/data.js 抽取结果一致
            assertEquals(1, actual.getVersion(), "首次入库版本应为 1：" + name);
            assertEquals("SAMPLE", actual.getSourceType());
            assertEquals("payment", actual.getScene());
            assertEquals("PUBLIC", actual.getVisibility());
            assertEquals("已入库", actual.getStatus());
            assertEquals("system-seed", actual.getCreatedBy());
            JsonNode meta = expectedDoc.get("meta");
            assertEquals(textOrNull(meta.get("docVersion")), actual.getDocVersion(), name + " 文档版本");
            assertEquals(textOrNull(meta.get("effective")), actual.getEffectiveLabel(), name + " 生效日期");
            assertEquals(textOrNull(meta.get("scope")), actual.getScope(), name + " 适用范围");
            if (meta.has("expiry")) {
                assertEquals(LocalDate.parse(meta.get("expiry").asText()), actual.getExpiryDate(), name + " 失效日期");
            } else {
                assertNull(actual.getExpiryDate(), name + " 不应有失效日期");
            }

            // 4. chunk 顺序、标题路径、条款号与正文均对齐 JS 切分结果
            List<ChunkEntity> chunks = chunkMapper.findByDocumentId(actual.getId());
            assertEquals(expectedDoc.get("chunkCount").asInt(), chunks.size(), name + " chunk 数");
            JsonNode expectedChunks = expectedDoc.get("chunks");
            for (int i = 0; i < expectedChunks.size(); i++) {
                JsonNode expectedChunk = expectedChunks.get(i);
                ChunkEntity chunk = chunks.get(i);
                assertEquals(expectedChunk.get("sequence").asInt(), chunk.getSequence(), name + " 序号");
                assertEquals(name, chunk.getDocumentName());
                assertEquals(expectedChunk.get("heading_path").asText(), chunk.getHeadingPath(), name + " 标题路径");
                assertEquals(expectedChunk.get("clause").asText(), chunk.getClause(), name + " 条款号");
                assertEquals(expectedChunk.get("sha256").asText(), sha256(chunk.getText()), name + " 片段正文");
            }
        }

        // 5. 幂等：重复执行加载器不产生重复行，也不升版
        int totalDocsBefore = documentMapper.countAll();
        int totalChunksBefore = chunkMapper.countAll();
        assertEquals(0, sampleDataLoader.loadSamples("payment"), "内容未变化时不应写入任何文档");
        assertEquals(totalDocsBefore, documentMapper.countAll(), "重复加载不应新增文档行");
        assertEquals(totalChunksBefore, chunkMapper.countAll(), "重复加载不应新增 chunk 行");
        assertEquals(25, sumChunks(documentMapper.findByScene("payment")));
    }

    @Test
    void otherScenesSeedAndExpiryMetadataAreExact() throws IOException {
        JsonNode manifest = readManifest();
        for (String scene : List.of("service", "compliance")) {
            JsonNode sceneData = manifest.get("scenes").get(scene);
            // 启动种子默认只载入 payment，因此首次载入应新增该场景全部文档，第二次应幂等跳过
            assertEquals(sceneData.get("docs").size(), sampleDataLoader.loadSamples(scene),
                    scene + " 首次载入文档数");
            assertEquals(0, sampleDataLoader.loadSamples(scene), scene + " 重复调用应幂等");
            List<DocumentEntity> docs = documentMapper.findByScene(scene);
            assertEquals(sceneData.get("docs").size(), docs.size(), scene + " 文档数");
            assertEquals(sceneData.get("chunkCount").asInt(), sumChunks(docs), scene + " chunk 数");

            for (JsonNode expectedDoc : sceneData.get("docs")) {
                DocumentEntity actual = documentMapper.findByName(expectedDoc.get("name").asText());
                assertNotNull(actual);
                assertEquals(expectedDoc.get("sha256").asText(), sha256(actual.getContent()));
                JsonNode meta = expectedDoc.get("meta");
                assertEquals(textOrNull(meta.get("docVersion")), actual.getDocVersion());
                assertEquals(textOrNull(meta.get("effective")), actual.getEffectiveLabel());
                assertEquals(textOrNull(meta.get("scope")), actual.getScope());
                if (meta.has("expiry")) {
                    assertEquals(LocalDate.parse(meta.get("expiry").asText()), actual.getExpiryDate());
                } else {
                    assertNull(actual.getExpiryDate());
                }
            }
        }
    }

    @Test
    void h2AndMysqlDdlHaveIdenticalColumns() throws IOException {
        String h2Ddl = readResource("classpath:db/schema-h2.sql");
        String mysqlDdl = readResource("classpath:db/schema-mysql.sql");
        Map<String, Set<String>> h2Tables = extractColumns(h2Ddl);
        Map<String, Set<String>> mysqlTables = extractColumns(mysqlDdl);

        assertEquals(EXPECTED_TABLES, h2Tables.keySet(), "H2 DDL 应包含四张表");
        assertEquals(EXPECTED_TABLES, mysqlTables.keySet(), "MySQL DDL 应包含四张表");
        for (String table : EXPECTED_TABLES) {
            assertEquals(h2Tables.get(table), mysqlTables.get(table),
                    "两套 DDL 的字段集合必须一致，table=" + table);
        }
    }

    /** 解析两套 DDL 的表名字段名（忽略约束与索引行）用于逐字段对比。 */
    private Map<String, Set<String>> extractColumns(String ddl) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        Matcher tableMatcher = CREATE_TABLE_PATTERN.matcher(ddl);
        while (tableMatcher.find()) {
            String tableName = tableMatcher.group(1).toUpperCase();
            Set<String> columns = new LinkedHashSet<>();
            for (String rawLine : tableMatcher.group(2).split("\n")) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("--")) {
                    continue;
                }
                String upper = line.toUpperCase();
                if (upper.startsWith("CONSTRAINT ") || upper.startsWith("PRIMARY KEY")
                        || upper.startsWith("UNIQUE ") || upper.startsWith("KEY ")
                        || upper.startsWith("INDEX ") || upper.startsWith("FOREIGN KEY")) {
                    continue;
                }
                // 取第一个标识符作为列名
                Matcher columnMatcher = Pattern.compile("^`?([A-Za-z_][A-Za-z0-9_]*)`?\\s+").matcher(line);
                assertTrue(columnMatcher.find(), "无法解析 DDL 列定义：" + line);
                columns.add(columnMatcher.group(1).toUpperCase());
            }
            result.put(tableName, columns);
        }
        return result;
    }

    private JsonNode readManifest() throws IOException {
        return objectMapper.readTree(readResource("classpath:samples/manifest.json"));
    }

    private String readResource(String location) throws IOException {
        Resource resource = resolver.getResource(location);
        assertTrue(resource.exists(), "资源应存在：" + location);
        try (InputStream inputStream = resource.getInputStream()) {
            return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private int sumChunks(List<DocumentEntity> docs) {
        return docs.stream().mapToInt(doc -> chunkMapper.findByDocumentId(doc.getId()).size()).sum();
    }

    private String textOrNull(JsonNode node) {
        return node == null || node.isNull() ? null : node.asText();
    }

    /** 计算 UTF-8 正文的 SHA-256 十六进制串，与 Node crypto 的结果一致。 */
    private String sha256(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(content.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format("%02x", b & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("运行环境缺少 SHA-256 实现", e);
        }
    }
}

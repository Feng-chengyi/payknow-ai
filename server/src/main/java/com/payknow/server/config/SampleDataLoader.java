package com.payknow.server.config;

import com.payknow.server.entity.ChunkEntity;
import com.payknow.server.entity.DocumentEntity;
import com.payknow.server.mapper.ChunkMapper;
import com.payknow.server.mapper.DocumentMapper;
import com.payknow.server.service.ChunkingService;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * 示例知识库种子加载器。
 *
 * <p>设计意图：
 * 1. 样本文档由 server/scripts/extract_samples.js 从 web/data.js 无损导出，正文逐字节一致；
 * 2. 切分与元数据抽取统一委托 ChunkingService，避免与 P1 评测/上传出现两套实现；
 * 3. 以 name 唯一键判重：内容相同则直接跳过，内容不同则升版并重建 chunks，
 *    因此启动多次或测试重复调用都不会产生重复行（幂等），且同名更新保持 documents.id 不变。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class SampleDataLoader implements ApplicationRunner {

    private static final ResourcePatternResolver RESOURCE_RESOLVER = new PathMatchingResourcePatternResolver();

    private final DocumentMapper documentMapper;
    private final ChunkMapper chunkMapper;
    private final ChunkingService chunkingService;
    private final PayKnowProperties properties;

    public SampleDataLoader(DocumentMapper documentMapper,
                            ChunkMapper chunkMapper,
                            ChunkingService chunkingService,
                            PayKnowProperties properties) {
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
        this.chunkingService = chunkingService;
        this.properties = properties;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (properties.getSeed().isEnabled()) {
            loadSamples(properties.getSeed().getScene());
        }
    }

    /**
     * 载入指定场景的示例文档与其条款片段（幂等）。
     *
     * @param scene 场景键：payment / service / compliance
     * @return 实际处理（新增或升版）的文档数量；内容未变的文档不重复写入
     */
    @Transactional
    public int loadSamples(String scene) {
        if (scene == null || scene.isBlank()) {
            throw new IllegalArgumentException("场景键不能为空");
        }
        List<SampleDoc> sampleDocs = readSceneSamples(scene);
        int processed = 0;
        for (SampleDoc sample : sampleDocs) {
            String name = sample.name();
            String content = sample.content();
            DocumentEntity existing = documentMapper.findByName(name);
            // 内容逐字相同即视为已入库，直接跳过，保证幂等
            if (existing != null && Objects.equals(existing.getContent(), content)) {
                continue;
            }
            ChunkingService.DocumentMeta meta = chunkingService.extractMeta(content);
            LocalDateTime now = LocalDateTime.now();
            DocumentEntity document = new DocumentEntity();
            document.setName(name);
            document.setContent(content);
            document.setScene(scene);
            document.setSourceType("SAMPLE");
            document.setVisibility("PUBLIC");
            document.setStatus("已入库");
            document.setDocVersion(meta.docVersion());
            document.setEffectiveLabel(meta.effectiveLabel());
            document.setScope(meta.scope());
            document.setExpiryDate(meta.expiryDate());

            if (existing == null) {
                document.setVersion(1);
                document.setCreatedBy(properties.getSeed().getCreatedBy());
                document.setCreatedAt(now);
                document.setUpdatedAt(now);
                documentMapper.insert(document);
            } else {
                document.setId(existing.getId());
                document.setVersion(existing.getVersion() + 1);
                document.setCreatedBy(existing.getCreatedBy());
                document.setCreatedAt(existing.getCreatedAt());
                document.setUpdatedAt(now);
                documentMapper.updateByName(document);
                chunkMapper.deleteByDocumentId(existing.getId());
            }

            List<ChunkingService.ChunkDraft> drafts = chunkingService.split(name, content);
            List<ChunkEntity> chunks = new ArrayList<>(drafts.size());
            for (int sequence = 0; sequence < drafts.size(); sequence++) {
                ChunkingService.ChunkDraft draft = drafts.get(sequence);
                ChunkEntity chunk = new ChunkEntity();
                chunk.setDocumentId(document.getId());
                chunk.setSequence(sequence);
                chunk.setDocumentName(name);
                chunk.setHeadingPath(draft.headingPath());
                chunk.setClause(draft.clause());
                chunk.setText(draft.text());
                chunk.setCreatedAt(now);
                chunks.add(chunk);
            }
            if (!chunks.isEmpty()) {
                chunkMapper.insertBatch(chunks);
            }
            processed++;
        }
        return processed;
    }

    /** 读取 classpath 下指定场景的全部 Markdown 样本文档，按文件名排序保证顺序稳定。 */
    public static List<SampleDoc> readSceneSamples(String scene) {
        try {
            Resource[] resources = RESOURCE_RESOLVER.getResources("classpath*:samples/" + scene + "/*.md");
            List<SampleDoc> docs = new ArrayList<>();
            for (Resource resource : Arrays.stream(resources)
                    .sorted(Comparator.comparing(r -> Objects.toString(r.getFilename(), "")))
                    .toList()) {
                String name = resource.getFilename();
                if (name != null && !name.isBlank()) {
                    docs.add(new SampleDoc(name, readUtf8(resource)));
                }
            }
            return docs;
        } catch (IOException e) {
            throw new IllegalStateException("读取示例文档目录失败，scene=" + scene, e);
        }
    }

    /** 以 UTF-8 原样读取资源字节，不做行尾或空白归一化，保证 SHA-256 与 web/data.js 一致。 */
    private static String readUtf8(Resource resource) {
        try (InputStream inputStream = resource.getInputStream()) {
            return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取示例文档内容失败，file=" + resource.getFilename(), e);
        }
    }

    /** 一份样本文档（文件名 + 原文）。 */
    public record SampleDoc(String name, String content) {
    }
}

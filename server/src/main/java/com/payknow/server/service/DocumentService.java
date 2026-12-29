package com.payknow.server.service;

import com.payknow.server.RegexPatterns;
import com.payknow.server.config.SampleDataLoader;
import com.payknow.server.dto.DocumentVO;
import com.payknow.server.entity.ChunkEntity;
import com.payknow.server.entity.DocumentEntity;
import com.payknow.server.mapper.ChunkMapper;
import com.payknow.server.mapper.DocumentMapper;
import com.payknow.server.security.UserPrincipal;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 文档增删改查、示例包加载与有效期状态判定。
 *
 * <p>所有会改变知识库的操作都在事务提交后重建 RetrievalIndex 快照，
 * 保证「数据库已提交」与「检索可见」原子同步；同名覆盖走 update 而非 delete+insert，
 * 保持 documents.id 插入位置与 JS Map 顺序一致。
 */
@Service
public class DocumentService {

    private static final ZoneId EXPIRY_ZONE = ZoneId.of("Asia/Shanghai");

    private final DocumentMapper documentMapper;
    private final ChunkMapper chunkMapper;
    private final ChunkingService chunkingService;
    private final SampleDataLoader sampleDataLoader;
    private final RetrievalIndex retrievalIndex;
    private final DocumentAccessGuard accessGuard;

    public DocumentService(DocumentMapper documentMapper,
                           ChunkMapper chunkMapper,
                           ChunkingService chunkingService,
                           SampleDataLoader sampleDataLoader,
                           RetrievalIndex retrievalIndex,
                           DocumentAccessGuard accessGuard) {
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
        this.chunkingService = chunkingService;
        this.sampleDataLoader = sampleDataLoader;
        this.retrievalIndex = retrievalIndex;
        this.accessGuard = accessGuard;
    }

    /** 按 documents.id 升序返回当前角色可见的文档视图。 */
    public List<DocumentVO> listDocuments(UserPrincipal user) {
        List<DocumentVO> result = new ArrayList<>();
        for (DocumentEntity entity : documentMapper.findAllVisible(accessGuard.allowedVisibilities(user))) {
            result.add(toVO(entity));
        }
        return result;
    }

    /** 包级私有兼容入口：回落最小 PUBLIC 视图；HTTP 路径必须传 UserPrincipal。 */
    @Deprecated
    List<DocumentVO> listDocuments() {
        return listDocuments(null);
    }

    /** 返回某文档的全部条款片段；越权访问返回 40301。 */
    public List<Map<String, Object>> getChunks(Long id, UserPrincipal user) {
        DocumentEntity document = documentMapper.findByIdVisible(id, accessGuard.allowedVisibilities(user));
        if (document == null) {
            throw new AccessDeniedException("无权访问该文档，id=" + id);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (ChunkEntity chunk : chunkMapper.findByDocumentId(id)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sequence", chunk.getSequence());
            row.put("document", chunk.getDocumentName());
            row.put("heading_path", chunk.getHeadingPath());
            row.put("clause", chunk.getClause());
            row.put("text", chunk.getText());
            result.add(row);
        }
        return result;
    }

    /**
     * 新增或覆盖同名文档，语义对齐 web/app.js:216-233 KnowledgeBase.addDocument。
     *
     * @param name       文件名（仅 .md / .txt）
     * @param content    UTF-8 正文
     * @param sourceType SAMPLE / UPLOADED
     * @return 入库后的文档视图
     */
    @Transactional
    public DocumentVO addDocument(String name, String content, String sourceType,
                                  String visibility, String createdBy, UserPrincipal user) {
        String visibilityLevel = visibility == null || visibility.isBlank()
                ? DocumentAccessGuard.PUBLIC : visibility;
        accessGuard.checkUploadVisibility(user, visibilityLevel);
        String fileName = name == null ? "" : name;
        String body = content == null ? "" : content;
        if (!fileName.toLowerCase(Locale.ROOT).endsWith(".md")
                && !fileName.toLowerCase(Locale.ROOT).endsWith(".txt")) {
            throw new IllegalArgumentException("仅支持 .md / .txt 文件（演示版不支持 PDF）");
        }
        if (RegexPatterns.jsTrim(body).isEmpty()) {
            throw new IllegalArgumentException("文件为空，未建立索引");
        }
        List<ChunkingService.ChunkDraft> drafts = chunkingService.split(fileName, body);
        if (drafts.isEmpty()) {
            throw new IllegalArgumentException("未切分出有效片段，未建立索引");
        }

        DocumentEntity existing = documentMapper.findByName(fileName);
        accessGuard.checkModifyDocument(user, existing);
        if (existing != null && Objects.equals(existing.getContent(), body)) {
            return toVO(existing);
        }
        ChunkingService.DocumentMeta meta = chunkingService.extractMeta(body);
        java.time.LocalDateTime now = java.time.LocalDateTime.now();

        DocumentEntity document = new DocumentEntity();
        document.setName(fileName);
        document.setContent(body);
        document.setSourceType(sourceType == null ? "UPLOADED" : sourceType);
        document.setScene("payment");
        document.setVisibility(visibilityLevel);
        document.setStatus("已入库");
        document.setDocVersion(meta.docVersion());
        document.setEffectiveLabel(meta.effectiveLabel());
        document.setScope(meta.scope());
        document.setExpiryDate(meta.expiryDate());

        if (existing == null) {
            document.setVersion(1);
            // createdBy 只取 JWT sub，绝不信任请求体
            document.setCreatedBy(createdBy == null ? "unknown" : createdBy);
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

        List<ChunkEntity> chunks = new ArrayList<>(drafts.size());
        for (int sequence = 0; sequence < drafts.size(); sequence++) {
            ChunkingService.ChunkDraft draft = drafts.get(sequence);
            ChunkEntity chunk = new ChunkEntity();
            chunk.setDocumentId(document.getId());
            chunk.setSequence(sequence);
            chunk.setDocumentName(fileName);
            chunk.setHeadingPath(draft.headingPath());
            chunk.setClause(draft.clause());
            chunk.setText(draft.text());
            chunk.setCreatedAt(now);
            chunks.add(chunk);
        }
        chunkMapper.insertBatch(chunks);
        refreshIndexAfterCommit();
        return toVO(document);
    }

    /** 删除当前角色可见的文档（chunks 级联删除）并刷新索引；OPERATOR 不可删 ADMIN_ONLY。 */
    @Transactional
    public DocumentVO deleteDocument(Long id, UserPrincipal user) {
        DocumentEntity existing = documentMapper.findByIdVisible(id, accessGuard.allowedVisibilities(user));
        if (existing == null) {
            throw new AccessDeniedException("无权访问该文档，id=" + id);
        }
        accessGuard.checkModifyDocument(user, existing);
        documentMapper.deleteByName(existing.getName());
        refreshIndexAfterCommit();
        return toVO(existing);
    }

    /**
     * 载入示例文档包，mode=merge 时保留已有文档，mode=replace 时先清空再载入。
     *
     * @param mode  merge / replace，默认 merge
     * @param scene payment / service / compliance，默认 payment
     * @return 载入后的全部文档列表
     */
    @Transactional
    public List<DocumentVO> loadSamples(String mode, String scene, UserPrincipal user) {
        accessGuard.checkUploadVisibility(user, DocumentAccessGuard.PUBLIC);
        String normalizedMode = mode == null || mode.isBlank() ? "merge" : mode;
        String normalizedScene = scene == null || scene.isBlank() ? "payment" : scene;
        if (!"merge".equals(normalizedMode) && !"replace".equals(normalizedMode)) {
            throw new IllegalArgumentException("mode 仅支持 merge 或 replace");
        }
        if ("replace".equals(normalizedMode)) {
            // 只清空当前角色可见文档，避免 OPERATOR 的 replace 误删 ADMIN_ONLY 文档
            documentMapper.deleteVisible(accessGuard.allowedVisibilities(user));
        }
        sampleDataLoader.loadSamples(normalizedScene);
        refreshIndexAfterCommit();
        return listDocuments(user);
    }

    /**
     * 文档有效期状态，与 web/app.js:292-298 docExpiryStatus 等价。
     *
     * <p>到期时刻按北京时间当日 23:59:59 计算，days = ceil((end - now) / 86400000)。
     *
     * @param expiry 有效期字符串 yyyy-MM-dd，可为空
     * @param now    当前时刻
     * @return 含 state/label（及 days）的视图
     */
    public Map<String, Object> expiryStatus(String expiry, Instant now) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (expiry == null || expiry.isBlank()) {
            result.put("state", "none");
            result.put("label", "未标有效期");
            return result;
        }
        LocalDate expiryDate = LocalDate.parse(expiry);
        ZonedDateTime end = expiryDate.atTime(23, 59, 59).atZone(EXPIRY_ZONE);
        long diffMillis = end.toInstant().toEpochMilli() - now.toEpochMilli();
        long days = (long) Math.ceil(diffMillis / 86400000.0);
        if (days < 0) {
            result.put("state", "expired");
            result.put("label", "已过期 " + (-days) + " 天");
            result.put("days", days);
        } else if (days <= 30) {
            result.put("state", "expiring");
            result.put("label", days + " 天后到期");
            result.put("days", days);
        } else {
            result.put("state", "valid");
            result.put("label", "有效期至 " + expiry);
            result.put("days", days);
        }
        return result;
    }

    /** 事务提交后才刷新全库检索快照；无事务时立即刷新。 */
    private void refreshIndexAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    retrievalIndex.rebuildFromDatabase();
                }
            });
        } else {
            retrievalIndex.rebuildFromDatabase();
        }
    }

    private DocumentVO toVO(DocumentEntity entity) {
        DocumentVO vo = new DocumentVO();
        vo.setId(entity.getId());
        vo.setName(entity.getName());
        vo.setVersion(entity.getVersion());
        vo.setSourceType(entity.getSourceType());
        vo.setScene(entity.getScene());
        vo.setVisibility(entity.getVisibility());
        vo.setDocVersion(entity.getDocVersion());
        vo.setEffectiveLabel(entity.getEffectiveLabel());
        vo.setScope(entity.getScope());
        vo.setExpiryDate(entity.getExpiryDate());
        vo.setStatus(entity.getStatus());
        vo.setCreatedBy(entity.getCreatedBy());
        vo.setUpdatedAt(entity.getUpdatedAt());
        vo.setChunkCount(chunkMapper.findByDocumentId(entity.getId()).size());
        return vo;
    }
}

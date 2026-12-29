package com.payknow.server.entity;

import java.time.LocalDateTime;

/**
 * 条款级切分片段（chunks）实体。
 *
 * <p>sequence 从 0 开始递增，严格复刻 web/app.js 的 chunkDocument + flatMap 顺序；
 * 不存储 _tf / _matchReasons 等前端运行时倒排字段，那些字段由 P1 检索阶段实时计算。
 */
public class ChunkEntity {

    private Long id;
    private Long documentId;
    private int sequence;
    private String documentName = "";
    private String headingPath = "";
    private String clause = "";
    private String text = "";
    /** 联表查询时由 documents.visibility 回填，仅用于构建分层快照，不写入 chunks 表。 */
    private String visibility = "PUBLIC";
    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getDocumentId() {
        return documentId;
    }

    public void setDocumentId(Long documentId) {
        this.documentId = documentId;
    }

    public int getSequence() {
        return sequence;
    }

    public void setSequence(int sequence) {
        this.sequence = sequence;
    }

    public String getDocumentName() {
        return documentName;
    }

    public void setDocumentName(String documentName) {
        this.documentName = documentName == null ? "" : documentName;
    }

    public String getHeadingPath() {
        return headingPath;
    }

    public void setHeadingPath(String headingPath) {
        this.headingPath = headingPath == null ? "" : headingPath;
    }

    public String getClause() {
        return clause;
    }

    public void setClause(String clause) {
        this.clause = clause == null ? "" : clause;
    }

    public String getText() {
        return text;
    }

    public void setText(String text) {
        this.text = text == null ? "" : text;
    }

    public String getVisibility() {
        return visibility;
    }

    public void setVisibility(String visibility) {
        this.visibility = visibility == null ? "PUBLIC" : visibility;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}

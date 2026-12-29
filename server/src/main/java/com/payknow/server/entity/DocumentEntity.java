package com.payknow.server.entity;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 知识库文档主表（documents）实体。
 *
 * <p>以 name 作为业务唯一键，对齐前端 JavaScript 中以文件名为 Map 键的同名覆盖语义；
 * 元数据字段来自文档正文头部的四段正则抽取，用于后续可见性与时效过滤。
 */
public class DocumentEntity {

    private Long id;
    private String name = "";
    private String content = "";
    private int version = 1;
    private String sourceType = "SAMPLE";
    private String scene = "payment";
    private String visibility = "PUBLIC";
    private String docVersion;
    private String effectiveLabel;
    private String scope;
    private LocalDate expiryDate;
    private String status = "已入库";
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name == null ? "" : name;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content == null ? "" : content;
    }

    public int getVersion() {
        return version;
    }

    public void setVersion(int version) {
        this.version = version;
    }

    public String getSourceType() {
        return sourceType;
    }

    public void setSourceType(String sourceType) {
        this.sourceType = sourceType;
    }

    public String getScene() {
        return scene;
    }

    public void setScene(String scene) {
        this.scene = scene;
    }

    public String getVisibility() {
        return visibility;
    }

    public void setVisibility(String visibility) {
        this.visibility = visibility;
    }

    public String getDocVersion() {
        return docVersion;
    }

    public void setDocVersion(String docVersion) {
        this.docVersion = docVersion;
    }

    public String getEffectiveLabel() {
        return effectiveLabel;
    }

    public void setEffectiveLabel(String effectiveLabel) {
        this.effectiveLabel = effectiveLabel;
    }

    public String getScope() {
        return scope;
    }

    public void setScope(String scope) {
        this.scope = scope;
    }

    public LocalDate getExpiryDate() {
        return expiryDate;
    }

    public void setExpiryDate(LocalDate expiryDate) {
        this.expiryDate = expiryDate;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}

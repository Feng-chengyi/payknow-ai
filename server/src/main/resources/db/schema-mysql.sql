-- MySQL 8 建表脚本（mysql profile，需先手工执行）
-- 与 schema-h2.sql 字段逐一对应，共四张表；CLOB 对应 LONGTEXT，字符集统一 utf8mb4。

CREATE TABLE IF NOT EXISTS documents (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(255) NOT NULL,
    content LONGTEXT NOT NULL,
    version INT NOT NULL DEFAULT 1,
    source_type VARCHAR(16) NOT NULL,
    scene VARCHAR(32) NOT NULL DEFAULT 'payment',
    visibility VARCHAR(16) NOT NULL DEFAULT 'PUBLIC',
    doc_version VARCHAR(64),
    effective_label VARCHAR(64),
    scope VARCHAR(255),
    expiry_date DATE,
    status VARCHAR(16) NOT NULL DEFAULT '已入库',
    created_by VARCHAR(64),
    created_at TIMESTAMP,
    updated_at TIMESTAMP,
    CONSTRAINT uk_documents_name UNIQUE (name),
    KEY idx_documents_visibility_scene (visibility, scene),
    KEY idx_documents_expiry (expiry_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='知识库文档主表';

CREATE TABLE IF NOT EXISTS chunks (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    document_id BIGINT NOT NULL,
    sequence INT NOT NULL,
    document_name VARCHAR(255) NOT NULL,
    heading_path VARCHAR(512) NOT NULL,
    clause VARCHAR(128) NOT NULL,
    text LONGTEXT NOT NULL,
    created_at TIMESTAMP,
    KEY idx_chunks_document_seq (document_id, sequence),
    KEY idx_chunks_clause (clause),
    CONSTRAINT fk_chunks_document FOREIGN KEY (document_id) REFERENCES documents (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='条款级切分片段';

-- 模型用量、耗时、回退原因并入问答记录，避免额外建第五张表
CREATE TABLE IF NOT EXISTS qa_records (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    question LONGTEXT,
    behavior VARCHAR(24),
    answer LONGTEXT,
    confidence DECIMAL(10,4),
    tier VARCHAR(64),
    citations_json LONGTEXT,
    handoff_json LONGTEXT,
    route VARCHAR(16),
    model_name VARCHAR(128),
    prompt_tokens INT,
    completion_tokens INT,
    total_tokens INT,
    estimated_tokens INT,
    model_duration_ms BIGINT,
    model_status VARCHAR(24),
    fallback_reason VARCHAR(255),
    user_id VARCHAR(64),
    role VARCHAR(16),
    scene VARCHAR(32),
    created_at TIMESTAMP,
    KEY idx_qa_created_at (created_at),
    KEY idx_qa_user_created (user_id, created_at),
    KEY idx_qa_behavior (behavior),
    KEY idx_qa_model_status (model_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='问答与模型用量记录';

-- append-only 审计日志：只插入，不提供更新与删除接口
CREATE TABLE IF NOT EXISTS audit_logs (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    event_time TIMESTAMP,
    actor VARCHAR(64),
    role VARCHAR(16),
    scene VARCHAR(32),
    action VARCHAR(64),
    detail VARCHAR(1024),
    ip VARCHAR(64),
    result VARCHAR(16),
    KEY idx_audit_event_time (event_time),
    KEY idx_audit_actor_time (actor, event_time),
    KEY idx_audit_action_time (action, event_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='只追加审计日志';

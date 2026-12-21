-- V15 (MySQL 版): 知识库 —— kb_library + kb_document（语义同 db/migration/V15）。
-- 列长度按实体 @Column(length=...) 逐列对齐：Hibernate validate 会比对 varchar 长度之外的类型，
-- 但长度本身也保持一致以免未来加字段时误导。created_at 用 DATETIME(6) 对齐 LocalDateTime。

CREATE TABLE kb_library (
    id          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id     BIGINT,
    name        VARCHAR(100) NOT NULL,
    visibility  VARCHAR(20)  NOT NULL,
    description VARCHAR(500),
    created_at  DATETIME(6)  NOT NULL,
    CONSTRAINT chk_kb_library_visibility CHECK (visibility IN ('PUBLIC','PRIVATE')),
    KEY ix_kb_library_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE kb_document (
    id           BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    library_id   BIGINT       NOT NULL,
    user_id      BIGINT       NOT NULL,
    upload_id    VARCHAR(64)  NOT NULL,
    file_name    VARCHAR(255) NOT NULL,
    file_size    BIGINT       NOT NULL,
    content_type VARCHAR(100),
    object_key   VARCHAR(500) NOT NULL,
    status       VARCHAR(20)  NOT NULL,
    part_count   INT          NOT NULL DEFAULT 0,
    chunk_count  INT          NOT NULL DEFAULT 0,
    error        VARCHAR(500),
    created_at   DATETIME(6)  NOT NULL,
    CONSTRAINT fk_kb_document_library FOREIGN KEY (library_id) REFERENCES kb_library (id) ON DELETE CASCADE,
    CONSTRAINT chk_kb_document_status CHECK (status IN ('UPLOADING','PROCESSING','READY','FAILED')),
    UNIQUE KEY ux_kb_document_upload (upload_id),
    KEY ix_kb_document_library (library_id),
    KEY ix_kb_document_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

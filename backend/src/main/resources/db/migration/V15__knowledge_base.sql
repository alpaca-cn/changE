-- V15: 知识库（P3 / P4）—— kb_library + kb_document 两张表。
--
-- ## 为什么 kb_document 上直接有 upload_id，而不是另建一张 kb_upload
--
-- 一次分片上传只对应一篇文档。上传会话要记的东西（最终对象路径、分片数）本来就是
-- 文档的属性；另建一张表只会多一次 join、多一份要清理的过期状态，而且「上传完成了
-- 但文档记录还没建」会变成一个需要额外事务去补的中间态。这里 init 就先插一行
-- status=UPLOADING 的文档，complete 用 upload_id 把它找回来推进状态。
--
-- ## user_id 的含义沿用 V14
--
-- `kb_library.user_id IS NULL` = 公共库（管理员维护、所有人可检索）；
-- 非空 = 该用户的私有库。
--
-- `kb_document.user_id` 是**上传者**，不是「谁有权限看」：公共库里的文档由管理员上传，
-- user_id 记管理员，但它的可见性来自所属 library.visibility=PUBLIC。
-- 权限判断永远以 library 的 visibility + user_id 为准，别拿 document.user_id 当可见性。
--
-- ## status 状态机
--
--   UPLOADING --(complete 合并成功)--> PROCESSING --(解析/向量化成功)--> READY
--                                          \--(任何一步失败)----------> FAILED
--   合并失败也会落到 FAILED（而不是留在 UPLOADING 让用户以为还在传）
--
-- error 只在 FAILED 时有值，存一句人能读懂的中文（截断到 500 字）。
-- chunk_count 是**文本块**数（不是分片数）；分片数记在 part_count 里，complete 时
-- 要靠它逐个 compose 分片——两个数不能共用一个列：分片是上传概念，块是检索概念。
--
-- 索引：
--   ux_kb_document_upload   complete 按 upload_id 找文档，必须唯一
--   ix_kb_library_user      列库时按 user_id 过滤 + 拼公共库
--   ix_kb_document_library  文档列表按库分页
--   ix_kb_document_user     删文档/权限核对时按上传者查

CREATE TABLE kb_library (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id     INTEGER,                              -- NULL = 公共库
    name        TEXT    NOT NULL,
    visibility  TEXT    NOT NULL CHECK (visibility IN ('PUBLIC','PRIVATE')),
    description TEXT,
    created_at  TEXT    NOT NULL
);
CREATE INDEX ix_kb_library_user ON kb_library(user_id);

CREATE TABLE kb_document (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    library_id   INTEGER NOT NULL REFERENCES kb_library(id) ON DELETE CASCADE,
    user_id      INTEGER NOT NULL,
    upload_id    TEXT    NOT NULL,
    file_name    TEXT    NOT NULL,
    file_size    INTEGER NOT NULL,
    content_type TEXT,
    object_key   TEXT    NOT NULL,
    status       TEXT    NOT NULL CHECK (status IN ('UPLOADING','PROCESSING','READY','FAILED')),
    part_count   INTEGER NOT NULL DEFAULT 0,
    chunk_count  INTEGER NOT NULL DEFAULT 0,
    error        TEXT,
    created_at   TEXT    NOT NULL
);
CREATE UNIQUE INDEX ux_kb_document_upload ON kb_document(upload_id);
CREATE INDEX ix_kb_document_library ON kb_document(library_id);
CREATE INDEX ix_kb_document_user ON kb_document(user_id);

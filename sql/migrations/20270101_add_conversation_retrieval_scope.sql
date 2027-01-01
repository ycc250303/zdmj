-- 在同一停写窗口内新增字段、回填并校验检索范围，再执行 20270101_drop_conversation_config.sql。
BEGIN;
SET LOCAL lock_timeout = '5s';
ALTER TABLE conversations
    ADD COLUMN use_system_knowledge BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN rag_document_ids BIGINT[],
    ADD COLUMN config_version BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_conversations_config_version CHECK (config_version >= 0),
    ADD CONSTRAINT ck_conversations_rag_document_ids CHECK (
        rag_document_ids IS NULL OR cardinality(rag_document_ids) = 0 OR
        (array_ndims(rag_document_ids) = 1 AND array_lower(rag_document_ids, 1) = 1
            AND array_position(rag_document_ids, NULL) IS NULL AND 0 < ALL (rag_document_ids))
    );
COMMIT;

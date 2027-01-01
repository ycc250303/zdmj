-- 仅用于已完成检索范围回填的数据库。校验失败时整笔事务回滚。
BEGIN;
SET LOCAL lock_timeout = '5s';

-- 删除列时 PostgreSQL 会一并移除引用该列的临时校验约束。
ALTER TABLE public.conversations
    ADD CONSTRAINT ck_conversations_scope_migrated CHECK (
        (config IS NULL OR jsonb_typeof(config) IN ('object', 'null'))
        AND COALESCE(NULLIF(config->'useSystemKnowledge', 'null'::jsonb), 'false'::jsonb)
            = to_jsonb(use_system_knowledge)
        AND NULLIF(config->'ragDocumentIds', 'null'::jsonb)
            IS NOT DISTINCT FROM to_jsonb(rag_document_ids)
    );

ALTER TABLE public.conversations DROP COLUMN config RESTRICT;
COMMIT;

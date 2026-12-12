-- 删除知识文档来源类型，文档归属及使用范围继续由 scope 与 user_id 确定。
BEGIN;
SET LOCAL lock_timeout = '5s';
ALTER TABLE knowledge_documents DROP COLUMN IF EXISTS type;
COMMIT;

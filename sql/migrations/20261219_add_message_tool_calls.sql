-- 助手消息按调用顺序保存工具快照，历史消息保持为空。
BEGIN;
SET LOCAL lock_timeout = '5s';
ALTER TABLE messages ADD COLUMN IF NOT EXISTS tool_calls JSONB;
COMMIT;

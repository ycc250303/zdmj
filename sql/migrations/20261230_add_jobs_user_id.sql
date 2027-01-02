-- 岗位增加创建者归属，已有岗位归为系统自带岗位。
BEGIN;
SET LOCAL lock_timeout = '5s';
ALTER TABLE jobs ADD COLUMN user_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE jobs ALTER COLUMN user_id DROP DEFAULT;
COMMENT ON COLUMN jobs.user_id IS '创建岗位的用户编号，0表示系统自带岗位';
CREATE INDEX idx_jobs_user_id_updated_at ON jobs (user_id, updated_at DESC);
COMMIT;

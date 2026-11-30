-- 执行前须保证公司名称无重复；约束不满足时立即终止，不自动合并公司或岗位引用。
BEGIN;
ALTER TABLE companies ADD CONSTRAINT uk_companies_name UNIQUE (name);
DROP INDEX IF EXISTS idx_companies_name;
COMMIT;

-- 画像、匹配和报告使用修改版本，匹配记录生成输入指纹。
BEGIN;

ALTER TABLE student_capability_profiles
    ADD COLUMN revision BIGINT NOT NULL DEFAULT 1
        CONSTRAINT ck_student_capability_profiles_revision CHECK (revision > 0);

ALTER TABLE job_student_matches
    ADD COLUMN revision BIGINT NOT NULL DEFAULT 1
        CONSTRAINT ck_job_student_matches_revision CHECK (revision > 0),
    ADD COLUMN input_fingerprint VARCHAR(64)
        CONSTRAINT ck_job_student_matches_input_fingerprint
        CHECK (input_fingerprint IS NULL OR input_fingerprint ~ '^[0-9a-f]{64}$');

ALTER TABLE career_development_reports
    ADD COLUMN revision BIGINT NOT NULL DEFAULT 1
        CONSTRAINT ck_career_development_reports_revision CHECK (revision > 0);

COMMENT ON COLUMN student_capability_profiles.revision IS '当前画像修改版本，初始为1，CAS更新成功后递增';
COMMENT ON COLUMN job_student_matches.revision IS '当前匹配修改版本，初始为1，CAS更新成功后递增';
COMMENT ON COLUMN job_student_matches.input_fingerprint IS '岗位、公司、画像及匹配权重生成输入的SHA-256指纹，64位小写十六进制，NULL表示来源尚未记录';
COMMENT ON COLUMN career_development_reports.revision IS '当前报告修改版本，初始为1，正文或检查结果CAS更新成功后递增';

COMMIT;

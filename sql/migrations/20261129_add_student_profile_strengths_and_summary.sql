-- 学生画像完整保存优势亮点与整体能力评价，保留已有内容。
BEGIN;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_attribute
        WHERE attrelid = 'student_capability_profiles'::regclass
          AND NOT attisdropped
          AND ((attname = 'strengths' AND (atttypid <> 'jsonb'::regtype OR attnotnull))
            OR (attname = 'summary' AND (atttypid <> 'text'::regtype OR attnotnull)))
    ) THEN
        RAISE EXCEPTION '能力画像优势和评价字段类型或可空约束与目标结构不一致';
    END IF;
END $$;

ALTER TABLE student_capability_profiles
    ADD COLUMN IF NOT EXISTS strengths JSONB,
    ADD COLUMN IF NOT EXISTS summary TEXT;

ALTER TABLE student_capability_profiles
    ALTER COLUMN strengths DROP DEFAULT,
    ALTER COLUMN summary DROP DEFAULT;

COMMENT ON COLUMN student_capability_profiles.strengths IS '优势亮点字符串数组，NULL表示未记录，空数组表示没有提取到优势';
COMMENT ON COLUMN student_capability_profiles.summary IS '整体能力评价，与画像其他生成结果共同保存，允许为空';

COMMIT;

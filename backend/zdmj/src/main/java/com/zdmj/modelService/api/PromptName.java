package com.zdmj.modelService.api;

import java.util.regex.Pattern;

/** 统一约定生产提示词的名称和类型，岗位方向由调用方传入。 */
public enum PromptName {
    /** 普通对话。 */
    SYSTEM("system"),
    /** 使用检索资料的对话。 */
    KNOWLEDGEBASE_RAG_SYSTEM("knowledgebase-rag-system"),
    /** 检索问题改写。 */
    KNOWLEDGEBASE_QUERY_REWRITE("knowledgebase-query-rewrite"),
    /** 岗位方向识别。 */
    JOB_DETECT("job-detect"),
    /** 简历导入解析。 */
    RESUME_IMPORT_PARSE("resume-import-parse"),
    /** 分岗位的能力画像。 */
    RESUME_ANALYSIS("resume-analysis/"),
    /** 分岗位的人岗匹配。 */
    JOB_STUDENT_MATCH("job-student-match/"),
    /** 职业报告生成。 */
    CAREER_REPORT_GENERATE("career-report/generate"),
    /** 职业报告润色。 */
    CAREER_REPORT_POLISH("career-report/polish"),
    /** 职业报告完整性检查。 */
    CAREER_REPORT_INTEGRITY_CHECK("career-report/integrity-check");

    private static final Pattern ROLE = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    /** 固定名称或以斜线结尾的岗位目录。 */
    private final String path;

    /**
     * 登记业务模板的名称或目录。
     * @param path 固定名称或目录
     */
    PromptName(String path) {
        this.path = path;
    }

    /**
     * 判断当前业务是否使用纯系统消息模板，无参数。
     * @return 普通对话和知识增强对话使用 Text，其余业务使用 Chat
     */
    public boolean isText() {
        return this == SYSTEM || this == KNOWLEDGEBASE_RAG_SYSTEM;
    }

    /**
     * 获取不区分岗位的模板名称，无参数。
     * @return Langfuse 完整名称
     */
    public String key() {
        if (path.endsWith("/")) {
            throw new IllegalStateException("提示词需要岗位方向");
        }
        return path;
    }

    /**
     * 生成能力画像或人岗匹配模板名称。
     * @param slug 已确定的岗位方向标识
     * @return 包含岗位目录的完整名称
     */
    public String forRole(String slug) {
        if (!path.endsWith("/") || !ROLE.matcher(slug).matches()) {
            throw new IllegalArgumentException("岗位提示词名称非法");
        }
        return path + slug;
    }

    /**
     * 根据完整模板名称识别业务，校验岗位目录及方向标识。
     * @param name 完整模板名称
     * @return 对应的业务枚举
     */
    public static PromptName fromKey(String name) {
        for (PromptName prompt : values()) {
            boolean matches = prompt.path.endsWith("/")
                    ? name.startsWith(prompt.path) && ROLE.matcher(name.substring(prompt.path.length())).matches()
                    : prompt.path.equals(name);
            if (matches) {
                return prompt;
            }
        }
        throw new IllegalArgumentException("未登记的提示词名称");
    }
}

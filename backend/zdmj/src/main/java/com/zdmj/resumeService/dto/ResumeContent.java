package com.zdmj.resumeService.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 当前用户的整份简历内容，同时用于导入确认保存请求和完整内容响应。
 *
 * <p>保存请求的所有列表均须显式提供，空列表表示清空栏目，省略或 null 会被拒绝。
 * 查询响应复制各栏目集合，保留既有空值和元素语义。</p>
 *
 * @param skills 技能列表，没有技能时为空列表
 * @param educations 教育经历列表
 * @param careers 工作经历列表
 * @param projects 项目经历列表
 * @param awards 获奖信息列表
 * @param personalInfo 基本信息（姓名、电话、个人主页、意向工作城市），保存请求中可为 null
 */
public record ResumeContent(
        @NotNull(message = "技能列表不能为 null")
        List<@NotNull @Valid ResumeSkill> skills,
        @NotNull(message = "教育经历列表不能为 null")
        List<@NotNull @Valid ResumeEducation> educations,
        @NotNull(message = "工作经历列表不能为 null")
        List<@NotNull @Valid ResumeCareer> careers,
        @NotNull(message = "项目经历列表不能为 null")
        List<@NotNull @Valid ResumeProject> projects,
        @NotNull(message = "获奖信息列表不能为 null")
        List<@NotNull @Valid ResumeAward> awards,
        @Valid
        ResumePersonalInfo personalInfo) {

    /**
     * 构造整份简历内容，独立复制各栏目集合。
     *
     * @param skills 技能列表
     * @param educations 教育经历列表
     * @param careers 工作经历列表
     * @param projects 项目经历列表
     * @param awards 获奖信息列表
     * @param personalInfo 个人基本信息
     */
    public ResumeContent {
        skills = skills == null ? null
                : Collections.unmodifiableList(new ArrayList<>(skills));
        educations = educations == null ? null
                : Collections.unmodifiableList(new ArrayList<>(educations));
        careers = careers == null ? null
                : Collections.unmodifiableList(new ArrayList<>(careers));
        projects = projects == null ? null
                : Collections.unmodifiableList(new ArrayList<>(projects));
        awards = awards == null ? null
                : Collections.unmodifiableList(new ArrayList<>(awards));
    }
}

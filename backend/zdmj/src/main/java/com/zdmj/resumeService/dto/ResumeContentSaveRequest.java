package com.zdmj.resumeService.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.util.List;

/**
 * 导入确认后整体保存当前用户简历内容（技能 + 全部经历）。
 *
 * <p>所有列表均须显式提供；空列表清空栏目，省略或 null 拒绝请求。可选条目字段省略或 null 时清空。</p>
 */
@Data
public class ResumeContentSaveRequest {

    @NotNull(message = "技能列表不能为 null")
    @Valid
    private List<@NotNull SkillRequest> skills;

    @NotNull(message = "教育经历列表不能为 null")
    @Valid
    private List<@NotNull EducationRequest> educations;

    @NotNull(message = "工作经历列表不能为 null")
    @Valid
    private List<@NotNull CareerRequest> careers;

    @NotNull(message = "项目经历列表不能为 null")
    @Valid
    private List<@NotNull ProjectExperienceRequest> projects;

    @NotNull(message = "获奖信息列表不能为 null")
    @Valid
    private List<@NotNull AwardRequest> awards;

    @Valid
    private ResumePersonalInfoDTO personalInfo;
}

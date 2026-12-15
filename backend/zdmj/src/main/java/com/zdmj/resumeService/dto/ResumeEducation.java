package com.zdmj.resumeService.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.zdmj.common.model.CreateGroup;
import com.zdmj.common.model.UpdateGroup;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;

/**
 * 简历教育经历条目，供栏目保存、导入确认和简历查询共同使用。
 * 栏目与导入均采用完整条目写入；必填字段每次提供，可选字段省略或为 null 时清空
 *
 * @param id 教育经历ID 更新已有条目时必填，创建时不需要
 * @param school 学校名称 创建时必填，完整保存时必填
 * @param major 专业名称 创建时必填，完整保存时必填
 * @param degree 学历层次（1: 博士, 2: 硕士, 3: 本科, 4: 大专, 5: 高中, 6: 其他） 创建时必填，完整保存时必填（若提供，取值范围必须为 1-6）
 * @param startDate 入学时间（格式：YYYY-MM-DD，例如：2020-09-01） 创建时必填，完整保存时必填
 * @param endDate 毕业时间（格式：YYYY-MM-DD，例如：2024-06-30） 创建和更新时都可选（在读情况）
 * @param gpa 绩点
 */
public record ResumeEducation(
        @NotNull(message = "教育经历ID不能为空", groups = UpdateGroup.class)
        Long id,
        @NotBlank(message = "学校名称不能为空", groups = CreateGroup.class)
        @Size(max = 255, groups = { CreateGroup.class, UpdateGroup.class }, message = "字段长度不能超过255个字符")
        String school,
        @NotBlank(message = "专业名称不能为空", groups = CreateGroup.class)
        @Size(max = 255, groups = { CreateGroup.class, UpdateGroup.class }, message = "字段长度不能超过255个字符")
        String major,
        @NotNull(message = "学历层次不能为空", groups = CreateGroup.class)
        @Min(value = 1, message = "学历层次不能小于1", groups = { CreateGroup.class, UpdateGroup.class })
        @Max(value = 6, message = "学历层次不能大于6", groups = { CreateGroup.class, UpdateGroup.class })
        Integer degree,
        @NotNull(message = "入学时间不能为空", groups = CreateGroup.class)
        @JsonFormat(pattern = "yyyy-MM-dd")
        LocalDate startDate,
        @JsonFormat(pattern = "yyyy-MM-dd")
        LocalDate endDate,
        @Size(max = 50, groups = { CreateGroup.class, UpdateGroup.class }, message = "字段长度不能超过50个字符")
        String gpa) {
}

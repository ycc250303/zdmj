package com.zdmj.resumeService.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.zdmj.common.model.CreateGroup;
import com.zdmj.common.model.UpdateGroup;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;

/**
 * 获奖信息请求
 *
 * @param id 获奖编号；更新已有条目时必填，创建时不需要
 * @param name 奖项名称。创建时不能为空；完整保存时省略或为 null 清空。
 * @param awardDate 获奖日期，格式为 yyyy-MM-dd；创建时必填
 * @param description 奖项说明；完整保存时省略或为 null 清空
 */
public record AwardRequest(
        @NotNull(message = "获奖信息ID不能为空", groups = UpdateGroup.class)
        Long id,
        @NotBlank(message = "奖项名称不能为空", groups = CreateGroup.class)
        @Size(max = 255, groups = { CreateGroup.class, UpdateGroup.class }, message = "字段长度不能超过255个字符")
        String name,
        @NotNull(message = "获奖时间不能为空", groups = CreateGroup.class)
        @JsonFormat(pattern = "yyyy-MM-dd")
        LocalDate awardDate,
        String description) {
}

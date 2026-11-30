package com.zdmj.resumeService.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 一个简历栏目的完整替换请求。
 * @param items 全部条目；必须提供，空列表清空，元素不得为空；可选字段省略或 null 时清空
 * @param <T> 栏目条目类型
 */
public record ResumeSectionSaveRequest<T>(@NotNull List<@NotNull @Valid T> items) {
    /** 复制请求列表，保留 null 供字段校验拒绝。 */
    public ResumeSectionSaveRequest {
        items = items == null ? null : Collections.unmodifiableList(new ArrayList<>(items));
    }
}

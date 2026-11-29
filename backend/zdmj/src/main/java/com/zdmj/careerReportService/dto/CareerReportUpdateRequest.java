package com.zdmj.careerReportService.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 手动编辑报告请求体
 *
 * @param revision 用户读取报告时取得的正整数版本，必填
 * @param reportContent 手动编辑后的结构化正文。
 */
public record CareerReportUpdateRequest(
        @NotNull @Positive Long revision,
        Map<String, Object> reportContent) {

    /** 复制集合结构，保留既有空值和元素语义。 */
    public CareerReportUpdateRequest {
        reportContent = reportContent == null ? null
                : Collections.unmodifiableMap(new LinkedHashMap<>(reportContent));
    }
}

package com.zdmj.matchService.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;

/**
 * 表示四项匹配权重，对应 job_student_matches.weights。请求中未指定的项沿用岗位默认值。
 *
 * @param basic 基础要求权重
 * @param professionalSkill 职业技能权重
 * @param professionalQuality 职业素养权重
 * @param developmentPotential 发展潜力权重
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MatchWeightConfigResponse(
        BigDecimal basic,
        BigDecimal professionalSkill,
        BigDecimal professionalQuality,
        BigDecimal developmentPotential) {
}

package com.zdmj.matchService.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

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

    /**
     * 按维度代码导出权重，无参数。
     *
     * @return 按基础要求、职业技能、职业素养和发展潜力排列的独立映射
     */
    public Map<String, BigDecimal> toMap() {
        Map<String, BigDecimal> map = new LinkedHashMap<>();
        map.put("basic", basic);
        map.put("professionalSkill", professionalSkill);
        map.put("professionalQuality", professionalQuality);
        map.put("developmentPotential", developmentPotential);
        return map;
    }
}

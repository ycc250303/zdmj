package com.zdmj.matchService.service.impl;

import com.zdmj.jobService.enums.JobRole;
import com.zdmj.matchService.dto.MatchWeightConfigResponse;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

/**
 * 按岗位类型解析默认权重，并对前端传入的自定义权重做校验与归一化。
 *
 * <p>综合分按当前岗位在各维度上的权重加权得到。本工具负责默认权重路由与自定义权重归一化。</p>
 *
 * <p>设计原则：</p>
 * <ul>
 *   <li>各岗位的默认权重之和恰好为 1.0；</li>
 *   <li>前端覆盖时允许仅传部分字段，缺失字段从默认值补齐；</li>
 *   <li>负值或非法值视为 0，最后整体归一化到 1.0；</li>
 *   <li>若全部为 0，则回退默认值，避免出现「全维零权重」。</li>
 * </ul>
 */
public final class MatchWeightResolver {

    private MatchWeightResolver() {
    }

    /** 通用兜底权重：技能 0.40 / 潜力 0.25 / 基础 0.20 / 素养 0.15。 */
    private static final MatchWeightConfigResponse DEFAULT = of("0.20", "0.40", "0.15", "0.25");

    /**
     * 各岗位类型的默认权重表。
     *
     * <p>设计依据：技术岗位整体强调专业技能（≥0.40），算法/AI 岗位发展潜力权重相对更高，
     * 测试岗位职业素养权重适当抬升以反映质量与协作要求。</p>
     */
    private static final Map<JobRole, MatchWeightConfigResponse> ROLE_WEIGHTS = Map.ofEntries(
            Map.entry(JobRole.JAVA, of("0.20", "0.45", "0.15", "0.20")),
            Map.entry(JobRole.FRONTEND, of("0.20", "0.45", "0.15", "0.20")),
            Map.entry(JobRole.CPP, of("0.20", "0.50", "0.10", "0.20")),
            Map.entry(JobRole.SOFTWARE_TEST, of("0.20", "0.35", "0.25", "0.20")),
            Map.entry(JobRole.AI_AGENT, of("0.15", "0.40", "0.10", "0.35")),
            Map.entry(JobRole.ALGORITHM, of("0.20", "0.40", "0.10", "0.30")),
            Map.entry(JobRole.DATA_ANALYST, of("0.20", "0.40", "0.20", "0.20")),
            Map.entry(JobRole.BIG_DATA, of("0.20", "0.45", "0.15", "0.20")),
            Map.entry(JobRole.DEVOPS_SRE, of("0.20", "0.45", "0.20", "0.15")),
            Map.entry(JobRole.CYBERSECURITY, of("0.25", "0.40", "0.20", "0.15")));

    /**
     * 查询岗位方向对应的不可变默认权重。
     *
     * @param role 岗位方向，缺省或未知时采用通用权重
     * @return 四个维度的默认权重
     */
    public static MatchWeightConfigResponse defaultFor(JobRole role) {
        return role == null ? DEFAULT : ROLE_WEIGHTS.getOrDefault(role, DEFAULT);
    }

    /**
     * 合并用户指定的权重和岗位默认权重，并按四个维度的总和归一化。
     *
     * @param role 岗位方向
     * @param override 自定义权重，允许省略整个配置或其中的部分字段
     * @return 各项按四位小数归一化后的权重，总和为零时采用岗位默认权重
     */
    public static MatchWeightConfigResponse resolve(JobRole role, MatchWeightConfigResponse override) {
        MatchWeightConfigResponse base = defaultFor(role);
        MatchWeightConfigResponse weights = override == null ? base : new MatchWeightConfigResponse(
                override.basic() == null ? base.basic() : override.basic(),
                override.professionalSkill() == null ? base.professionalSkill() : override.professionalSkill(),
                override.professionalQuality() == null ? base.professionalQuality() : override.professionalQuality(),
                override.developmentPotential() == null ? base.developmentPotential() : override.developmentPotential());

        BigDecimal basic = nonNegative(weights.basic());
        BigDecimal skill = nonNegative(weights.professionalSkill());
        BigDecimal quality = nonNegative(weights.professionalQuality());
        BigDecimal potential = nonNegative(weights.developmentPotential());
        BigDecimal sum = basic.add(skill).add(quality).add(potential);
        if (sum.signum() == 0) {
            return base;
        }
        return new MatchWeightConfigResponse(
                basic.divide(sum, 4, RoundingMode.HALF_UP),
                skill.divide(sum, 4, RoundingMode.HALF_UP),
                quality.divide(sum, 4, RoundingMode.HALF_UP),
                potential.divide(sum, 4, RoundingMode.HALF_UP));
    }

    /**
     * 计算四个维度的加权综合分。
     *
     * @param weights 本次匹配生效的权重
     * @param basic 基础要求评分
     * @param skill 职业技能评分
     * @param quality 职业素养评分
     * @param potential 发展潜力评分
     * @return 四舍五入后的综合分，范围为 0～100
     */
    public static int weightedOverall(MatchWeightConfigResponse weights, int basic, int skill, int quality, int potential) {
        BigDecimal score = BigDecimal.valueOf(basic).multiply(nonNegative(weights.basic()))
                .add(BigDecimal.valueOf(skill).multiply(nonNegative(weights.professionalSkill())))
                .add(BigDecimal.valueOf(quality).multiply(nonNegative(weights.professionalQuality())))
                .add(BigDecimal.valueOf(potential).multiply(nonNegative(weights.developmentPotential())));
        int rounded = score.setScale(0, RoundingMode.HALF_UP).intValue();
        return Math.max(0, Math.min(100, rounded));
    }

    private static BigDecimal nonNegative(BigDecimal v) {
        if (v == null || v.compareTo(BigDecimal.ZERO) < 0) {
            return BigDecimal.ZERO;
        }
        return v;
    }

    private static MatchWeightConfigResponse of(String basic, String skill, String quality, String potential) {
        return new MatchWeightConfigResponse(
                new BigDecimal(basic),
                new BigDecimal(skill),
                new BigDecimal(quality),
                new BigDecimal(potential));
    }
}

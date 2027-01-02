package com.zdmj.resumeService.dto;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 学生能力画像的不可变结果，供生成、查询、人岗匹配和职业报告共用。
 * @param targetRoleType 后端识别的岗位方向，对应 target_role_type
 * @param professionalSkills 专业技能
 * @param honorsAndAwards 获奖经历
 * @param innovationAbility 创新能力
 * @param learningAbility 学习能力
 * @param pressureResistance 抗压能力
 * @param communicationAbility 沟通能力
 * @param practicalAbility 实践能力
 * @param competitivenessScore 五项评分之和，对应 competitiveness_score，范围 0～100
 * @param scoreDetail 评分明细
 * @param strengths 优势亮点，保留空值及顺序
 * @param suggestions 改进建议，保留空值及顺序
 * @param summary 综合评价
 */
public record StudentProfileSnapshot(
        String targetRoleType,
        String professionalSkills,
        String honorsAndAwards,
        String innovationAbility,
        String learningAbility,
        String pressureResistance,
        String communicationAbility,
        String practicalAbility,
        Integer competitivenessScore,
        StudentCapabilityScoreDetail scoreDetail,
        List<String> strengths,
        List<StudentCapabilitySuggestion> suggestions,
        String summary) {

    /** 使用上述画像字段构造独立的只读结果，保留集合空值、元素和顺序。 */
    public StudentProfileSnapshot {
        strengths = strengths == null ? null : Collections.unmodifiableList(new ArrayList<>(strengths));
        suggestions = suggestions == null ? null : Collections.unmodifiableList(new ArrayList<>(suggestions));
    }
}

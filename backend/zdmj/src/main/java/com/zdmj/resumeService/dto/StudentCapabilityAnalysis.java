package com.zdmj.resumeService.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 岗位专项评估提示词声明的模型输出，岗位方向和总分由业务服务确定。
 *
 * @param professionalSkills 专业技能与简历证据
 * @param honorsAndAwards 获奖经历，兼容 certificates 字段
 * @param innovationAbility 创新能力
 * @param learningAbility 学习能力
 * @param pressureResistance 抗压能力
 * @param communicationAbility 沟通能力
 * @param practicalAbility 实践能力
 * @param scoreDetail 五项评分明细，各项上限分别为 40、20、15、15、10
 * @param strengths 优势亮点，允许缺省或空列表
 * @param suggestions 改进建议，允许缺省或空列表
 * @param summary 综合评价，允许缺省
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record StudentCapabilityAnalysis(
        String professionalSkills,
        @JsonAlias("certificates") String honorsAndAwards,
        String innovationAbility,
        String learningAbility,
        String pressureResistance,
        String communicationAbility,
        String practicalAbility,
        StudentCapabilityScoreDetail scoreDetail,
        List<String> strengths,
        List<StudentCapabilitySuggestion> suggestions,
        String summary) {

    /** 使用上述评估字段构造模型结果，固定优势和建议的顺序并保留空值。 */
    public StudentCapabilityAnalysis {
        strengths = strengths == null ? null : Collections.unmodifiableList(new ArrayList<>(strengths));
        suggestions = suggestions == null ? null : Collections.unmodifiableList(new ArrayList<>(suggestions));
    }
}

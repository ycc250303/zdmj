package com.zdmj.resumeService.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import com.zdmj.common.config.JsonbTypeHandler;
import com.zdmj.common.model.BaseEntity;
import com.zdmj.resumeService.dto.StudentCapabilityScoreDetail;
import com.zdmj.resumeService.dto.StudentCapabilitySuggestion;
import java.math.BigDecimal;
import java.util.List;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 学生就业能力画像实体类
 * 对应数据库表：student_capability_profiles
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "student_capability_profiles", autoResultMap = true)
public class StudentCapabilityProfile extends BaseEntity {
    /**
     * 画像ID（主键，自增）
     */
    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 用户ID
     */
    private Long userId;

    /** 当前画像修改版本，对应 revision；初始为1，CAS 更新成功后递增，必须为正数。 */
    private Long revision;

    /**
     * 专业技能
     */
    private String professionalSkills;

    /**
     * 获奖经历（在校荣誉、竞赛获奖等）
     */
    private String honorsAndAwards;

    /**
     * 创新能力
     */
    private String innovationAbility;

    /**
     * 学习能力
     */
    private String learningAbility;

    /**
     * 抗压能力
     */
    private String pressureResistance;

    /**
     * 沟通能力
     */
    private String communicationAbility;

    /**
     * 实习能力
     */
    private String practicalAbility;

    /**
     * 竞争力评分 (0-100)，由 scoreDetail 五项之和计算
     */
    private Integer competitivenessScore;

    /**
     * 岗位识别置信度（0~1）
     */
    private BigDecimal roleConfidence;

    /**
     * 实际使用的提示词名称
     */
    private String promptName;

    /**
     * 岗位类型展示值（如 software-test）
     */
    private String targetRoleType;

    /** 五项评分明细，对应 score_detail，未提供时为空。 */
    @TableField(typeHandler = JsonbTypeHandler.class)
    private StudentCapabilityScoreDetail scoreDetail;

    /** 有序改进建议，对应 suggestions，未提供时为空，空列表表示没有建议。 */
    @TableField(typeHandler = JsonbTypeHandler.class)
    private List<StudentCapabilitySuggestion> suggestions;

    /** 优势亮点，对应 strengths JSONB 字符串数组；null 表示未提供，空列表表示没有提取到优势。 */
    @TableField(typeHandler = JacksonTypeHandler.class)
    private List<String> strengths;

    /** 整体能力评价，对应 summary TEXT；允许为空，与本次画像其他结果共同保存。 */
    private String summary;
}

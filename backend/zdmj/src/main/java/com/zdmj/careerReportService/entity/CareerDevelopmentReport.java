package com.zdmj.careerReportService.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.zdmj.common.config.JsonbTypeHandler;
import com.zdmj.common.model.BaseEntity;
import com.zdmj.knowledgeService.dto.KnowledgeReference;
import com.zdmj.matchService.dto.JobStudentMatchResponse;
import com.zdmj.resumeService.dto.StudentProfileSnapshot;
import java.util.List;
import java.util.Map;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 职业发展报告实体类
 * 对应数据库表：career_development_reports
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName(value = "career_development_reports", autoResultMap = true)
public class CareerDevelopmentReport extends BaseEntity {

    /**
     * 报告ID（主键，自增）
     */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 当前修改版本，对应 revision；初始为 1，正文或检查结果 CAS 成功后递增。 */
    private Long revision;

    /**
     * 用户ID（逻辑外键：users.id）
     */
    private Long userId;

    /**
     * 岗位ID（逻辑外键：jobs.id）
     */
    private Long jobId;

    /**
     * 人岗匹配记录ID（逻辑外键：job_student_matches.id）
     */
    private Long matchId;

    /** 生成时的学生能力画像，对应 student_profile_snapshot，历史记录可为空。 */
    @TableField(typeHandler = JsonbTypeHandler.class)
    private StudentProfileSnapshot studentProfileSnapshot;

    /** 生成时的匹配结果，对应 match_snapshot，历史记录可为空。 */
    @TableField(typeHandler = JsonbTypeHandler.class)
    private JobStudentMatchResponse matchSnapshot;

    /** 有序知识引用快照，对应 knowledge_sources，历史记录可为空，读取时复核权限。 */
    @TableField(typeHandler = JsonbTypeHandler.class)
    private List<KnowledgeReference> knowledgeSources;

    /** 按章节组织的报告正文，对应非空列 report_content。 */
    @TableField(typeHandler = JsonbTypeHandler.class)
    private Map<String, Object> reportContent;

    /** 完整性检查与质量标记，对应 quality_flags，未检查时可为空。 */
    @TableField(typeHandler = JsonbTypeHandler.class)
    private Map<String, Object> qualityFlags;

    /**
     * 状态：1=草稿/2=已校验/3=已发布/4=校验未通过
     */
    private Integer status;

    /**
     * 完整度评分（0~100）
     */
    private Integer completenessScore;

    /**
     * 实际使用的提示词名称
     */
    private String promptName;
}

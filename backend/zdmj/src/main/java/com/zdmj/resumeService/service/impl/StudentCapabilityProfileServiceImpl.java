package com.zdmj.resumeService.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.document.DocumentTextExtractor;
import com.zdmj.jobService.enums.JobRole;
import com.zdmj.jobService.dto.JobRoleDetectionResult;
import com.zdmj.jobService.service.JobRoleDetectionService;
import com.zdmj.modelService.service.ModelGateway;
import com.zdmj.modelService.dto.ModelRequest;
import com.zdmj.modelService.enums.PromptName;
import com.zdmj.modelService.dto.PromptSpec;
import com.zdmj.modelService.service.UserLlmConfigChecker;
import com.zdmj.resumeService.dto.StudentCapabilityScoreDetail;
import com.zdmj.resumeService.dto.StudentCapabilitySuggestion;
import com.zdmj.resumeService.service.StudentCapabilityProfileService;
import com.zdmj.resumeService.dto.StudentProfileSnapshot;
import com.zdmj.resumeService.dto.VersionedStudentProfile;
import com.zdmj.resumeService.dto.ResumeTextRequest;
import com.zdmj.resumeService.dto.StudentCapabilityAnalysis;
import com.zdmj.resumeService.entity.StudentCapabilityProfile;
import com.zdmj.resumeService.mapper.StudentCapabilityProfileMapper;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

/** 生成和读取学生能力画像，并在保存时校验并发版本。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StudentCapabilityProfileServiceImpl implements StudentCapabilityProfileService {

    private final StudentCapabilityProfileMapper profileMapper;

    /** 上传文件最大提取长度，按 UTF-16 代码单元计数。 */
    private static final int REQUEST_FILE_MAX_EXTRACTED_CHARS = 100_000;

    /** scoreDetail 五项上限，与 resume-analysis 评分标准（40-20-15-15-10）一致 */
    private static final int MAX_PROJECT_EXPERIENCE_SCORE = 40;
    private static final int MAX_SKILL_MATCH_SCORE = 20;
    private static final int MAX_CONTENT_COMPLETENESS_SCORE = 15;
    private static final int MAX_STRUCTURE_CLARITY_SCORE = 15;
    private static final int MAX_EXPRESSION_PROFESSIONALISM_SCORE = 10;

    private final ModelGateway modelGateway;
    private final UserLlmConfigChecker configChecker;
    private final ObjectMapper objectMapper;
    private final DocumentTextExtractor textExtractor;
    private final JobRoleDetectionService roleDetectionService;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    /**
     * 读取当前用户已保存的画像及版本，供匹配和报告固定输入。
     * @param actor 已认证操作者
     * @return 画像编号、版本和不可变内容，不存在时返回 null
     */
    @Override
    public VersionedStudentProfile findVersionedProfile(CurrentActor actor) {
        return versioned(profileMapper.selectOne(new LambdaQueryWrapper<StudentCapabilityProfile>()
                .eq(StudentCapabilityProfile::getUserId, actor.userId())));
    }

    /**
     * 在调用方事务中共享锁定当前用户画像，供保存前复核输入。
     * @param actor 已认证操作者
     * @return 画像编号、版本和不可变内容，不存在时返回 null
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public VersionedStudentProfile lockCurrentProfile(CurrentActor actor) {
        return versioned(profileMapper.selectOne(new LambdaQueryWrapper<StudentCapabilityProfile>()
                .eq(StudentCapabilityProfile::getUserId, actor.userId()).last("FOR SHARE")));
    }

    /**
     * 将已保存画像转换为带版本的不可变输入。
     * @param entity 已保存画像，允许不存在
     * @return 带版本的画像快照，画像不存在时返回 null
     */
    private VersionedStudentProfile versioned(StudentCapabilityProfile entity) {
        if (entity == null) return null;
        return new VersionedStudentProfile(entity.getId(), entity.getRevision(), toSnapshot(entity));
    }

    /**
     * 获取当前用户已保存的画像。
     * @param actor 已认证操作者
     * @return 完整画像
     * @throws BusinessException 当前用户没有画像
     */
    @Override
    public StudentProfileSnapshot getCurrentUserProfile(CurrentActor actor) {
        StudentProfileSnapshot profile = getCurrentUserProfileOrNull(actor);
        if (profile == null) {
            throw new BusinessException(ErrorCode.CAPABILITY_PROFILE_NOT_FOUND);
        }
        return profile;
    }

    /**
     * 查询当前用户已保存的画像。
     * @param actor 已认证操作者
     * @return 完整画像，未生成时返回 null
     */
    @Override
    public StudentProfileSnapshot getCurrentUserProfileOrNull(CurrentActor actor) {
        StudentCapabilityProfile profile = profileMapper.selectOne(new LambdaQueryWrapper<StudentCapabilityProfile>()
                .eq(StudentCapabilityProfile::getUserId, actor.userId()));
        return profile == null ? null : toSnapshot(profile);
    }

    /**
     * 在首次模型调用前读取预期版本，生成后通过短事务执行 CAS 保存。
     * @param actor 已认证操作者，包含用户编号
     * @param reqDTO 简历生成请求DTO
     * @return 能力画像DTO
     * @throws BusinessException 画像在分析期间已被其他请求保存，或模型生成失败
     */
    @Override
    @Transactional(propagation = Propagation.NEVER)
    public StudentProfileSnapshot generateProfile(CurrentActor actor, ResumeTextRequest reqDTO) {
        String sourceText = resolveSourceText(reqDTO);
        configChecker.requireConfig(actor);
        return generateFromText(actor, sourceText);
    }

    /**
     * 从上传文件提取文本后生成画像。文件流在提取结束后关闭，文件内容不落库。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param file 非空简历文件
     * @return 生成后的画像
     * @throws BusinessException 文件为空、无法读取、提取文本为空、生成失败或画像版本冲突
     */
    @Override
    @Transactional(propagation = Propagation.NEVER)
    public StudentProfileSnapshot generateProfile(CurrentActor actor, MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.FILE_EMPTY);
        }
        // 1.文件非空后检查模型配置，避免未配置用户开始文件解析。
        configChecker.requireConfig(actor);
        log.info("从上传文件提取简历文本");
        String extracted;
        try (InputStream input = file.getInputStream()) {
            extracted = textExtractor.extractText(input, REQUEST_FILE_MAX_EXTRACTED_CHARS);
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.FILE_READ_FAILED, exception);
        }
        if (!StringUtils.hasText(extracted)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "提取到的文本为空，无法生成画像");
        }
        return generateFromText(actor, extracted);
    }

    /**
     * 根据纯文本生成学生就业能力画像
     * @param actor 已认证操作者，包含用户编号
     * @param sourceText 简历文本
     * @return 生成后的画像
     * @throws BusinessException 生成失败
     */
    private StudentProfileSnapshot generateFromText(CurrentActor actor, String sourceText) {
        // 1.在模型调用前固定预期版本
        StudentCapabilityProfile existingProfile = profileMapper.selectOne(
                new LambdaQueryWrapper<StudentCapabilityProfile>()
                        .eq(StudentCapabilityProfile::getUserId, actor.userId()));

        // 2.按识别出的岗位方向生成专项评估
        JobRoleDetectionResult resumeRole = detect(actor, sourceText);
        String role = resumeRole.role().slug();
        String promptName = PromptName.RESUME_ANALYSIS.forRole(role);
        log.info("岗位识别: role={}, confidence={}, prompt={}", role, resumeRole.confidence(), promptName);
        StudentCapabilityAnalysis analysis;
        try {
            analysis = modelGateway.generateStructured(actor,
                    new ModelRequest(sourceText, PromptSpec.of(promptName)), StudentCapabilityAnalysis.class);
        } catch (BusinessException e) {
            throw e;
        } catch (IllegalStateException e) {
            throw new BusinessException(ErrorCode.CAPABILITY_PROFILE_GENERATION_FAILED, e);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.CAPABILITY_PROFILE_GENERATION_FAILED,
                    "大模型生成能力画像失败，请稍后重试", e);
        }

        // 3.在事务外完成评分与画像组装，保存成功后返回同一份结果
        StudentProfileSnapshot profile = new StudentProfileSnapshot(role, analysis.professionalSkills(),
                analysis.honorsAndAwards(), analysis.innovationAbility(), analysis.learningAbility(),
                analysis.pressureResistance(), analysis.communicationAbility(), analysis.practicalAbility(),
                computeCompetitivenessScore(analysis.scoreDetail()), analysis.scoreDetail(),
                analysis.strengths(), analysis.suggestions(), analysis.summary());
        StudentCapabilityProfile entity = toEntity(profile);
        entity.setUserId(actor.userId());
        entity.setRoleConfidence(BigDecimal.valueOf(resumeRole.confidence()));
        entity.setPromptName(promptName);
        saveProfile(entity, existingProfile);
        return profile;
    }

    /**
     * 完整保存本次结果，包括将可空字段写为 NULL。竞争失败立即终止，写入异常由短事务回滚。
     *
     * @param profile 已完成转换的模型结果
     * @param expected 首次模型调用前读取的画像；为空表示预期尚不存在
     * @throws BusinessException 预期版本或不存在状态已经变化
     */
    private void saveProfile(StudentCapabilityProfile profile, StudentCapabilityProfile expected) {
        LocalDateTime now = LocalDateTime.now(clock);
        profile.setUpdatedAt(now);
        profile.setCreatedAt(expected == null ? now : expected.getCreatedAt());
        profile.setRevision(expected == null ? 1L : Math.addExact(expected.getRevision(), 1L));
        if (expected != null) {
            profile.setId(expected.getId());
        }
        transactionTemplate.executeWithoutResult(status -> {
            int affected = expected == null ? profileMapper.insertIfAbsent(profile)
                    : profileMapper.replaceIfRevision(profile, expected.getRevision());
            if (affected == 0) {
                throw new BusinessException(ErrorCode.CAPABILITY_PROFILE_GENERATION_CONFLICT);
            }
            if (affected != 1 || profile.getId() == null) {
                throw new IllegalStateException("能力画像保存结果异常");
            }
        });
    }

    /**
     * 读取完整画像，保留已保存的总分及可空字段。
     * @param entity 已保存的画像
     * @return 公开画像结果
     */
    private StudentProfileSnapshot toSnapshot(StudentCapabilityProfile entity) {
        String role = StringUtils.hasText(entity.getTargetRoleType()) ? entity.getTargetRoleType()
                : JobRole.fromPromptName(entity.getPromptName()).slug();
        return new StudentProfileSnapshot(role, entity.getProfessionalSkills(), entity.getHonorsAndAwards(),
                entity.getInnovationAbility(), entity.getLearningAbility(), entity.getPressureResistance(),
                entity.getCommunicationAbility(), entity.getPracticalAbility(), entity.getCompetitivenessScore(),
                readJson(entity.getScoreDetail(), objectMapper.readerFor(StudentCapabilityScoreDetail.class)),
                entity.getStrengths(),
                readJson(entity.getSuggestions(), objectMapper.readerForListOf(StudentCapabilitySuggestion.class)),
                entity.getSummary());
    }

    /**
     * 将本次完整画像映射到允许写入的业务字段。
     * @param profile 已确定岗位方向与总分的画像
     * @return 待补充归属、生成依据与版本的画像实体
     */
    private StudentCapabilityProfile toEntity(StudentProfileSnapshot profile) {
        StudentCapabilityProfile entity = new StudentCapabilityProfile();
        entity.setTargetRoleType(profile.targetRoleType());
        entity.setProfessionalSkills(profile.professionalSkills());
        entity.setHonorsAndAwards(profile.honorsAndAwards());
        entity.setInnovationAbility(profile.innovationAbility());
        entity.setLearningAbility(profile.learningAbility());
        entity.setPressureResistance(profile.pressureResistance());
        entity.setCommunicationAbility(profile.communicationAbility());
        entity.setPracticalAbility(profile.practicalAbility());
        entity.setCompetitivenessScore(profile.competitivenessScore());
        entity.setScoreDetail(toJson(profile.scoreDetail()));
        entity.setStrengths(profile.strengths());
        entity.setSuggestions(toJson(profile.suggestions()));
        entity.setSummary(profile.summary());
        return entity;
    }

    /**
     * 从画像生成请求中读取简历纯文本。
     *
     * @param reqDTO 简历纯文本请求
     * @return 简历文本
     */
    private String resolveSourceText(ResumeTextRequest reqDTO) {
        String sourceText;
        if (StringUtils.hasText(reqDTO.rawText())) {
            log.info("从纯文本解析内容");
            sourceText = reqDTO.rawText();
        } else {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "必须提供简历文本或简历文件");
        }
        if (!StringUtils.hasText(sourceText)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "提取到的文本为空，无法生成画像");
        }
        return sourceText;
    }

    /**
     * 按五项评分的各自上限校验并计算综合竞争力。
     * @param detail 模型评分明细，缺省的分项不计分
     * @return 综合竞争力，取值 0～100
     * @throws BusinessException 任一分项超出合法范围
     */
    private static int computeCompetitivenessScore(StudentCapabilityScoreDetail detail) {
        if (detail == null) {
            return 0;
        }
        return checkedScore(detail.projectExperienceScore(), MAX_PROJECT_EXPERIENCE_SCORE, "projectExperienceScore")
                + checkedScore(detail.skillMatchScore(), MAX_SKILL_MATCH_SCORE, "skillMatchScore")
                + checkedScore(detail.contentCompletenessScore(), MAX_CONTENT_COMPLETENESS_SCORE, "contentCompletenessScore")
                + checkedScore(detail.structureClarityScore(), MAX_STRUCTURE_CLARITY_SCORE, "structureClarityScore")
                + checkedScore(detail.expressionProfessionalismScore(), MAX_EXPRESSION_PROFESSIONALISM_SCORE,
                        "expressionProfessionalismScore");
    }

    /**
     * 确定单项计入综合竞争力的分数。
     * @param score 模型分项，缺省时计零分
     * @param max 该项满分
     * @param fieldName 分项字段名
     * @return 已校验的分数
     */
    private static int checkedScore(Integer score, int max, String fieldName) {
        if (score == null) {
            return 0;
        }
        if (score < 0 || score > max) {
            throw new BusinessException(ErrorCode.CAPABILITY_PROFILE_SCORE_INVALID,
                    String.format("scoreDetail.%s 超出合法范围 0~%d，实际值 %d", fieldName, max, score));
        }
        return score;
    }

    /**
     * 根据简历文本判断岗位画像
     * @param actor 已认证操作者，包含用户编号
     * @param resumeText 简历文本
     * @return 岗位画像
     */
    private JobRoleDetectionResult detect(CurrentActor actor, String resumeText) {
        JobRoleDetectionResult detected = roleDetectionService.detect(actor, resumeText);
        return StringUtils.hasText(resumeText) ? detected
                : new JobRoleDetectionResult(detected.role(), detected.confidence(), "简历文本为空");
    }

    /**
     * 把画像中的评分或建议写成 JSON 文本。空值保持为空列；无法序列化时保留原因并终止当前操作。
     *
     * @param value 评分明细或建议列表，可以为空
     * @return JSON 文本；{@code value} 为空时返回 null
     */
    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException exception) {
            throw new IllegalStateException("能力画像结果无法序列化", exception);
        }
    }

    /**
     * 恢复已保存的评分明细或建议列表。
     * @param raw 画像字段的 JSON 原文
     * @param reader 对应字段的读取器
     * @param <T> 画像字段类型
     * @return 已解析的评分明细或建议列表，未保存时为 null
     */
    private static <T> T readJson(String raw, ObjectReader reader) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        try {
            return reader.readValue(raw);
        } catch (JacksonException exception) {
            throw new IllegalStateException("能力画像结果无法读取", exception);
        }
    }
}

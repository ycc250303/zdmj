package com.zdmj.resumeService.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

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
import com.zdmj.resumeService.dto.StudentCapabilityProfileResponse;
import com.zdmj.resumeService.entity.StudentCapabilityProfile;
import com.zdmj.resumeService.mapper.StudentCapabilityProfileMapper;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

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

    private static final int MAX_COMPETITIVENESS_SCORE = MAX_PROJECT_EXPERIENCE_SCORE + MAX_SKILL_MATCH_SCORE
            + MAX_CONTENT_COMPLETENESS_SCORE + MAX_STRUCTURE_CLARITY_SCORE + MAX_EXPRESSION_PROFESSIONALISM_SCORE;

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
        StudentCapabilityProfileResponse profile = toDto(entity);
        hydrateDtoFromEntity(entity, profile);
        return new VersionedStudentProfile(entity.getId(), entity.getRevision(), snapshot(profile));
    }

    /**
     * 固定画像内容并复制集合，防止调用方修改分析依据。
     * @param profile 已完成字段恢复的画像结果
     * @return 不可变画像内容
     */
    private StudentProfileSnapshot snapshot(StudentCapabilityProfileResponse profile) {
        return new StudentProfileSnapshot(
                profile.getTargetRoleType(),
                profile.getProfessionalSkills(),
                profile.getHonorsAndAwards(),
                profile.getInnovationAbility(),
                profile.getLearningAbility(),
                profile.getPressureResistance(),
                profile.getCommunicationAbility(),
                profile.getPracticalAbility(),
                profile.getCompetitivenessScore(),
                profile.getScoreDetail(),
                profile.getStrengths(),
                profile.getSuggestions(),
                profile.getSummary());
    }

    @Override
    public StudentCapabilityProfileResponse getCurrentUserProfile(CurrentActor actor) {
        StudentCapabilityProfileResponse dto = getCurrentUserProfileOrNull(actor);
        if (dto == null) {
            throw new BusinessException(ErrorCode.CAPABILITY_PROFILE_NOT_FOUND);
        }
        return dto;
    }

    @Override
    public StudentCapabilityProfileResponse getCurrentUserProfileOrNull(CurrentActor actor) {
        Long userId = actor.userId();
        StudentCapabilityProfile profile = profileMapper.selectOne(
                new LambdaQueryWrapper<StudentCapabilityProfile>()
                        .eq(StudentCapabilityProfile::getUserId, userId));
        if (profile == null) {
            return null;
        }
        StudentCapabilityProfileResponse dto = toDto(profile);
        hydrateDtoFromEntity(profile, dto);
        return dto;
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
    public StudentCapabilityProfileResponse generateProfile(CurrentActor actor, ResumeTextRequest reqDTO) {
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
    public StudentCapabilityProfileResponse generateProfile(CurrentActor actor, MultipartFile file) {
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
    private StudentCapabilityProfileResponse generateFromText(CurrentActor actor, String sourceText) {
        // 1. 获取用户ID
        Long userId = actor.userId();
        // 2. 查询用户是否已有画像
        StudentCapabilityProfile existingProfile = profileMapper.selectOne(
                new LambdaQueryWrapper<StudentCapabilityProfile>()
                        .eq(StudentCapabilityProfile::getUserId, userId));

        // 3. 识别岗位方向
        JobRoleDetectionResult resumeRole = detect(actor, sourceText);
        JobRole jobRole = resumeRole.role();
        log.info("岗位识别: role={}, confidence={}", jobRole, resumeRole.confidence());

        // 4. 调用大模型生成能力画像
        log.info("开始调用大模型生成能力画像...");
        StudentCapabilityProfileResponse aiResult;
        try {
            String promptName = PromptName.RESUME_ANALYSIS.forRole(jobRole.slug());
            log.info("使用提示词: {}", promptName);
            aiResult = modelGateway.generateStructured(actor,
                    new ModelRequest(sourceText, PromptSpec.of(promptName)), StudentCapabilityProfileResponse.class);
            normalizeProfileScores(aiResult);
        } catch (BusinessException e) {
            throw e;
        } catch (IllegalStateException e) {
            log.error("能力画像结构化输出失败", e);
            throw new BusinessException(ErrorCode.CAPABILITY_PROFILE_GENERATION_FAILED);
        } catch (Exception e) {
            log.error("大模型生成能力画像失败", e);
            throw new BusinessException(
                    ErrorCode.CAPABILITY_PROFILE_GENERATION_FAILED,
                    "大模型生成能力画像失败，请稍后重试");
        }

        // 5. 插入数据
        StudentCapabilityProfile newProfile = toEntity(aiResult);
        newProfile.setUserId(userId);
        newProfile.setRoleConfidence(BigDecimal.valueOf(resumeRole.confidence()));
        String promptName = PromptName.RESUME_ANALYSIS.forRole(jobRole.slug());
        newProfile.setPromptName(promptName);
        newProfile.setTargetRoleType(jobRole.slug());
        newProfile.setScoreDetail(toJson(aiResult.getScoreDetail()));
        newProfile.setSuggestions(toJson(aiResult.getSuggestions()));

        StudentCapabilityProfileResponse responseDto = toDto(newProfile);
        hydrateDtoFromEntity(newProfile, responseDto);
        saveProfile(newProfile, existingProfile);
        return responseDto;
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

    private static StudentCapabilityProfileResponse toDto(StudentCapabilityProfile entity) {
        if (entity == null) {
            return null;
        }
        StudentCapabilityProfileResponse dto = new StudentCapabilityProfileResponse();
        dto.setTargetRoleType(StringUtils.hasText(entity.getTargetRoleType()) ? entity.getTargetRoleType()
                : JobRole.fromPromptName(entity.getPromptName()).slug());
        dto.setProfessionalSkills(entity.getProfessionalSkills());
        dto.setHonorsAndAwards(entity.getHonorsAndAwards());
        dto.setInnovationAbility(entity.getInnovationAbility());
        dto.setLearningAbility(entity.getLearningAbility());
        dto.setPressureResistance(entity.getPressureResistance());
        dto.setCommunicationAbility(entity.getCommunicationAbility());
        dto.setPracticalAbility(entity.getPracticalAbility());
        dto.setCompetitivenessScore(entity.getCompetitivenessScore());
        dto.setStrengths(entity.getStrengths());
        dto.setSummary(entity.getSummary());
        return dto;
    }

    private static StudentCapabilityProfile toEntity(StudentCapabilityProfileResponse dto) {
        if (dto == null) {
            return null;
        }
        StudentCapabilityProfile entity = new StudentCapabilityProfile();
        entity.setProfessionalSkills(dto.getProfessionalSkills());
        entity.setHonorsAndAwards(dto.getHonorsAndAwards());
        entity.setInnovationAbility(dto.getInnovationAbility());
        entity.setLearningAbility(dto.getLearningAbility());
        entity.setPressureResistance(dto.getPressureResistance());
        entity.setCommunicationAbility(dto.getCommunicationAbility());
        entity.setPracticalAbility(dto.getPracticalAbility());
        entity.setCompetitivenessScore(dto.getCompetitivenessScore());
        entity.setStrengths(dto.getStrengths());
        entity.setSummary(dto.getSummary());
        return entity;
    }

    /**
     * 用已保存的评分和建议补全返回结果。对应列为空时保持为空；内容无法解析时保留原因并终止当前操作。
     *
     * @param entity 已保存的能力画像
     * @param dto 已拷贝扁平字段的返回结果
     */
    private void hydrateDtoFromEntity(StudentCapabilityProfile entity, StudentCapabilityProfileResponse dto) {
        if (entity == null || dto == null) {
            return;
        }
        if (StringUtils.hasText(entity.getScoreDetail())) {
            dto.setScoreDetail(readJson(entity.getScoreDetail(), StudentCapabilityScoreDetail.class));
        }
        if (StringUtils.hasText(entity.getSuggestions())) {
            dto.setSuggestions(readJson(entity.getSuggestions(),
                    new TypeReference<List<StudentCapabilitySuggestion>>() {}));
        }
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
     * 校验 scoreDetail 分项区间并计算 competitivenessScore。
     */
    private void normalizeProfileScores(StudentCapabilityProfileResponse dto) {
        if (dto == null) {
            return;
        }
        validateScoreDetail(dto);
        computeCompetitivenessScore(dto);
        if (dto.getCompetitivenessScore() != null) {
            int normalized = clampScore(dto.getCompetitivenessScore(), 0, MAX_COMPETITIVENESS_SCORE, "competitivenessScore");
            if (!Integer.valueOf(normalized).equals(dto.getCompetitivenessScore())) {
                log.warn("能力画像 competitivenessScore 超出 0~{}，已修正: {} -> {}",
                        MAX_COMPETITIVENESS_SCORE, dto.getCompetitivenessScore(), normalized);
            }
            dto.setCompetitivenessScore(normalized);
        }
    }

    /**
     * 校验 scoreDetail 各分项是否落在 40-20-15-15-10 合法区间；越界则抛出业务异常。
     */
    private void validateScoreDetail(StudentCapabilityProfileResponse dto) {
        StudentCapabilityScoreDetail detail = dto.getScoreDetail();
        if (detail == null) {
            return;
        }
        assertScoreInRange(detail.projectExperienceScore(), MAX_PROJECT_EXPERIENCE_SCORE, "projectExperienceScore");
        assertScoreInRange(detail.skillMatchScore(), MAX_SKILL_MATCH_SCORE, "skillMatchScore");
        assertScoreInRange(detail.contentCompletenessScore(), MAX_CONTENT_COMPLETENESS_SCORE, "contentCompletenessScore");
        assertScoreInRange(detail.structureClarityScore(), MAX_STRUCTURE_CLARITY_SCORE, "structureClarityScore");
        assertScoreInRange(detail.expressionProfessionalismScore(), MAX_EXPRESSION_PROFESSIONALISM_SCORE,
                "expressionProfessionalismScore");
    }

    private void assertScoreInRange(Integer score, int max, String fieldName) {
        if (score == null) {
            return;
        }
        if (score < 0 || score > max) {
            throw new BusinessException(
                    ErrorCode.CAPABILITY_PROFILE_SCORE_INVALID,
                    String.format("scoreDetail.%s 超出合法范围 0~%d，实际值 %d", fieldName, max, score));
        }
    }

    /**
     * 根据 scoreDetail 五项之和计算 competitivenessScore，忽略模型直接返回的总分。
     */
    private void computeCompetitivenessScore(StudentCapabilityProfileResponse dto) {
        if (dto == null) {
            return;
        }
        StudentCapabilityScoreDetail detail = dto.getScoreDetail();
        if (detail != null && hasAnyScoreDetailValue(detail)) {
            int sum = safeScore(detail.projectExperienceScore())
                    + safeScore(detail.skillMatchScore())
                    + safeScore(detail.contentCompletenessScore())
                    + safeScore(detail.structureClarityScore())
                    + safeScore(detail.expressionProfessionalismScore());
            if (dto.getCompetitivenessScore() != null && dto.getCompetitivenessScore() != sum) {
                log.debug("忽略模型返回的 competitivenessScore={}，已按 scoreDetail 重算为 {}",
                        dto.getCompetitivenessScore(), sum);
            }
            dto.setCompetitivenessScore(sum);
            return;
        }
        if (dto.getCompetitivenessScore() != null && dto.getCompetitivenessScore() != 0) {
            log.debug("scoreDetail 为空，忽略模型返回的 competitivenessScore={}", dto.getCompetitivenessScore());
        }
        dto.setCompetitivenessScore(0);
    }

    private static boolean hasAnyScoreDetailValue(StudentCapabilityScoreDetail detail) {
        return detail.projectExperienceScore() != null
                || detail.skillMatchScore() != null
                || detail.contentCompletenessScore() != null
                || detail.structureClarityScore() != null
                || detail.expressionProfessionalismScore() != null;
    }

    private static int safeScore(Integer value) {
        return value == null ? 0 : value;
    }

    private static int clampScore(int value, int min, int max, String fieldName) {
        if (value < min || value > max) {
            return Math.min(max, Math.max(min, value));
        }
        return value;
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

    private <T> T readJson(String raw, Class<T> type) {
        try {
            return objectMapper.readValue(raw, type);
        } catch (JacksonException exception) {
            throw new IllegalStateException("能力画像结果无法读取", exception);
        }
    }

    private <T> T readJson(String raw, TypeReference<T> type) {
        try {
            return objectMapper.readValue(raw, type);
        } catch (JacksonException exception) {
            throw new IllegalStateException("能力画像结果无法读取", exception);
        }
    }
}

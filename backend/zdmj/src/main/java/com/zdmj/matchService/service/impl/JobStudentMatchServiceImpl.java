package com.zdmj.matchService.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.model.PageDTO;
import com.zdmj.common.model.PageParameters;
import com.zdmj.common.model.PageRequests;
import com.zdmj.jobService.dto.JobListItemResponse;
import com.zdmj.jobService.service.JobService;
import com.zdmj.jobService.enums.JobRole;
import com.zdmj.jobService.dto.JobRoleDetectionResult;
import com.zdmj.jobService.service.JobRoleDetectionService;
import com.zdmj.matchService.service.JobStudentMatchService;
import com.zdmj.matchService.dto.JobMatchSnapshot;
import com.zdmj.matchService.dto.MatchReportInput;
import com.zdmj.matchService.dto.MatchDimensionSnapshot;
import com.zdmj.matchService.dto.MatchWeightsSnapshot;
import com.zdmj.matchService.dto.DimensionMatchResponse;
import com.zdmj.matchService.dto.JobStudentMatchGenerateRequest;
import com.zdmj.matchService.dto.JobStudentMatchListItemResponse;
import com.zdmj.matchService.dto.JobStudentMatchResponse;
import com.zdmj.matchService.dto.KeywordMatchResult;
import com.zdmj.matchService.dto.MatchWeightConfigResponse;
import com.zdmj.matchService.entity.JobStudentMatch;
import com.zdmj.matchService.enums.MatchDimension;
import com.zdmj.matchService.mapper.JobStudentMatchMapper;
import com.zdmj.modelService.service.ModelGateway;
import com.zdmj.modelService.dto.ModelRequest;
import com.zdmj.modelService.enums.PromptName;
import com.zdmj.modelService.dto.PromptSpec;
import com.zdmj.modelService.service.UserLlmConfigChecker;
import com.zdmj.resumeService.service.StudentCapabilityProfileService;
import com.zdmj.resumeService.dto.StudentProfileSnapshot;
import com.zdmj.resumeService.dto.VersionedStudentProfile;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/**
 * 人岗匹配分析服务实现。
 *
 * <p>核心思路：按当前岗位描述识别方向，把岗位描述、关键词和学生画像交给模型，按
 * 「基础要求 / 职业技能 / 职业素养 / 发展潜力」四维打分，再用代码重算关键技能匹配率与综合分。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JobStudentMatchServiceImpl implements JobStudentMatchService {

    private final JobStudentMatchMapper matchMapper;

    private final JobService jobService;
    private final JobRoleDetectionService roleDetectionService;
    private final StudentCapabilityProfileService studentCapabilityProfileService;
    private final ModelGateway modelGateway;
    private final UserLlmConfigChecker configChecker;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    /**
     * 确保本人已有该岗位的匹配结果，缺少时按默认权重生成，无返回值。
     * @param actor 已认证操作者
     * @param jobId 岗位编号
     */
    private void ensureMatchExists(CurrentActor actor, Long jobId) {
        if (getOrNull(actor, jobId) == null) {
            generate(actor, jobId, null);
        }
    }

    /**
     * 为报告准备来源一致的输入，缺少匹配时在事务外生成，再以短事务读取快照。
     * @param actor 已认证操作者
     * @param jobId 岗位编号
     * @return 岗位、画像及匹配内容和版本
     */
    @Override
    @Transactional(propagation = Propagation.NEVER)
    public MatchReportInput prepareReportInput(CurrentActor actor, Long jobId) {
        ensureMatchExists(actor, jobId);
        return transactionTemplate.execute(status -> readReportInput(actor, jobId));
    }

    /**
     * 在调用方事务中锁定并复核报告输入，锁保持至调用方提交或回滚。
     * @param actor 已认证操作者
     * @param jobId 岗位编号
     * @return 保存前用于比较的报告输入
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public MatchReportInput lockReportInput(CurrentActor actor, Long jobId) {
        return readReportInput(actor, jobId);
    }

    /**
     * 按固定顺序锁定报告依赖，验证画像归属及匹配来源，发现输入变化立即拒绝。
     * @param actor 已认证操作者
     * @param jobId 岗位编号
     * @return 已验证来源的报告输入
     */
    private MatchReportInput readReportInput(CurrentActor actor, Long jobId) {
        VersionedStudentProfile profile = studentCapabilityProfileService.lockCurrentProfile(actor);
        JobListItemResponse job = jobService.lockAnalysisInput(jobId);
        JobStudentMatch match = matchMapper.selectOne(new LambdaQueryWrapper<JobStudentMatch>()
                .eq(JobStudentMatch::getUserId, actor.userId()).eq(JobStudentMatch::getJobId, jobId).last("FOR SHARE"));
        if (profile == null || job == null || match == null) {
            throw new BusinessException(ErrorCode.MATCH_GENERATION_CONFLICT);
        }
        JobStudentMatchResponse result = toDto(match);
        MatchWeightConfigResponse weights = result.weights();
        if (weights == null || !profile.id().equals(match.getStudentCapabilityProfileId())
                || !fingerprint(job, profile, weights).equals(match.getInputFingerprint())) {
            throw new BusinessException(ErrorCode.MATCH_GENERATION_CONFLICT);
        }
        return new MatchReportInput(job, profile, toSnapshot(result), match.getRevision());
    }

    /**
     * 固定已保存匹配内容，隔离可变权重、维度及证据集合。
     * @param result 已保存的匹配结果
     * @return 不可变匹配快照
     */
    private JobMatchSnapshot toSnapshot(JobStudentMatchResponse result) {
        Map<String, MatchDimensionSnapshot> dimensions = null;
        if (result.dimensions() != null) {
            dimensions = new LinkedHashMap<>();
            for (var entry : result.dimensions().entrySet()) {
                DimensionMatchResponse value = entry.getValue();
                dimensions.put(entry.getKey(), value == null ? null : new MatchDimensionSnapshot(
                        value.getJobSide(), value.getStudentSide(), value.getScore(), value.getGap(), value.getEvidence()));
            }
        }
        MatchWeightConfigResponse weights = result.weights();
        return new JobMatchSnapshot(result.id(), result.jobId(), result.targetRoleType(),
                result.overallScore(), dimensions, weights == null ? null : new MatchWeightsSnapshot(
                        weights.getBasic(), weights.getProfessionalSkill(), weights.getProfessionalQuality(), weights.getDevelopmentPotential()),
                result.matchedHighlights(), result.criticalGaps(), result.matchedKeywords(), result.missingKeywords(),
                result.keySkillMatchRate(), result.summary());
    }

    @Override
    public PageDTO<JobStudentMatchListItemResponse> getMyPage(CurrentActor actor, Integer page, Integer limit) {
        Long userId = actor.userId();
        PageParameters paging = PageRequests.normalize(page, limit);
        IPage<JobStudentMatchListItemResponse> result =
                matchMapper.selectMyMatchPage(PageRequests.toPage(paging), userId);
        return PageDTO.from(result);
    }

    @Override
    public JobStudentMatchResponse getOrNull(CurrentActor actor, Long jobId) {
        Long userId = actor.userId();
        if (jobId == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "jobId不能为空");
        }
        JobStudentMatch match = matchMapper.selectOne(new LambdaQueryWrapper<JobStudentMatch>()
                .eq(JobStudentMatch::getUserId, userId)
                .eq(JobStudentMatch::getJobId, jobId));
        if (match == null) {
            return null;
        }
        return toDto(match);
    }

    /**
     * 生成人岗匹配。读取与模型调用在事务外完成，结果在短事务中复核输入并按预期版本保存。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param jobId 岗位编号
     * @param req   自定义权重，可为 null
     * @return 匹配结果
     */
    @Override
    @Transactional(propagation = Propagation.NEVER)
    public JobStudentMatchResponse generate(CurrentActor actor, Long jobId, JobStudentMatchGenerateRequest req) {
        Long userId = actor.userId();
        if (jobId == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "jobId不能为空");
        }

        // 1. 校验岗位和学生画像，前置条件满足后才调用模型。
        JobStudentMatch expected = findOwned(userId, jobId);
        JobListItemResponse jobDetail = jobService.findAnalysisInput(jobId);
        if (jobDetail == null) {
            throw new BusinessException(ErrorCode.JOB_NOT_FOUND);
        }
        VersionedStudentProfile profileInput = studentCapabilityProfileService.findVersionedProfile(actor);
        if (profileInput == null) {
            throw new BusinessException(ErrorCode.MATCH_PRECONDITION_MISSING);
        }

        // 2.前置资料齐全后检查模型配置，避免进入岗位识别与匹配生成。
        configChecker.requireConfig(actor);
        StudentProfileSnapshot studentProfile = profileInput.profile();

        // 2. 按当前岗位描述识别方向，并解析权重。
        JobRoleDetectionResult detected = roleDetectionService.detect(
                actor, buildJobText(jobDetail));
        JobRole role = detected.role();
        MatchWeightConfigResponse weights = MatchWeightResolver.resolve(
                role, req == null ? null : req.weights());
        String promptName = PromptName.JOB_STUDENT_MATCH.forRole(role.slug());
        log.info("人岗匹配开始: jobId={}, userId={}, role={}, prompt={}", jobId, userId, role, promptName);

        // 3. 拼装模型上下文
        List<String> jobKeywords = jobDetail.keywords() == null
                ? List.of()
                : jobDetail.keywords().stream().filter(StringUtils::hasText).map(String::trim).toList();
        String userMessage = buildUserMessage(jobDetail, studentProfile, weights, jobKeywords);

        // 4. 调用模型输出结构化匹配结果
        JobStudentMatchResponse aiResult;
        try {
            aiResult = modelGateway.generateStructured(actor,
                    new ModelRequest(userMessage, PromptSpec.of(promptName)), JobStudentMatchResponse.class);
        } catch (IllegalStateException e) {
            log.error("人岗匹配结构化输出解析失败 jobId={} userId={}", jobId, userId, e);
            throw new BusinessException(ErrorCode.MATCH_GENERATION_FAILED);
        } catch (Exception e) {
            log.error("人岗匹配 LLM 调用失败 jobId={} userId={}", jobId, userId, e);
            throw new BusinessException(ErrorCode.MATCH_GENERATION_FAILED);
        }
        if (aiResult == null || aiResult.dimensions() == null) {
            throw new BusinessException(ErrorCode.MATCH_GENERATION_FAILED);
        }

        // 5. 重算关键词匹配率与综合分
        Map<String, DimensionMatchResponse> dims = sanitizeDimensions(aiResult.dimensions());
        KeywordMatchResult kw = recomputeKeywordMatch(jobKeywords, aiResult.matchedKeywords(), studentProfile);
        int basicScore = clamp(getDimensionScore(dims, MatchDimension.BASIC));
        int skillScore = clamp(getDimensionScore(dims, MatchDimension.PROFESSIONAL_SKILL));
        int qualityScore = clamp(getDimensionScore(dims, MatchDimension.PROFESSIONAL_QUALITY));
        int potentialScore = clamp(getDimensionScore(dims, MatchDimension.DEVELOPMENT_POTENTIAL));
        int overall = MatchWeightResolver.weightedOverall(weights, basicScore, skillScore, qualityScore, potentialScore);

        JobStudentMatch entity = buildMatch(userId, jobId, role, promptName, weights,
                basicScore, skillScore, qualityScore, potentialScore, overall,
                dims, aiResult.matchedHighlights(), aiResult.criticalGaps(),
                kw.matched(), kw.missing(), kw.rate(), aiResult.summary());
        entity.setStudentCapabilityProfileId(profileInput.id());
        entity.setInputFingerprint(fingerprint(jobDetail, profileInput, weights));
        // 6. 统一按画像、岗位及公司、匹配的顺序复核并保存。
        JobStudentMatch saved = transactionTemplate.execute(status -> {
            VersionedStudentProfile currentProfile = studentCapabilityProfileService.lockCurrentProfile(actor);
            JobListItemResponse currentJob = jobService.lockAnalysisInput(jobId);
            if (!profileInput.equals(currentProfile) || !jobDetail.equals(currentJob)) {
                throw new BusinessException(ErrorCode.MATCH_GENERATION_CONFLICT);
            }
            return saveMatch(entity, expected);
        });
        if (saved == null) {
            throw new IllegalStateException("人岗匹配结果未写入");
        }
        return toDto(saved);
    }

    @Override
    public MatchWeightConfigResponse getDefaultWeights(CurrentActor actor, Long jobId) {
        if (jobId == null) {
            return MatchWeightResolver.defaultFor(JobRole.UNKNOWN);
        }
        JobListItemResponse jobDetail = jobService.getDetail(jobId);
        if (jobDetail == null) {
            throw new BusinessException(ErrorCode.JOB_NOT_FOUND);
        }
        JobRole role = roleDetectionService.detect(
                actor, buildJobText(jobDetail)).role();
        return MatchWeightResolver.defaultFor(role);
    }

    // ============================================================
    // Prompt 上下文拼装
    // ============================================================

    /**
     * 把岗位描述、学生画像、权重和关键词拼成模型输入。
     */
    private String buildUserMessage(JobListItemResponse jobDetail,
                                    StudentProfileSnapshot studentProfile,
                                    MatchWeightConfigResponse weights,
                                    List<String> jobKeywords) {
        StringBuilder sb = new StringBuilder();
        sb.append("## 岗位基础信息\n");
        sb.append("- 岗位名称：").append(safe(jobDetail.jobName())).append('\n');
        sb.append("- 公司名称：").append(safe(jobDetail.companyName())).append('\n');
        sb.append("- 工作地点：").append(safe(jobDetail.location())).append('\n');
        sb.append("- 岗位描述：").append(safe(jobDetail.description())).append('\n');
        sb.append("- 岗位关键词：").append(joinList(jobKeywords)).append("\n\n");

        sb.append("## 学生就业能力画像（七维）\n");
        appendCapabilityRow(sb, "专业技能", studentProfile.professionalSkills());
        appendCapabilityRow(sb, "获奖经历", studentProfile.honorsAndAwards());
        appendCapabilityRow(sb, "创新能力", studentProfile.innovationAbility());
        appendCapabilityRow(sb, "学习能力", studentProfile.learningAbility());
        appendCapabilityRow(sb, "抗压能力", studentProfile.pressureResistance());
        appendCapabilityRow(sb, "沟通能力", studentProfile.communicationAbility());
        appendCapabilityRow(sb, "实习/实践能力", studentProfile.practicalAbility());
        if (studentProfile.strengths() != null && !studentProfile.strengths().isEmpty()) {
            sb.append("- 学生优势点：").append(String.join("；", studentProfile.strengths())).append('\n');
        }
        if (studentProfile.suggestions() != null && !studentProfile.suggestions().isEmpty()) {
            String gapSummary = studentProfile.suggestions().stream()
                    .filter(s -> s != null && StringUtils.hasText(s.issue()))
                    .limit(6)
                    .map(s -> {
                        String cat = StringUtils.hasText(s.category()) ? s.category() + "：" : "";
                        return cat + s.issue().trim();
                    })
                    .reduce((a, b) -> a + "；" + b)
                    .orElse("");
            if (StringUtils.hasText(gapSummary)) {
                sb.append("- 学生改进建议摘要：").append(gapSummary).append('\n');
            }
        }
        if (StringUtils.hasText(studentProfile.summary())) {
            sb.append("- 学生画像总结：").append(studentProfile.summary()).append('\n');
        }
        sb.append('\n');

        sb.append("- 权重配置（仅参考）：").append(toJsonOrEmpty(weights)).append('\n');

        return sb.toString();
    }

    private static void appendCapabilityRow(StringBuilder sb, String label, String value) {
        sb.append("- ").append(label).append("：").append(safe(value)).append('\n');
    }

    /**
     * 把岗位名称、描述、关键词和公司信息拼成方向识别文本。
     *
     * @param job 岗位详情
     * @return 方向识别输入
     */
    private static String buildJobText(JobListItemResponse job) {
        return """
                岗位名称：%s
                公司名称：%s
                工作地点：%s
                薪资：%s
                岗位描述：%s
                关键词：%s
                公司行业：%s
                """.formatted(
                textOrBlank(job.jobName()),
                textOrBlank(job.companyName()),
                textOrBlank(job.location()),
                textOrBlank(job.salary()),
                textOrBlank(job.description()),
                joinList(job.keywords()),
                joinList(job.companyIndustries()));
    }

    private static String textOrBlank(String value) {
        return StringUtils.hasText(value) ? value.trim() : "未提供";
    }

    private static String joinList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return "未提供";
        }
        return String.join("；", values);
    }

    private static String safe(String value) {
        return StringUtils.hasText(value) ? value.trim() : "未提供";
    }

    /**
     * 把权重写成提示词中的 JSON。权重为空时写入空对象；无法序列化时保留原因并终止本次匹配。
     *
     * @param value 权重配置，可以为空
     * @return JSON 文本
     */
    private String toJsonOrEmpty(Object value) {
        if (value == null) {
            return "{}";
        }
        return writeJson(value);
    }

    /**
     * LLM 输出的 dimensions 可能缺维或多维，这里把它统一成 4 维。
     */
    private Map<String, DimensionMatchResponse> sanitizeDimensions(Map<String, DimensionMatchResponse> raw) {
        Map<String, DimensionMatchResponse> out = new LinkedHashMap<>();
        for (MatchDimension d : MatchDimension.values()) {
            DimensionMatchResponse got = raw == null ? null : raw.get(d.getCode());
            if (got == null) {
                got = new DimensionMatchResponse();
                got.setScore(0);
                got.setEvidence(List.of());
            }
            if (got.getScore() == null) {
                got.setScore(0);
            }
            out.put(d.getCode(), got);
        }
        return out;
    }

    private static int getDimensionScore(Map<String, DimensionMatchResponse> dims, MatchDimension d) {
        DimensionMatchResponse got = dims.get(d.getCode());
        if (got == null || got.getScore() == null) {
            return 0;
        }
        return got.getScore();
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(100, v));
    }

    /**
     * 关键技能匹配率兜底：以 student 画像七维拼成的 corpus 为基准，对岗位关键词做包含判断；
     * 若 LLM 自报的 matchedKeywords 与 corpus 不一致，以 corpus 命中为准。
     */
    private KeywordMatchResult recomputeKeywordMatch(
            List<String> jobKeywords,
            List<String> aiMatchedKeywords,
            StudentProfileSnapshot studentProfile) {

        Set<String> jobSet = new LinkedHashSet<>(jobKeywords == null ? List.of() : jobKeywords);
        if (jobSet.isEmpty()) {
            return new KeywordMatchResult(List.of(), List.of(), BigDecimal.ZERO);
        }

        String corpus = buildStudentCorpus(studentProfile).toLowerCase(Locale.ROOT);
        Set<String> aiClaim = aiMatchedKeywords == null
                ? Set.of()
                : new LinkedHashSet<>(aiMatchedKeywords);

        List<String> matched = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String kw : jobSet) {
            if (!StringUtils.hasText(kw)) {
                continue;
            }
            String key = kw.trim().toLowerCase(Locale.ROOT);
            boolean hitInCorpus = corpus.contains(key);
            boolean claimedByAi = aiClaim.stream()
                    .filter(StringUtils::hasText)
                    .anyMatch(s -> s.trim().equalsIgnoreCase(kw.trim()));
            // 命中条件：corpus 包含 或 LLM 主动声明（LLM 可能识别同义词，corpus 兜底）
            if (hitInCorpus || claimedByAi) {
                matched.add(kw);
            } else {
                missing.add(kw);
            }
        }
        BigDecimal rate = BigDecimal.valueOf(matched.size())
                .divide(BigDecimal.valueOf(jobSet.size()), 4, RoundingMode.HALF_UP);
        return new KeywordMatchResult(matched, missing, rate);
    }

    private static String buildStudentCorpus(StudentProfileSnapshot p) {
        if (p == null) {
            return "";
        }
        return String.join(" ", Arrays.asList(
                Objects.toString(p.professionalSkills(), ""),
                Objects.toString(p.honorsAndAwards(), ""),
                Objects.toString(p.innovationAbility(), ""),
                Objects.toString(p.learningAbility(), ""),
                Objects.toString(p.pressureResistance(), ""),
                Objects.toString(p.communicationAbility(), ""),
                Objects.toString(p.practicalAbility(), ""),
                Objects.toString(p.summary(), ""),
                p.strengths() == null ? "" : String.join(" ", p.strengths())));
    }

    // ============================================================
    // 落库 / DTO 互转
    // ============================================================

    @SuppressWarnings("checkstyle:ParameterNumber")
    private JobStudentMatch buildMatch(Long userId, Long jobId,
                                   JobRole role,
                                   String promptName,
                                   MatchWeightConfigResponse weights,
                                   int basicScore, int skillScore,
                                   int qualityScore, int potentialScore, int overall,
                                   Map<String, DimensionMatchResponse> dims,
                                   List<String> matchedHighlights,
                                   List<String> criticalGaps,
                                   List<String> matchedKeywords,
                                   List<String> missingKeywords,
                                   BigDecimal keySkillMatchRate,
                                   String summary) {
        JobStudentMatch entity = new JobStudentMatch();
        entity.setUserId(userId);
        entity.setJobId(jobId);
        entity.setOverallScore(overall);
        entity.setBasicScore(basicScore);
        entity.setProfessionalSkillScore(skillScore);
        entity.setProfessionalQualityScore(qualityScore);
        entity.setDevelopmentPotentialScore(potentialScore);
        entity.setWeights(toJson(weights));
        entity.setDimensionDetail(toJson(dims));
        entity.setMatchedHighlights(matchedHighlights == null ? List.of() : matchedHighlights);
        entity.setCriticalGaps(criticalGaps == null ? List.of() : criticalGaps);
        entity.setMatchedKeywords(matchedKeywords == null ? List.of() : matchedKeywords);
        entity.setMissingKeywords(missingKeywords == null ? List.of() : missingKeywords);
        entity.setKeySkillMatchRate(keySkillMatchRate == null ? BigDecimal.ZERO : keySkillMatchRate);
        entity.setSummary(summary);
        entity.setTargetRoleType(role.slug());
        entity.setPromptName(promptName);
        return entity;
    }

    /**
     * 在短事务中按调用前读取的版本完整保存；首次创建冲突或版本变化立即拒绝。
     * @param draft 已完成转换并记录画像来源的结果
     * @param expected 模型调用前的匹配记录，null 表示预期不存在
     * @return 已保存记录
     * @throws BusinessException 匹配记录发生并发变化
     */
    JobStudentMatch saveMatch(JobStudentMatch draft, JobStudentMatch expected) {
        if (draft.getUserId() == null || draft.getJobId() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "匹配结果缺少用户或岗位");
        }
        LocalDateTime now = LocalDateTime.now(clock);
        draft.setCreatedAt(expected == null ? now : expected.getCreatedAt());
        draft.setUpdatedAt(now);
        draft.setRevision(expected == null ? 1L : Math.addExact(expected.getRevision(), 1L));
        if (expected != null) draft.setId(expected.getId());
        int affected = expected == null ? matchMapper.insertIfAbsent(draft)
                : matchMapper.replaceIfRevision(draft, expected.getRevision());
        if (affected == 0) throw new BusinessException(ErrorCode.MATCH_GENERATION_CONFLICT);
        if (affected != 1 || draft.getId() == null) throw new IllegalStateException("人岗匹配保存结果异常");
        return draft;
    }

    private String fingerprint(JobListItemResponse job, VersionedStudentProfile profile, MatchWeightConfigResponse weights) {
        try {
            byte[] input = objectMapper.writeValueAsBytes(List.of(job, profile, weights));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
        } catch (NoSuchAlgorithmException | JacksonException exception) {
            throw new IllegalStateException("人岗匹配输入摘要无法生成", exception);
        }
    }

    private JobStudentMatch findOwned(Long userId, Long jobId) {
        return matchMapper.selectOne(new LambdaQueryWrapper<JobStudentMatch>()
                .eq(JobStudentMatch::getUserId, userId)
                .eq(JobStudentMatch::getJobId, jobId));
    }

    /**
     * 把匹配字段写成 JSON 文本。空值保持为空列；无法序列化时保留原因并终止当前操作。
     *
     * @param value 待写入的权重或维度明细，可以为空
     * @return JSON 文本；{@code value} 为空时返回 null
     */
    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        return writeJson(value);
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException exception) {
            throw new IllegalStateException("人岗匹配结果无法序列化", exception);
        }
    }

    private JobStudentMatchResponse toDto(JobStudentMatch entity) {
        if (entity == null) {
            return null;
        }
        Map<String, DimensionMatchResponse> dims = readJson(entity.getDimensionDetail(),
                new TypeReference<Map<String, DimensionMatchResponse>>() {});
        MatchWeightConfigResponse weights = readJson(entity.getWeights(),
                new TypeReference<MatchWeightConfigResponse>() {});
        return new JobStudentMatchResponse(entity.getId(), entity.getJobId(), entity.getTargetRoleType(),
                entity.getOverallScore(), dims == null ? new LinkedHashMap<>() : dims, weights,
                entity.getMatchedHighlights(), entity.getCriticalGaps(), entity.getMatchedKeywords(),
                entity.getMissingKeywords(), entity.getKeySkillMatchRate(), entity.getSummary());
    }

    /**
     * 读取匹配结果中的 JSON 列。空白列表示该字段为空；内容无法解析时保留原因并终止当前操作。
     *
     * @param raw 数据库中的 JSON 文本，可以为空
     * @param typeRef 目标类型
     * @return 解析结果；空白文本返回 null
     */
    private <T> T readJson(String raw, TypeReference<T> typeRef) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        try {
            return objectMapper.readValue(raw, typeRef);
        } catch (JacksonException exception) {
            throw new IllegalStateException("人岗匹配结果无法读取", exception);
        }
    }
}

package com.zdmj.careerReportService.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import com.zdmj.careerReportService.dto.CareerReportCheckResponse;
import com.zdmj.careerReportService.dto.CareerReportGenerateRequest;
import com.zdmj.careerReportService.dto.CareerReportPolishRequest;
import com.zdmj.careerReportService.dto.CareerReportResponse;
import com.zdmj.careerReportService.dto.CareerReportUpdateRequest;
import com.zdmj.careerReportService.dto.LlmReportPayload;
import com.zdmj.careerReportService.entity.CareerDevelopmentReport;
import com.zdmj.careerReportService.mapper.CareerDevelopmentReportMapper;
import com.zdmj.careerReportService.service.CareerDevelopmentReportService;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.jobService.dto.JobListItemResponse;
import com.zdmj.knowledgeService.dto.KnowledgeHit;
import com.zdmj.knowledgeService.service.KnowledgeRagService;
import com.zdmj.knowledgeService.dto.KnowledgeReference;
import com.zdmj.matchService.service.JobStudentMatchService;
import com.zdmj.matchService.dto.JobStudentMatchResponse;
import com.zdmj.matchService.dto.MatchReportInput;
import com.zdmj.modelService.service.ModelGateway;
import com.zdmj.modelService.dto.ModelRequest;
import com.zdmj.modelService.enums.PromptName;
import com.zdmj.modelService.dto.PromptSpec;
import com.zdmj.modelService.service.UserLlmConfigChecker;
import com.zdmj.resumeService.dto.StudentProfileSnapshot;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/**
 * 职业发展报告服务实现类
 *
 * <p>负责聚合学生画像、岗位详情、人岗匹配与知识库向量检索，
 * 调用大模型生成或润色结构化报告。模型调用在事务外完成，保存时在短事务内复核输入并按版本写入。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CareerDevelopmentReportServiceImpl
        implements CareerDevelopmentReportService {

    /** 状态：已通过完整性校验 */
    private static final int STATUS_CHECKED = 2;
    /** 状态：完整性校验未通过 */
    private static final int STATUS_CHECK_FAILED = 4;

    private static final DateTimeFormatter REPORT_DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<KnowledgeReference>> SOURCES_TYPE = new TypeReference<>() {};

    private final ObjectMapper objectMapper;
    private final ModelGateway modelGateway;
    private final UserLlmConfigChecker configChecker;
    private final JobStudentMatchService jobStudentMatchService;
    private final KnowledgeRagService knowledgeRagService;
    private final TransactionTemplate transactionTemplate;
    private final CareerDevelopmentReportMapper reportMapper;
    private final Clock clock;

    @Override
    public CareerReportResponse getLatestOrNull(CurrentActor actor, Long jobId) {
        Long userId = actor.userId();
        if (jobId == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "jobId不能为空");
        }
        CareerDevelopmentReport entity = reportMapper.selectOne(new LambdaQueryWrapper<CareerDevelopmentReport>()
                .eq(CareerDevelopmentReport::getUserId, userId)
                .eq(CareerDevelopmentReport::getJobId, jobId)
                .last("LIMIT 1"));
        return entity == null ? null : toResponse(actor, entity);
    }

    /**
     * 检查生成依据与用户模型配置，检索资料并生成和保存职业发展报告。
     *
     * @param actor 已认证操作者
     * @param jobId 目标岗位编号
     * @param req 报告生成要求，允许为空
     * @return 保存后的职业发展报告
     * @throws BusinessException 前置资料缺失、报告不属于本人、模型配置不可用或生成失败时抛出
     */
    @Override
    @Transactional(propagation = Propagation.NEVER)
    public CareerReportResponse generate(CurrentActor actor, Long jobId, CareerReportGenerateRequest req) {
        Long userId = actor.userId();
        if (jobId == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "jobId不能为空");
        }
        CareerDevelopmentReport expected = reportMapper.selectOne(new LambdaQueryWrapper<CareerDevelopmentReport>()
                .eq(CareerDevelopmentReport::getUserId, userId).eq(CareerDevelopmentReport::getJobId, jobId));
        // 1.在自动生成匹配依据及检索报告资料之前检查用户模型配置。
        configChecker.requireConfig(actor);
        MatchReportInput input = prepareInput(actor, jobId);
        JobListItemResponse jobDetail = input.job();
        StudentProfileSnapshot studentProfile = input.profile().profile();
        JobStudentMatchResponse match = input.match();
        // 知识检索与模型调用均在事务外完成。
        List<KnowledgeHit> ragHits;
        try {
            ragHits = knowledgeRagService.retrieveLearningPaths(actor, buildKnowledgeQuery(jobDetail, req));
        } catch (BusinessException exception) {
            if (exception.getErrorCode() != ErrorCode.KNOWLEDGE_RETRIEVAL_FAILED) { throw exception; }
            throw new BusinessException(ErrorCode.CAREER_REPORT_GENERATION_FAILED, exception);
        }
        // 使用同一次读取的岗位、画像与匹配快照生成报告。
        Map<String, Object> reportContent = generateStructuredReport(
                actor, jobDetail, studentProfile, match, ragHits, req);
        // 事务外组装快照并校验正文，保存时复核输入与报告版本。
        CareerDevelopmentReport draft = new CareerDevelopmentReport();
        draft.setUserId(userId);
        draft.setJobId(jobId);
        draft.setMatchId(match.id());
        draft.setStudentProfileSnapshot(toJson(studentProfile));
        draft.setMatchSnapshot(toJson(match));
        draft.setKnowledgeSources(toJson(ragHits.stream().map(CareerDevelopmentReportServiceImpl::createReference).toList()));
        return toResponse(actor, saveReport(actor, draft, reportContent, PromptName.CAREER_REPORT_GENERATE.key(), expected, input));
    }

    /**
     * 确认报告归属与用户模型配置后，润色并保存职业发展报告。
     *
     * @param actor 已认证操作者
     * @param reportId 本人报告编号
     * @param req 润色要求，允许为空
     * @return 保存后的职业发展报告
     * @throws BusinessException 前置资料缺失、报告不属于本人、模型配置不可用或生成失败时抛出
     */
    @Override
    @Transactional(propagation = Propagation.NEVER)
    public CareerReportResponse polish(CurrentActor actor, Long reportId, CareerReportPolishRequest req) {
        CareerDevelopmentReport current = requireOwnedReport(actor, reportId);
        configChecker.requireConfig(actor);
        Map<String, Object> currentContent = readJson(current.getReportContent(), MAP_TYPE, Map.of());

        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("instruction", req == null ? "" : safe(req.instruction()));
        String currentDate = reportContextDate();
        vars.put("currentDate", currentDate);

        String userMessage = "## 当前日期（北京时间）\n" + currentDate + "\n\n" + toJson(currentContent);
        Map<String, Object> polished = requestReportContent(actor, userMessage,
                PromptName.CAREER_REPORT_POLISH.key(), vars, ErrorCode.CAREER_REPORT_POLISH_FAILED);
        return toResponse(actor, saveReport(actor, draftFromCurrent(current), polished, PromptName.CAREER_REPORT_POLISH.key(), current, null));
    }

    /**
     * 确认报告归属与用户模型配置后，检查完整性并保存检查结果。
     *
     * @param actor 已认证操作者
     * @param reportId 本人报告编号
     * @return 报告完整性检查结果
     * @throws BusinessException 前置资料缺失、报告不属于本人、模型配置不可用或生成失败时抛出
     */
    @Override
    @Transactional(propagation = Propagation.NEVER)
    public CareerReportCheckResponse checkIntegrity(CurrentActor actor, Long reportId) {
        CareerDevelopmentReport report = requireOwnedReport(actor, reportId);
        configChecker.requireConfig(actor);
        Map<String, Object> reportContent = readJson(report.getReportContent(), MAP_TYPE, Map.of());
        CareerReportCheckResponse local = checkContentIntegrity(reportContent);

        CareerReportCheckResponse modelCheck = modelGateway.generateStructured(actor,
                new ModelRequest(toJson(reportContent),
                        PromptSpec.of(PromptName.CAREER_REPORT_INTEGRITY_CHECK.key())), CareerReportCheckResponse.class);
        CareerReportCheckResponse check = mergeIntegrityChecks(local, modelCheck);
        Integer completenessScore = check.completenessScore();
        String qualityFlags = toJson(qualityFlags(check));
        Integer status = Boolean.TRUE.equals(check.passed()) ? STATUS_CHECKED : STATUS_CHECK_FAILED;
        CareerDevelopmentReport update = draftFromCurrent(report);
        update.setCompletenessScore(completenessScore);
        update.setQualityFlags(qualityFlags);
        update.setStatus(status);
        update.setUpdatedAt(LocalDateTime.now(clock));
        transactionTemplate.executeWithoutResult(tx -> requireSingleWrite(
                reportMapper.updateIntegrityIfRevision(update, report.getRevision()), update));
        return check;
    }

    @Override
    @Transactional(propagation = Propagation.NEVER)
    public CareerReportResponse saveManualEdit(CurrentActor actor, Long reportId, CareerReportUpdateRequest req) {
        CareerDevelopmentReport current = requireOwnedReport(actor, reportId);
        if (req == null || req.reportContent() == null || req.reportContent().isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "报告内容不能为空");
        }
        if (req.revision() == null || req.revision() <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "报告版本必须为正整数");
        }
        if (!req.revision().equals(current.getRevision())) {
            throw new BusinessException(ErrorCode.CAREER_REPORT_CONFLICT);
        }
        return toResponse(actor, saveReport(actor, draftFromCurrent(current), req.reportContent(),
                current.getPromptName(), current, null));
    }

    private Map<String, Object> generateStructuredReport(CurrentActor actor,
                                                         JobListItemResponse jobDetail,
                                                         StudentProfileSnapshot studentProfile,
                                                         JobStudentMatchResponse match,
                                                         List<KnowledgeHit> ragHits,
                                                         CareerReportGenerateRequest req) {
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("userPreference", req == null ? "" : safe(req.userPreference()));
        vars.put("focus", req == null ? "" : safe(req.focus()));
        String currentDate = reportContextDate();
        vars.put("currentDate", currentDate);

        String ragContext = buildRagContext(ragHits);
        StringBuilder sb = new StringBuilder();
        sb.append("## 当前日期（北京时间）\n").append(currentDate).append("\n\n");
        sb.append("## 岗位信息\n").append(toJson(jobDetail)).append("\n\n");
        sb.append("## 学生画像\n").append(toJson(studentProfile)).append("\n\n");
        sb.append("## 人岗匹配\n").append(toJson(match)).append("\n\n");
        sb.append("## 学习路径知识上下文\n").append(ragContext).append("\n");

        return requestReportContent(actor, sb.toString(), PromptName.CAREER_REPORT_GENERATE.key(), vars,
                ErrorCode.CAREER_REPORT_GENERATION_FAILED);
    }

    /**
     * 调用报告生成或润色模型，并校验返回正文。调用失败和空正文均终止保存。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param message 已组装的业务输入
     * @param prompt 提示词名称
     * @param variables 提示词变量
     * @param failure 模型调用失败对应的业务错误码
     * @return 非空报告正文
     * @throws BusinessException 模型调用失败或正文缺失
     */
    private Map<String, Object> requestReportContent(CurrentActor actor, String message, String prompt,
            Map<String, Object> variables, ErrorCode failure) {
        LlmReportPayload payload;
        try {
            payload = modelGateway.generateStructured(actor,
                    new ModelRequest(message, PromptSpec.of(prompt, variables)), LlmReportPayload.class);
        } catch (RuntimeException exception) {
            throw new BusinessException(failure, exception);
        }
        if (payload == null || payload.getReportContent() == null || payload.getReportContent().isEmpty()) {
            throw new BusinessException(ErrorCode.CAREER_REPORT_INVALID);
        }
        return payload.getReportContent();
    }

    /**
     * 加载当前用户拥有的报告，不存在或不属于当前用户时抛业务异常。
     *
     * @param actor 已认证操作者，包含用户编号
     */
    private CareerDevelopmentReport requireOwnedReport(CurrentActor actor, Long reportId) {
        Long userId = actor.userId();
        if (reportId == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "reportId不能为空");
        }
        CareerDevelopmentReport report = reportMapper.selectOne(new LambdaQueryWrapper<CareerDevelopmentReport>()
                .eq(CareerDevelopmentReport::getId, reportId)
                .eq(CareerDevelopmentReport::getUserId, userId));
        if (report == null) {
            throw new BusinessException(ErrorCode.CAREER_REPORT_NOT_FOUND);
        }
        return report;
    }

    /**
     * 用当前报告的编号与来源快照组装待写入报告。
     *
     * @param current 当前用户拥有的报告
     * @return 尚未写入的报告
     */
    private CareerDevelopmentReport draftFromCurrent(CareerDevelopmentReport current) {
        CareerDevelopmentReport draft = new CareerDevelopmentReport();
        draft.setId(current.getId());
        draft.setUserId(current.getUserId());
        draft.setJobId(current.getJobId());
        draft.setMatchId(current.getMatchId());
        draft.setStudentProfileSnapshot(current.getStudentProfileSnapshot());
        draft.setMatchSnapshot(current.getMatchSnapshot());
        draft.setKnowledgeSources(current.getKnowledgeSources());
        return draft;
    }

    /**
     * 正文写入的统一入口。事务外校验正文并序列化，短事务内复核生成输入并按预期报告版本写入。
     *
     * @param actor 当前用户
     * @param draft 待写入报告，包含用户、岗位及已有快照
     * @param content 报告正文
     * @param promptName 本次提示词名称
     * @param expected 操作开始时读取的报告；首次生成时为空
     * @param input 生成时的来源快照；润色与手工编辑时为空
     * @return 已写入的报告，包含新版本，已有编号保持不变
     * @throws BusinessException 报告或生成依据变化时返回版本冲突
     */
    private CareerDevelopmentReport saveReport(CurrentActor actor, CareerDevelopmentReport draft, Map<String, Object> content,
            String promptName, CareerDevelopmentReport expected, MatchReportInput input) {
        if (draft.getUserId() == null || draft.getJobId() == null || !StringUtils.hasText(promptName)) {
            throw new IllegalStateException("报告缺少用户、岗位或提示词");
        }
        CareerReportCheckResponse check = checkContentIntegrity(content);
        draft.setReportContent(toJson(content));
        draft.setQualityFlags(toJson(qualityFlags(check)));
        draft.setStatus(Boolean.TRUE.equals(check.passed()) ? STATUS_CHECKED : STATUS_CHECK_FAILED);
        draft.setCompletenessScore(check.completenessScore());
        draft.setPromptName(promptName);
        LocalDateTime now = LocalDateTime.now(clock);
        draft.setCreatedAt(expected == null ? now : expected.getCreatedAt());
        draft.setUpdatedAt(now);
        draft.setRevision(expected == null ? 1L : Math.addExact(expected.getRevision(), 1L));
        if (expected != null) {
            draft.setId(expected.getId());
        }
        CareerDevelopmentReport saved = transactionTemplate.execute(status -> {
            if (input != null && !input.equals(lockInput(actor, draft.getJobId()))) {
                throw new BusinessException(ErrorCode.CAREER_REPORT_CONFLICT);
            }
            int affected = expected == null ? reportMapper.insertIfAbsent(draft)
                    : reportMapper.replaceIfRevision(draft, expected.getRevision());
            requireSingleWrite(affected, draft);
            return draft;
        });
        if (saved == null) {
            throw new IllegalStateException("职业发展报告未写入");
        }
        return saved;
    }

    /**
     * 根据本次检索命中生成报告引用快照，保留原始得分及最多八十个字符的正文。
     *
     * @param hit 已通过范围校验的知识片段
     * @return 不含下载路径的引用快照
     */
    private static KnowledgeReference createReference(KnowledgeHit hit) {
        List<String> parts = new ArrayList<>();
        if (hit.score() != null) {
            parts.add(String.format(Locale.ROOT, "相似度 %.1f%%", hit.score() * 100));
        }
        if (hit.chunkIndex() != null) {
            parts.add("块 #" + hit.chunkIndex());
        }
        if (StringUtils.hasText(hit.content())) {
            String text = hit.content().trim().replaceAll("\\s+", " ");
            int end = text.offsetByCodePoints(0, Math.min(80, text.codePointCount(0, text.length())));
            parts.add(text.substring(0, end) + (end < text.length() ? "…" : ""));
        }
        return new KnowledgeReference(hit.documentId(), hit.chunkIndex(), hit.score(), hit.title(),
                String.join(" · ", parts), hit.docCategory(), null);
    }

    /** 写入冲突返回 409；异常数量或缺少编号立即终止，由调用方短事务回滚。 */
    private void requireSingleWrite(int affected, CareerDevelopmentReport report) {
        if (affected == 0) {
            throw new BusinessException(ErrorCode.CAREER_REPORT_CONFLICT);
        }
        if (affected != 1 || report.getId() == null) {
            throw new IllegalStateException("职业发展报告写入结果异常");
        }
    }

    private MatchReportInput prepareInput(CurrentActor actor, Long jobId) {
        try {
            return jobStudentMatchService.prepareReportInput(actor, jobId);
        } catch (BusinessException exception) {
            if (exception.getErrorCode() == ErrorCode.MATCH_GENERATION_CONFLICT) {
                throw new BusinessException(ErrorCode.CAREER_REPORT_CONFLICT, exception);
            }
            throw exception;
        }
    }

    private MatchReportInput lockInput(CurrentActor actor, Long jobId) {
        try {
            return jobStudentMatchService.lockReportInput(actor, jobId);
        } catch (BusinessException exception) {
            if (exception.getErrorCode() == ErrorCode.MATCH_GENERATION_CONFLICT) {
                throw new BusinessException(ErrorCode.CAREER_REPORT_CONFLICT, exception);
            }
            throw exception;
        }
    }

    private CareerReportResponse toResponse(CurrentActor actor, CareerDevelopmentReport entity) {
        return new CareerReportResponse(entity.getId(), entity.getRevision(), entity.getJobId(),
                entity.getStatus(), entity.getCompletenessScore(), entity.getPromptName(),
                readJson(entity.getReportContent(), MAP_TYPE, Map.of()),
                readJson(entity.getQualityFlags(), MAP_TYPE, Map.of()),
                knowledgeRagService.resolveReportReferences(actor, readJson(entity.getKnowledgeSources(), SOURCES_TYPE, List.of())));
    }

    private String buildKnowledgeQuery(JobListItemResponse jobDetail, CareerReportGenerateRequest req) {
        StringBuilder sb = new StringBuilder();
        sb.append("生成职业发展学习路径 ");
        sb.append(safe(jobDetail.jobName())).append(" ");
        sb.append(safe(jobDetail.description())).append(" ");
        if (req != null) {
            sb.append(safe(req.focus())).append(" ");
            sb.append(safe(req.userPreference()));
        }
        return sb.toString();
    }

    private String buildRagContext(List<KnowledgeHit> hits) {
        if (hits == null || hits.isEmpty()) {
            return "未命中学习路径文档。";
        }
        StringBuilder sb = new StringBuilder();
        int idx = 1;
        for (KnowledgeHit hit : hits) {
            sb.append("### 片段 ").append(idx++).append('\n');
            sb.append("- documentId: ").append(hit.documentId()).append('\n');
            sb.append("- score: ").append(hit.score()).append('\n');
            sb.append("- title: ").append(hit.title()).append('\n');
            sb.append("- docCategory: ").append(hit.docCategory()).append('\n');
            sb.append("- content: ").append(safe(hit.content())).append('\n');
        }
        return sb.toString();
    }

    /**
     * 按字段形状读取报告 JSON；空白列使用对应的空集合，解析失败立即终止。
     *
     * @param raw 数据库 JSON 文本，可为空
     * @param type 字段的完整泛型类型
     * @param empty 空白列对应的空集合
     * @return 解析结果或空集合
     */
    private <T> T readJson(String raw, TypeReference<T> type, T empty) {
        if (!StringUtils.hasText(raw)) {
            return empty;
        }
        try {
            return objectMapper.readValue(raw, type);
        } catch (JacksonException exception) {
            throw new IllegalStateException("职业发展报告内容无法读取", exception);
        }
    }

    /**
     * 把报告字段写成 JSON 文本。空值保持为空列；无法序列化时保留原因并终止当前操作。
     *
     * @param val 待写入的快照、正文或质量标记，可以为空
     * @return JSON 文本；{@code val} 为空时返回 null
     */
    private String toJson(Object val) {
        if (val == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(val);
        } catch (JacksonException exception) {
            throw new IllegalStateException("职业发展报告内容无法序列化", exception);
        }
    }

    private static String safe(String value) {
        return StringUtils.hasText(value) ? value.trim() : "";
    }

    /** 报告生成/润色使用的「今天」日期（Asia/Shanghai，yyyy-MM-dd）。 */
    private String reportContextDate() {
        return LocalDate.now(clock).format(REPORT_DATE_FMT);
    }

    /**
     * 检查必备章节、短中期行动项与证据形状，按缺失项计算完整度。
     *
     * @param content 报告正文，不能为空
     * @return 本地检查结果，包含完整的问题列表、评分及风险等级
     */
    static CareerReportCheckResponse checkContentIntegrity(Map<String, Object> content) {
        Objects.requireNonNull(content, "报告正文不能为空");
        List<String> missing = new ArrayList<>();
        String[][] sections = {
                {"careerExploration", "职业探索"}, {"careerGoals", "职业目标"},
                {"careerPath", "职业路径"}, {"actionPlan", "行动计划"}, {"evaluationPlan", "评估计划"}
        };
        for (String[] section : sections) {
            if (!hasContent(content.get(section[0]))) {
                missing.add(section[1]);
            }
        }
        List<String> nonActionable = new ArrayList<>();
        if (content.get("actionPlan") instanceof Map<?, ?> plan) {
            checkActions(plan.get("shortTerm"), "shortTerm", nonActionable);
            checkActions(plan.get("midTerm"), "midTerm", nonActionable);
        } else {
            nonActionable.add("actionPlan");
        }
        Object evidence = content.get("evidence");
        List<String> weakEvidence = evidence instanceof Map<?, ?> || evidence instanceof List<?>
                ? List.of() : List.of("evidence");
        int score = 100 - missing.size() * 12 - nonActionable.size() * 8 - weakEvidence.size() * 6;
        return result(score, missing.isEmpty() && nonActionable.size() <= 1,
                missing, nonActionable, weakEvidence);
    }

    /**
     * 合并本地与模型检查，问题列表去重，评分取平均，任一检查未通过则整体未通过。
     *
     * @param local 完整的本地结果
     * @param model 模型结果，必须提供通过标记和 0～100 的完整度
     * @return 合并结果，风险等级由合并评分计算
     * @throws BusinessException 模型结果缺失或完整度非法时终止本次检查
     */
    static CareerReportCheckResponse mergeIntegrityChecks(CareerReportCheckResponse local, CareerReportCheckResponse model) {
        if (model == null || model.passed() == null || model.completenessScore() == null
                || model.completenessScore() < 0 || model.completenessScore() > 100) {
            throw new BusinessException(ErrorCode.CAREER_REPORT_INVALID, "报告完整性检查结果不符合要求");
        }
        return result((local.completenessScore() + model.completenessScore()) / 2,
                Boolean.TRUE.equals(local.passed()) && model.passed(),
                mergeItems(local.missingSections(), model.missingSections()),
                mergeItems(local.nonActionableItems(), model.nonActionableItems()),
                mergeItems(local.weakEvidenceItems(), model.weakEvidenceItems()));
    }

    /**
     * 生成持久化质量标记，字段与报告响应中的 qualityFlags 保持一致。
     *
     * @param check 本地检查或合并检查结果
     * @return 三类问题列表及风险等级
     */
    static Map<String, Object> qualityFlags(CareerReportCheckResponse check) {
        Map<String, Object> flags = new LinkedHashMap<>();
        flags.put("missingSections", check.missingSections());
        flags.put("nonActionableItems", check.nonActionableItems());
        flags.put("weakEvidenceItems", check.weakEvidenceItems());
        flags.put("riskLevel", check.riskLevel());
        return flags;
    }

    private static CareerReportCheckResponse result(int score, boolean passed, List<String> missing,
            List<String> nonActionable, List<String> weakEvidence) {
        int boundedScore = Math.max(0, Math.min(100, score));
        return new CareerReportCheckResponse(passed, boundedScore,
                boundedScore >= 80 ? "low" : boundedScore >= 60 ? "medium" : "high", missing, nonActionable,
                weakEvidence);
    }

    private static List<String> mergeItems(List<String> left, List<String> right) {
        return Stream.of(left, right).filter(Objects::nonNull).flatMap(List::stream)
                .filter(Objects::nonNull).distinct().toList();
    }

    private static boolean hasContent(Object value) {
        return switch (value) {
            case null -> false;
            case String text -> StringUtils.hasText(text);
            case List<?> list -> !list.isEmpty();
            case Map<?, ?> map -> !map.isEmpty();
            default -> true;
        };
    }

    private static boolean hasAnyKey(Map<?, ?> map, String... keys) {
        return Stream.of(keys).map(map::get)
                .filter(value -> value instanceof String || value instanceof List<?> || value instanceof Map<?, ?>)
                .anyMatch(CareerDevelopmentReportServiceImpl::hasContent);
    }

    private static void checkActions(Object bucket, String name, List<String> issues) {
        if (bucket instanceof List<?> list && !list.isEmpty()) {
            for (int index = 0; index < list.size(); index++) {
                String itemName = name + "#" + (index + 1);
                if (!(list.get(index) instanceof Map<?, ?> item)) {
                    issues.add(itemName);
                    continue;
                }
                if (!hasAnyKey(item, "cycle", "period", "timeWindow")) {
                    issues.add(itemName + ":missingCycle");
                }
                if (!hasAnyKey(item, "deliverable", "milestone", "output")) {
                    issues.add(itemName + ":missingDeliverable");
                }
            }
        } else if (bucket instanceof Map<?, ?> map) {
            if (!hasAnyKey(map, "tasks", "items")) {
                issues.add(name + ":missingTasks");
            }
        } else {
            issues.add(name);
        }
    }
}

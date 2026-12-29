package com.zdmj.resumeService.service.impl;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.modelService.service.ModelGateway;
import com.zdmj.modelService.dto.ModelRequest;
import com.zdmj.modelService.enums.PromptName;
import com.zdmj.modelService.dto.PromptSpec;
import com.zdmj.modelService.service.UserLlmConfigChecker;
import com.zdmj.common.document.DocumentTextExtractor;
import com.zdmj.resumeService.dto.*;
import com.zdmj.resumeService.dto.ResumeImportAwardItem;
import com.zdmj.resumeService.dto.ResumeImportCareerItem;
import com.zdmj.resumeService.dto.ResumeImportEducationItem;
import com.zdmj.resumeService.dto.ResumeImportProjectItem;
import com.zdmj.resumeService.dto.ResumeImportSkillItem;
import com.zdmj.resumeService.mapper.ResumeContentRow;
import com.zdmj.resumeService.mapper.ResumeMapper;
import com.zdmj.resumeService.service.AwardService;
import com.zdmj.resumeService.service.CareerService;
import com.zdmj.resumeService.service.EducationService;
import com.zdmj.resumeService.service.ProjectExperienceService;
import com.zdmj.resumeService.service.ResumeSectionValidator;
import com.zdmj.resumeService.service.ResumeService;
import com.zdmj.resumeService.service.SkillService;
import com.zdmj.userAuthService.dto.UserUpdateRequest;
import com.zdmj.userAuthService.service.UserLoginService;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

/**
 * 简历服务实现类
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class ResumeServiceImpl implements ResumeService {

    /** 上传文件最大提取长度，按 UTF-16 代码单元计数。 */
    private static final int REQUEST_FILE_MAX_EXTRACTED_CHARS = 100_000;

    private static final Pattern PRESENT_END = Pattern.compile("^(至今|现在|present|current|now)$",
            Pattern.CASE_INSENSITIVE);

    private final EducationService educationService;
    private final ProjectExperienceService projectExperienceService;
    private final CareerService careerService;
    private final AwardService awardService;
    private final SkillService skillService;
    private final ResumeMapper resumeMapper;
    private final UserLoginService userService;
    private final ModelGateway modelGateway;
    private final UserLlmConfigChecker configChecker;
    private final ResumeSectionValidator sectionValidator;
    private final DocumentTextExtractor textExtractor;
    private final ObjectMapper objectMapper;

    @Override
    public List<ResumeContentResponse> getResumeContentList(CurrentActor actor) {
        Long userId = actor.userId();
        ResumeContentRow row = resumeMapper.selectContentByUserId(userId);
        if (!hasStoredContent(row)) {
            return List.of();
        }
        return List.of(toContentResponse(row));
    }

    @Override
    public ResumeContentResponse getMyResumeContent(CurrentActor actor) {
        Long userId = actor.userId();
        ResumeContentRow row = resumeMapper.selectContentByUserId(userId);
        return toContentResponse(row);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ResumeContentResponse saveImportedContent(CurrentActor actor, ResumeContentSaveRequest request) {
        Long userId = actor.userId();
        sectionValidator.validateForSave(request);
        skillService.replaceAll(actor, request.getSkills());
        educationService.replaceAll(actor, request.getEducations());
        careerService.replaceAll(actor, request.getCareers());
        projectExperienceService.replaceAll(actor, request.getProjects());
        awardService.replaceAll(actor, request.getAwards());
        syncPersonalInfo(actor, request.getPersonalInfo());
        log.info("全量保存简历成功: userId={}", userId);
        return toContentResponse(resumeMapper.selectContentByUserId(userId));
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ResumeContentResponse saveSkills(CurrentActor actor, List<ResumeSkill> items) {
        skillService.replaceAll(actor, items);
        return toContentResponse(resumeMapper.selectContentByUserId(actor.userId()));
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ResumeContentResponse saveEducations(CurrentActor actor, List<ResumeEducation> items) {
        educationService.replaceAll(actor, items);
        return toContentResponse(resumeMapper.selectContentByUserId(actor.userId()));
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ResumeContentResponse saveCareers(CurrentActor actor, List<ResumeCareer> items) {
        careerService.replaceAll(actor, items);
        return toContentResponse(resumeMapper.selectContentByUserId(actor.userId()));
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ResumeContentResponse saveProjects(CurrentActor actor, List<ResumeProject> items) {
        projectExperienceService.replaceAll(actor, items);
        return toContentResponse(resumeMapper.selectContentByUserId(actor.userId()));
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ResumeContentResponse saveAwards(CurrentActor actor, List<ResumeAward> items) {
        awardService.replaceAll(actor, items);
        return toContentResponse(resumeMapper.selectContentByUserId(actor.userId()));
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ResumeContentResponse savePersonalInfo(CurrentActor actor, ResumePersonalInfo info) {
        sectionValidator.validateForSave(info);
        syncPersonalInfo(actor, info);
        return toContentResponse(resumeMapper.selectContentByUserId(actor.userId()));
    }

    private boolean hasStoredContent(ResumeContentRow row) {
        return hasItems(row.getSkills())
                || hasItems(row.getEducations())
                || hasItems(row.getCareers())
                || hasItems(row.getProjects())
                || hasItems(row.getAwards());
    }

    private boolean hasItems(String json) {
        return StringUtils.hasText(json) && !"[]".equals(json.trim());
    }

    /**
     * 把一次查询结果组装成整份简历响应。
     *
     * @param row 查询行，不能为空
     * @return 整份简历
     */
    private ResumeContentResponse toContentResponse(ResumeContentRow row) {
        if (row == null) {
            return null;
        }
        ResumePersonalInfo info = new ResumePersonalInfo(row.getPersonalName(), row.getPersonalPhone(),
                row.getPersonalWebsite(), row.getPreferredWorkCity());
        return new ResumeContentResponse(readSection(row.getSkills(), ResumeSkill.class),
                readSection(row.getEducations(), ResumeEducation.class),
                readSection(row.getCareers(), ResumeCareer.class),
                readSection(row.getProjects(), ResumeProject.class),
                readSection(row.getAwards(), ResumeAward.class), info);
    }

    /**
     * 将 JSON 字符串转换为列表。
     *
     * @param json JSON 字符串
     * @param type 类型
     * @return 列表
     */
    private <T> List<T> readSection(String json, Class<T> type) {
        if (!StringUtils.hasText(json)) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json,
                    objectMapper.getTypeFactory().constructCollectionType(List.class, type));
        } catch (JacksonException e) {
            throw new IllegalStateException("简历内容解析失败", e);
        }
    }

    /**
     * 在简历保存事务中同步当前用户提供的账户资料，无返回值。
     * @param actor 已认证操作者
     * @param info 可选个人资料，未提供时保持账户资料不变
     */
    private void syncPersonalInfo(CurrentActor actor, ResumePersonalInfo info) {
        if (info == null) {
            return;
        }
        UserUpdateRequest update = new UserUpdateRequest(info.name(), info.phone(), info.homepageUrl(),
                info.preferredWorkCity());

        userService.updateProfile(actor, actor.userId(), update);
    }

    /**
     * 解析导入的简历
     *
     * @param actor 已认证操作者，包含用户编号
     * @param request 导入请求
     * @return 解析后的简历
     */
    @Override
    public ResumeImportParseResponse parseImport(CurrentActor actor, ResumeTextRequest request) {
        Objects.requireNonNull(actor, "actor 不能为空");
        log.info("开始识别简历结构化字段");

        String sourceText = DocumentTextExtractor.normalizeExtractedText(resolveImportSourceText(request));
        configChecker.requireConfig(actor);
        return parseImportText(actor, sourceText);
    }

    /**
     * 识别已验证来源且已通过模型配置检查的简历文本，并整理识别结果。
     *
     * @param actor 已认证操作者
     * @param sourceText 规范化后的非空简历文本
     * @return 供用户预览的简历识别结果
     */
    private ResumeImportParseResponse parseImportText(CurrentActor actor, String sourceText) {
        ResumeImportParseResponse parsed;
        try {
            parsed = modelGateway.generateStructured(
                    actor,
                    new ModelRequest(sourceText, PromptSpec.of(PromptName.RESUME_IMPORT_PARSE.key())), ResumeImportParseResponse.class);
        } catch (BusinessException e) {
            throw e;
        } catch (IllegalStateException e) {
            log.error("简历结构化输出解析失败", e);
            throw new BusinessException(ErrorCode.RESUME_IMPORT_PARSE_FAILED);
        } catch (Exception e) {
            log.error("简历识别失败", e);
            throw new BusinessException(ErrorCode.RESUME_IMPORT_PARSE_FAILED);
        }

        normalizeImportResult(parsed);
        return parsed;
    }

    /**
     * 从上传文件提取文本后识别简历。文件流在提取结束后关闭，文件内容不落库。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param file 非空简历文件
     * @return 识别结果
     * @throws BusinessException 文件为空、无法读取、提取文本为空或识别失败
     */
    @Override
    public ResumeImportParseResponse parseImport(CurrentActor actor, MultipartFile file) {
        Objects.requireNonNull(actor, "actor 不能为空");
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.FILE_EMPTY);
        }
        // 1.在读取文件流和解析正文之前检查用户模型配置。
        configChecker.requireConfig(actor);
        log.info("简历识别：从上传文件提取文本");
        String extracted;
        try (InputStream input = file.getInputStream()) {
            extracted = textExtractor.extractText(input, REQUEST_FILE_MAX_EXTRACTED_CHARS);
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.FILE_READ_FAILED, exception);
        }
        if (!StringUtils.hasText(extracted)) {
            throw new BusinessException(ErrorCode.RESUME_IMPORT_TEXT_EMPTY);
        }
        return parseImportText(actor, DocumentTextExtractor.normalizeExtractedText(extracted));
    }

    /**
     * 解析导入的简历文本。
     *
     * @param request 纯文本请求
     * @return 去除首尾空白后的文本
     * @throws BusinessException 未提供文本或文本为空白
     */
    private String resolveImportSourceText(ResumeTextRequest request) {
        if (request.rawText() != null) {
            String text = request.rawText().trim();
            if (!StringUtils.hasText(text)) {
                throw new BusinessException(ErrorCode.RESUME_IMPORT_TEXT_EMPTY);
            }
            log.info("简历识别：使用纯文本");
            return text;
        }
        throw new BusinessException(ErrorCode.VALIDATION_ERROR, "必须提供简历文本或简历文件");
    }

    /**
     * 整理模型返回的简历。能解析到月份的日期写成 YYYY-MM-DD；奖项缺少月份时补成该年 1 月 1 日。
     *
     * @param result 导入结果
     */
    private void normalizeImportResult(ResumeImportParseResponse result) {
        if (result == null) {
            throw new BusinessException(ErrorCode.RESUME_IMPORT_PARSE_FAILED);
        }

        if (result.getEducations() == null) {
            result.setEducations(new ArrayList<>());
        }
        if (result.getCareers() == null) {
            result.setCareers(new ArrayList<>());
        }
        if (result.getProjects() == null) {
            result.setProjects(new ArrayList<>());
        }
        if (result.getAwards() == null) {
            result.setAwards(new ArrayList<>());
        }

        List<ResumeImportEducationItem> educations = new ArrayList<>();
        for (ResumeImportEducationItem item : result.getEducations()) {
            if (item == null || !StringUtils.hasText(item.getSchool())) {
                continue;
            }
            item.setDegree(normalizeDegree(item.getDegree()));
            item.setStartDate(formatDateString(parseFlexibleDate(item.getStartDate())));
            item.setEndDate(formatDateString(parseFlexibleDate(item.getEndDate())));
            educations.add(item);
        }
        result.setEducations(educations);

        List<ResumeImportCareerItem> careers = new ArrayList<>();
        for (ResumeImportCareerItem item : result.getCareers()) {
            if (item == null || !StringUtils.hasText(item.getCompany())) {
                continue;
            }
            item.setStartDate(formatDateString(parseFlexibleDate(item.getStartDate())));
            item.setEndDate(formatDateString(parseFlexibleDate(item.getEndDate())));
            careers.add(item);
        }
        result.setCareers(careers);

        List<ResumeImportProjectItem> projects = new ArrayList<>();
        for (ResumeImportProjectItem item : result.getProjects()) {
            if (item == null || !StringUtils.hasText(item.getName())) {
                continue;
            }
            item.setStartDate(formatDateString(parseFlexibleDate(item.getStartDate())));
            item.setEndDate(formatDateString(parseFlexibleDate(item.getEndDate())));
            projects.add(item);
        }
        result.setProjects(projects);

        List<ResumeImportAwardItem> awards = new ArrayList<>();
        for (ResumeImportAwardItem item : result.getAwards()) {
            if (item == null) {
                continue;
            }
            if (!StringUtils.hasText(item.getName()) && StringUtils.hasText(item.getDescription())) {
                item.setName(item.getDescription().trim());
                item.setDescription(null);
            }
            if (!StringUtils.hasText(item.getName())) {
                continue;
            }
            item.setName(item.getName().trim());
            item.setAwardDate(formatDateString(parseAwardDate(item)));
            awards.add(item);
        }
        result.setAwards(awards);

        if (result.getSkills() == null) {
            result.setSkills(new ArrayList<>());
        }
        List<ResumeImportSkillItem> skills = new ArrayList<>();
        for (ResumeImportSkillItem item : result.getSkills()) {
            if (item == null || !StringUtils.hasText(item.getName())) {
                continue;
            }
            item.setName(item.getName().trim());
            item.setDescription(StringUtils.hasText(item.getDescription()) ? item.getDescription().trim() : null);
            skills.add(item);
        }
        result.setSkills(skills);
    }

    private Integer normalizeDegree(Integer degree) {
        if (degree == null || degree < 1 || degree > 6) {
            return 6;
        }
        return degree;
    }

    /**
     * 解析奖项日期。字段本身能解析到月份时直接采用；否则从名称、说明中取完整日期，仍没有月份时取出现的年份并补成 1 月 1 日。
     *
     * @param item 奖项
     * @return 解析后的日期，无法识别时返回 null
     */
    private LocalDate parseAwardDate(ResumeImportAwardItem item) {
        LocalDate date = parseFlexibleDate(item.getAwardDate());
        if (date != null) {
            return date;
        }
        date = parseFlexibleDate(item.getName());
        if (date != null) {
            return date;
        }
        date = parseFlexibleDate(item.getDescription());
        if (date != null) {
            return date;
        }
        date = extractYearAsJanFirst(item.getName());
        if (date != null) {
            return date;
        }
        return extractYearAsJanFirst(item.getDescription());
    }

    /**
     * 从文本中提取年份并补成该年 1 月 1 日。年份区间取起始年。
     *
     * @param text 奖项名称或说明
     * @return 补全后的日期，没有年份时返回 null
     */
    private LocalDate extractYearAsJanFirst(String text) {
        if (!StringUtils.hasText(text)) {
            return null;
        }
        var range = Pattern.compile("(\\d{4})\\s*[-~至到—]\\s*(\\d{4})").matcher(text);
        if (range.find()) {
            return LocalDate.of(Integer.parseInt(range.group(1)), 1, 1);
        }
        LocalDate chineseDate = parseChineseDate(text);
        if (chineseDate != null) {
            return chineseDate;
        }
        if (isChineseYearOnly(text)) {
            var yearOnly = Pattern.compile("^(\\d{4})年$").matcher(text.trim());
            if (yearOnly.matches()) {
                return LocalDate.of(Integer.parseInt(yearOnly.group(1)), 1, 1);
            }
        }
        var yearInText = Pattern.compile("(\\d{4})\\s*年").matcher(text);
        if (yearInText.find()) {
            return LocalDate.of(Integer.parseInt(yearInText.group(1)), 1, 1);
        }
        var bareYear = Pattern.compile("(?:^|\\D)(19\\d{2}|20\\d{2})(?:\\D|$)").matcher(text);
        if (bareYear.find()) {
            return LocalDate.of(Integer.parseInt(bareYear.group(1)), 1, 1);
        }
        return null;
    }

    private LocalDate parseFlexibleDate(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String value = raw.trim();
        if (PRESENT_END.matcher(value).matches()) {
            return null;
        }

        LocalDate chineseDate = parseChineseDate(value);
        if (chineseDate != null || isChineseYearOnly(value)) {
            return chineseDate;
        }

        value = value.replace('.', '-').replace('/', '-');
        try {
            if (value.matches("\\d{4}")) {
                return null;
            }
            if (value.matches("\\d{4}-\\d{1,2}")) {
                return YearMonth.parse(value, DateTimeFormatter.ofPattern("yyyy-M")).atDay(1);
            }
            if (value.matches("\\d{4}-\\d{1,2}-\\d{1,2}")) {
                String[] parts = value.split("-");
                int year = Integer.parseInt(parts[0]);
                int month = Integer.parseInt(parts[1]);
                int day = Integer.parseInt(parts[2]);
                if (day <= 0) {
                    day = 1;
                }
                return LocalDate.of(year, month, day);
            }
            LocalDate parsed = LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE);
            return parsed;
        } catch (DateTimeParseException | NumberFormatException e) {
            log.warn("无法解析日期（需至少到月份粒度）: {}", raw);
            return null;
        }
    }

    /**
     * 解析中文日期：有年月无日取 1 号；仅有年份返回 null。
     */
    private LocalDate parseChineseDate(String value) {
        var yearMonthDay = Pattern.compile("^(\\d{4})年(\\d{1,2})月(\\d{1,2})日?$").matcher(value);
        if (yearMonthDay.matches()) {
            return LocalDate.of(
                    Integer.parseInt(yearMonthDay.group(1)),
                    Integer.parseInt(yearMonthDay.group(2)),
                    Integer.parseInt(yearMonthDay.group(3)));
        }
        var yearMonth = Pattern.compile("^(\\d{4})年(\\d{1,2})月$").matcher(value);
        if (yearMonth.matches()) {
            return LocalDate.of(
                    Integer.parseInt(yearMonth.group(1)),
                    Integer.parseInt(yearMonth.group(2)),
                    1);
        }
        return null;
    }

    private boolean isChineseYearOnly(String value) {
        return Pattern.compile("^\\d{4}年$").matcher(value).matches();
    }

    private String formatDateString(LocalDate date) {
        return date == null ? null : date.format(DateTimeFormatter.ISO_LOCAL_DATE);
    }
}

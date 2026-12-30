package com.zdmj.matchService.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.model.PageDTO;
import com.zdmj.jobService.dto.JobListItemResponse;
import com.zdmj.jobService.service.JobService;
import com.zdmj.jobService.enums.JobRole;
import com.zdmj.jobService.dto.JobRoleDetectionResult;
import com.zdmj.jobService.service.JobRoleDetectionService;
import com.zdmj.matchService.dto.DimensionMatchResponse;
import com.zdmj.matchService.dto.JobStudentMatchListItemResponse;
import com.zdmj.matchService.dto.JobStudentMatchResponse;
import com.zdmj.matchService.dto.MatchWeightConfigResponse;
import com.zdmj.matchService.entity.JobStudentMatch;
import com.zdmj.matchService.enums.MatchDimension;
import com.zdmj.matchService.mapper.JobStudentMatchMapper;
import com.zdmj.modelService.service.ModelGateway;
import com.zdmj.modelService.dto.ModelRequest;
import com.zdmj.modelService.service.UserLlmConfigChecker;
import com.zdmj.resumeService.dto.StudentCapabilitySuggestion;
import com.zdmj.resumeService.service.StudentCapabilityProfileService;
import com.zdmj.resumeService.dto.StudentProfileSnapshot;
import com.zdmj.resumeService.dto.VersionedStudentProfile;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class JobStudentMatchServiceImplTest {

    private CurrentActor actor = new CurrentActor(1L);

    private static final Long USER_ID = 1024L;

    @Mock
    private JobService jobService;
    @Mock
    private JobRoleDetectionService roleDetectionService;
    @Mock
    private StudentCapabilityProfileService studentCapabilityProfileService;
    @Mock
    private ModelGateway modelGateway;
    @Mock
    private UserLlmConfigChecker configChecker;
    @Mock
    private JobStudentMatchMapper matchMapper;
    @Mock
    private PlatformTransactionManager transactionManager;

    private JobStudentMatchServiceImpl matchService;

    @BeforeEach
    void setUp() {
        lenient().when(transactionManager.getTransaction(any())).thenReturn(Mockito.mock(TransactionStatus.class));
        matchService = spy(new JobStudentMatchServiceImpl(
                matchMapper, jobService,
                roleDetectionService,
                studentCapabilityProfileService,
                modelGateway, configChecker,
                new ObjectMapper(),
                new TransactionTemplate(transactionManager), Clock.systemUTC()));
        actor = new CurrentActor(USER_ID);
    }

    @Test
    void generate_modelNotConfigured_shouldRejectBeforeRoleDetection() {
        doReturn(buildJobDetail()).when(jobService).findAnalysisInput(10L);
        doReturn(new VersionedStudentProfile(1L, 1L, buildStudentProfile()))
                .when(studentCapabilityProfileService).findVersionedProfile(actor);
        var failure = new BusinessException(ErrorCode.USER_LLM_NOT_CONFIGURED);
        Mockito.doThrow(failure).when(configChecker).requireConfig(actor);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> matchService.generate(actor, 10L, null)).isSameAs(failure);
        Mockito.verifyNoInteractions(roleDetectionService);
        verify(modelGateway, never()).generateStructured(any(), any(), any());
        verify(matchMapper, never()).insert(any(JobStudentMatch.class));
    }

    @Test
    void 报告输入读取_保留完整JSON并隔离维度与证据集合() throws Exception {
        var modelResult = buildAiResult();
        var weights = new MatchWeightConfigResponse(
                new BigDecimal("0.20"), new BigDecimal("0.45"), new BigDecimal("0.15"), new BigDecimal("0.20"));
        var dimensions = new LinkedHashMap<>(modelResult.dimensions());
        var evidence = new ArrayList<>(Arrays.asList("原始证据", null));
        dimensions.put("basic", new DimensionMatchResponse("岗位", "学生", 70, "差距", evidence));
        dimensions.put("reserved", null);
        var source = new JobStudentMatchResponse(modelResult.id(), modelResult.jobId(), modelResult.targetRoleType(),
                modelResult.overallScore(), dimensions, weights, modelResult.matchedHighlights(), modelResult.criticalGaps(),
                modelResult.matchedKeywords(), modelResult.missingKeywords(), modelResult.keySkillMatchRate(), modelResult.summary());
        evidence.clear();
        dimensions.clear();
        Assertions.assertThat(source.dimensions().get("basic").evidence()).containsExactly("原始证据", null);
        assertThrows(UnsupportedOperationException.class, () -> source.dimensions().get("basic").evidence().clear());
        doReturn(source).when(matchService).getOrNull(actor, 12L);
        prepareReportRecord(12L, source);
        var snapshot = matchService.prepareReportInput(actor, 12L).match();
        var json = new ObjectMapper();
        Assertions.assertThat(json.<JsonNode>valueToTree(snapshot)).isEqualTo(json.<JsonNode>valueToTree(source));
        assertEquals(new BigDecimal("0.20"), snapshot.weights().basic());
        Assertions.assertThat(snapshot.dimensions()).containsEntry("reserved", null);
        assertEquals(70, snapshot.dimensions().get("basic").score());
        Assertions.assertThat(snapshot.dimensions().get("basic").evidence())
                .containsExactly("原始证据", null);
        assertThrows(UnsupportedOperationException.class, () -> snapshot.dimensions().clear());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.dimensions().get("basic").evidence().clear());
        verify(modelGateway, never()).generateStructured(any(), any(), any());
    }

    @Test
    void 报告输入准备_缺少记录_使用默认权重生成() {
        prepareJobAndProfiles(12L, "java-backend");
        doReturn(buildAiResult()).when(modelGateway).generateStructured(any(), any(ModelRequest.class),
                eq(JobStudentMatchResponse.class));
        var saved = new java.util.concurrent.atomic.AtomicReference<JobStudentMatch>();
        Mockito.doAnswer(call -> saved.get()).when(matchMapper).selectOne(any());
        Mockito.doAnswer(call -> {
            JobStudentMatch record = call.getArgument(0);
            record.setId(10L);
            saved.set(record);
            return 1;
        }).when(matchMapper).insertIfAbsent(any(JobStudentMatch.class));
        var input = matchService.prepareReportInput(actor, 12L);
        assertEquals("java-backend", input.match().targetRoleType());
        assertEquals(10L, input.match().id());
        assertEquals(1L, input.matchRevision());
        verify(matchService).generate(actor, 12L, null);
    }

    @Test
    void 生成匹配_缺少评分与维度_保留已有证据并按零分计算() throws Exception {
        var modelResult = new ObjectMapper().readValue("""
                {"dimensions":{"basic":{"jobSide":"岗位","studentSide":"学生","gap":"差距","evidence":["证据",null]},
                               "professionalSkill":{"score":80},"extra":{"score":100}}}
                """, JobStudentMatchResponse.class);
        wireHappyPath(12L, "java-backend", modelResult);

        var result = matchService.generate(actor, 12L, null);

        assertNull(modelResult.dimensions().get("basic").score());
        Assertions.assertThat(result.dimensions()).containsOnlyKeys(
                "basic", "professionalSkill", "professionalQuality", "developmentPotential");
        assertEquals(new DimensionMatchResponse("岗位", "学生", 0, "差距", Arrays.asList("证据", null)),
                result.dimensions().get("basic"));
        assertEquals(new DimensionMatchResponse(null, null, 0, null, List.of()),
                result.dimensions().get("professionalQuality"));
        assertEquals(36, result.overallScore());
    }

    @Test
    void 匹配权重_仅覆盖基础要求_其余维度按岗位默认值参与归一化() {
        var override = new MatchWeightConfigResponse(new BigDecimal("0.45"), null, null, null);

        var resolved = MatchWeightResolver.resolve(JobRole.JAVA, override);

        assertEquals(new MatchWeightConfigResponse(new BigDecimal("0.3600"), new BigDecimal("0.3600"),
                new BigDecimal("0.1200"), new BigDecimal("0.1600")), resolved);
        assertEquals(new BigDecimal("0.20"), MatchWeightResolver.defaultFor(JobRole.JAVA).basic());
        assertNull(override.professionalSkill());
    }

    @Test
    void generate_promptRouting_shouldUseDefaultPrompt_forUnknownRole() {
        Long jobId = 12L;
        wireHappyPath(jobId, "weird-unknown-role", buildAiResult());

        matchService.generate(actor, jobId, null);

        verify(modelGateway).generateStructured(eq(new CurrentActor(USER_ID)), argThat((ModelRequest req) -> req.prompt().variables().isEmpty()
                        && "job-student-match/default".equals(req.prompt().name())), eq(JobStudentMatchResponse.class));
        verify(matchMapper).insertIfAbsent(argThat(match -> USER_ID.equals(match.getUserId()) && jobId.equals(match.getJobId())));
    }

    @Test
    void generate_userMessage_shouldInlineWeightsAndKeywords() {
        Long jobId = 15L;
        wireHappyPath(jobId, "java-backend", buildAiResult());

        matchService.generate(actor, jobId, null);

        ArgumentCaptor<ModelRequest> userMessageCaptor =
                ArgumentCaptor.forClass(ModelRequest.class);
        verify(modelGateway).generateStructured(eq(new CurrentActor(USER_ID)), userMessageCaptor.capture(), eq(JobStudentMatchResponse.class));
        assertTrue(userMessageCaptor.getValue().prompt().variables().isEmpty());
        assertEquals("job-student-match/java-backend", userMessageCaptor.getValue().prompt().name());

        String userMessage = userMessageCaptor.getValue().message();
        assertTrue(userMessage.contains("权重配置"),
                "userMessage 必须内联权重配置；否则 LLM 拿不到打分依据：" + userMessage);
        assertTrue(userMessage.contains("岗位关键词"),
                "userMessage 必须内联岗位关键词；否则 LLM 没法做命中判断：" + userMessage);
        assertTrue(userMessage.contains("开发业务接口"),
                "userMessage 必须内联岗位描述：" + userMessage);
        assertTrue(userMessage.contains("Spring") && userMessage.contains("MySQL"),
                "userMessage 必须包含具体的岗位关键词列表内容：" + userMessage);
    }

    @Test
    void generate_modelGatewayThrows_shouldThrow11001_matchGenerationFailed() {
        Long jobId = 21L;
        prepareJobAndProfiles(jobId, "java-backend");
        doThrow(new RuntimeException("llm down")).when(modelGateway)
                .generateStructured(any(), argThat((ModelRequest req) -> req.prompt().variables().isEmpty()), eq(JobStudentMatchResponse.class));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> matchService.generate(actor, jobId, null));
        assertEquals(ErrorCode.MATCH_GENERATION_FAILED.getCode(), ex.getCode());
        verify(matchMapper, never()).insertIfAbsent(any(JobStudentMatch.class));
    }

    @Test
    void generate_modelGatewayReturnsNull_shouldThrow11001_matchGenerationFailed() {
        Long jobId = 22L;
        prepareJobAndProfiles(jobId, "java-backend");
        doReturn(null).when(modelGateway).generateStructured(any(), argThat((ModelRequest req) -> req.prompt().variables().isEmpty()), eq(JobStudentMatchResponse.class));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> matchService.generate(actor, jobId, null));
        assertEquals(ErrorCode.MATCH_GENERATION_FAILED.getCode(), ex.getCode());
        verify(matchMapper, never()).insertIfAbsent(any(JobStudentMatch.class));
    }

    @Test
    void generate_studentProfileMissing_shouldThrow11002_preconditionMissing() {
        Long jobId = 23L;
        lenient().doReturn(buildJobDetail()).when(jobService).getDetail(jobId);
        lenient().doReturn(buildJobDetail()).when(jobService).findAnalysisInput(jobId);
        lenient().doReturn(buildJobDetail()).when(jobService).lockAnalysisInput(jobId);
        doReturn(null).when(studentCapabilityProfileService).findVersionedProfile(actor);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> matchService.generate(actor, jobId, null));
        assertEquals(ErrorCode.MATCH_PRECONDITION_MISSING.getCode(), ex.getCode());
        Mockito.verifyNoInteractions(roleDetectionService);
        verify(modelGateway, never()).generateStructured(any(), any(ModelRequest.class), any());
        verify(matchMapper, never()).insertIfAbsent(any(JobStudentMatch.class));
    }

    @Test
    void generate_jobDetailMissing_shouldThrow10001_jobNotFound() {
        Long jobId = 24L;
        doReturn(null).when(jobService).findAnalysisInput(jobId);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> matchService.generate(actor, jobId, null));
        assertEquals(ErrorCode.JOB_NOT_FOUND.getCode(), ex.getCode());
        verify(matchMapper, never()).insertIfAbsent(any(JobStudentMatch.class));
    }

    @Test
    void generate_jobRemovedBeforeSave_shouldRejectConflictAndSkipSave() {
        Long jobId = 25L;
        doReturn(buildJobDetail()).doReturn(null).when(jobService).findAnalysisInput(jobId);
        stubRole("java-backend");
        lenient().doReturn(new VersionedStudentProfile(1L, 1L, buildStudentProfile()))
                .when(studentCapabilityProfileService).findVersionedProfile(actor);
        lenient().doReturn(new VersionedStudentProfile(1L, 1L, buildStudentProfile()))
                .when(studentCapabilityProfileService).lockCurrentProfile(actor);
        doReturn(buildAiResult()).when(modelGateway).generateStructured(any(), any(ModelRequest.class), any());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> matchService.generate(actor, jobId, null));

        assertEquals(ErrorCode.MATCH_GENERATION_CONFLICT.getCode(), ex.getCode());
        verify(matchMapper, never()).insertIfAbsent(any(JobStudentMatch.class));
    }

    // ========================================================
    // getOrNull / getDefaultWeights 轻量校验
    // ========================================================

    @Test
    void getOrNull_whenNotFound_shouldReturnNull() {
        doReturn(null).when(matchMapper).selectOne(any(LambdaQueryWrapper.class));

        JobStudentMatchResponse dto = matchService.getOrNull(actor, 99L);

        assertNull(dto);
    }

    @Test
    void getOrNull_whenJsonColumnsBlank_shouldReturnEmptyDimensions() {
        JobStudentMatch entity = new JobStudentMatch();
        entity.setJobId(99L);
        entity.setDimensionDetail("  ");
        entity.setWeights(null);
        doReturn(entity).when(matchMapper).selectOne(any(LambdaQueryWrapper.class));

        JobStudentMatchResponse dto = matchService.getOrNull(actor, 99L);

        assertTrue(dto.dimensions().isEmpty());
        assertNull(dto.weights());
    }

    @Test
    void getOrNull_whenDimensionDetailInvalid_shouldThrow() {
        JobStudentMatch entity = new JobStudentMatch();
        entity.setJobId(99L);
        entity.setDimensionDetail("{bad-json");
        doReturn(entity).when(matchMapper).selectOne(any(LambdaQueryWrapper.class));

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> matchService.getOrNull(actor, 99L));

        assertInstanceOf(JacksonException.class, ex.getCause());
    }

    @Test
    void generate_whenDimensionSerializationFails_shouldThrowAndSkipSave() {
        Long jobId = 24L;
        prepareJobAndProfiles(jobId, "java-backend");
        doReturn(buildAiResult()).when(modelGateway).generateStructured(any(), any(ModelRequest.class), any());
        ReflectionTestUtils.setField(matchService, "objectMapper", new ObjectMapper() {
            @Override
            public String writeValueAsString(Object value) throws JacksonException {
                if (value instanceof Map<?, ?>) {
                    throw new JsonWriteFailure("dimension");
                }
                return super.writeValueAsString(value);
            }
        });

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> matchService.generate(actor, jobId, null));

        assertInstanceOf(JacksonException.class, ex.getCause());
        verify(matchMapper, never()).insertIfAbsent(any(JobStudentMatch.class));
        verify(matchMapper, never()).updateById(any(JobStudentMatch.class));
    }

    @Test
    void getDefaultWeights_forFrontendJob_shouldReturnFrontendDefaults() {
        Long jobId = 31L;
        lenient().doReturn(buildJobDetail()).when(jobService).getDetail(jobId);
        lenient().doReturn(buildJobDetail()).when(jobService).findAnalysisInput(jobId);
        lenient().doReturn(buildJobDetail()).when(jobService).lockAnalysisInput(jobId);
        stubRole("frontend");

        var weights = matchService.getDefaultWeights(actor, jobId);

        // FRONTEND 默认 0.20 / 0.45 / 0.15 / 0.20，总和 1.0
        assertEquals(0, weights.professionalSkill().compareTo(new BigDecimal("0.45")));
    }

    @Test
    void getMyPage_shouldNormalizePagingAndDelegateToMapper() {
        JobStudentMatchListItemResponse item = new JobStudentMatchListItemResponse(1L, 11L, "Java 后端", "ZDMJ", 82,
                new BigDecimal("0.7500"), "可投递", LocalDateTime.of(2026, 8, 13, 12, 0));

        Page<JobStudentMatchListItemResponse> mpPage = new Page<>(1, 20);
        mpPage.setRecords(List.of(item));
        mpPage.setTotal(1);
        doReturn(mpPage).when(matchMapper).selectMyMatchPage(any(Page.class), eq(USER_ID));

        PageDTO<JobStudentMatchListItemResponse> page = matchService.getMyPage(actor, null, null);

        assertEquals(1, page.getPage());
        assertEquals(20, page.getLimit());
        assertEquals(1L, page.getTotal());
        assertEquals(1, page.getList().size());
        assertEquals(11L, page.getList().get(0).jobId());
        verify(matchMapper).selectMyMatchPage(any(Page.class), eq(USER_ID));
    }

    @Test
    void getMyPage_whenLimitTooLarge_shouldCapAt100() {
        Page<JobStudentMatchListItemResponse> mpPage = new Page<>(1, 100);
        mpPage.setRecords(List.of());
        mpPage.setTotal(0);
        doReturn(mpPage).when(matchMapper).selectMyMatchPage(any(Page.class), eq(USER_ID));

        PageDTO<JobStudentMatchListItemResponse> page = matchService.getMyPage(actor, 1, 500);

        assertEquals(100, page.getLimit());
        assertTrue(page.getList().isEmpty());
        verify(matchMapper).selectMyMatchPage(any(Page.class), eq(USER_ID));
    }

    @Test
    void saveMatch_whenAbsent_shouldInsert() {
        JobStudentMatch draft = ownedDraft();
        doReturn(1).when(matchMapper).insertIfAbsent(draft);
        draft.setId(5L);
        assertSame(draft, matchService.saveMatch(draft, null));
        assertEquals(1L, draft.getRevision());
    }

    @Test
    void saveMatch_whenOwnedRowExists_shouldCompareRevision() {
        JobStudentMatch draft = ownedDraft();
        JobStudentMatch existing = ownedDraft();
        existing.setId(9L);
        existing.setRevision(3L);
        doReturn(1).when(matchMapper).replaceIfRevision(draft, 3L);
        assertSame(draft, matchService.saveMatch(draft, existing));
        assertEquals(9L, draft.getId());
        assertEquals(4L, draft.getRevision());
        verify(matchMapper, never()).insertIfAbsent(any());
    }

    @Test
    void saveMatch_whenInsertRaces_shouldReject() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> matchService.saveMatch(ownedDraft(), null));
        assertEquals(11003, ex.getCode());
        verify(matchMapper, never()).selectOne(any());
    }

    @Test
    void saveMatch_whenRevisionChanged_shouldReject() {
        JobStudentMatch existing = ownedDraft();
        existing.setId(9L);
        existing.setRevision(1L);
        BusinessException ex = assertThrows(BusinessException.class,
                () -> matchService.saveMatch(ownedDraft(), existing));
        assertEquals(11003, ex.getCode());
    }

    @Test
    void saveMatch_whenUserMissing_shouldRejectBeforeQuery() {
        JobStudentMatch draft = ownedDraft();
        draft.setUserId(null);
        BusinessException ex = assertThrows(BusinessException.class, () -> matchService.saveMatch(draft, null));
        assertEquals(ErrorCode.VALIDATION_ERROR.getCode(), ex.getCode());
        verify(matchMapper, never()).selectOne(any());
    }

    // ========================================================
    // 辅助构造
    // ========================================================

    /**
     * 串联 happy path：岗位与画像就绪，模型返回结果，短事务中插入新匹配记录。
     */
    private void wireHappyPath(Long jobId, String roleType, JobStudentMatchResponse aiResult) {
        prepareJobAndProfiles(jobId, roleType);
        doReturn(aiResult).when(modelGateway).generateStructured(any(), argThat((ModelRequest req) -> req.prompt().variables().isEmpty()), eq(JobStudentMatchResponse.class));
        doReturn(null).when(matchMapper).selectOne(any());
        Mockito.doAnswer(call -> {
            call.<JobStudentMatch>getArgument(0).setId(10L);
            return 1;
        }).when(matchMapper).insertIfAbsent(any(JobStudentMatch.class));
    }

    private void prepareJobAndProfiles(Long jobId, String roleType) {
        lenient().doReturn(buildJobDetail()).when(jobService).getDetail(jobId);
        lenient().doReturn(buildJobDetail()).when(jobService).findAnalysisInput(jobId);
        lenient().doReturn(buildJobDetail()).when(jobService).lockAnalysisInput(jobId);
        stubRole(roleType);
        lenient().doReturn(new VersionedStudentProfile(1L, 1L, buildStudentProfile()))
                .when(studentCapabilityProfileService).findVersionedProfile(actor);
        lenient().doReturn(new VersionedStudentProfile(1L, 1L, buildStudentProfile()))
                .when(studentCapabilityProfileService).lockCurrentProfile(actor);
    }

    /**
     * 准备已保存的匹配与对应输入，供公开报告入口校验来源和读取匹配结果。
     * @param jobId 岗位编号
     * @param source 已保存结果的字段
     */
    private void prepareReportRecord(Long jobId, JobStudentMatchResponse source) throws Exception {
        var json = new ObjectMapper();
        var job = buildJobDetail();
        var profile = new VersionedStudentProfile(1L, 1L, buildStudentProfile());
        var record = new JobStudentMatch();
        record.setId(source.id());
        record.setJobId(source.jobId());
        record.setRevision(1L);
        record.setStudentCapabilityProfileId(profile.id());
        record.setTargetRoleType(source.targetRoleType());
        record.setOverallScore(source.overallScore());
        record.setDimensionDetail(json.writeValueAsString(source.dimensions()));
        record.setWeights(json.writeValueAsString(source.weights()));
        record.setMatchedHighlights(source.matchedHighlights());
        record.setCriticalGaps(source.criticalGaps());
        record.setMatchedKeywords(source.matchedKeywords());
        record.setMissingKeywords(source.missingKeywords());
        record.setKeySkillMatchRate(source.keySkillMatchRate());
        record.setSummary(source.summary());
        record.setInputFingerprint(java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256")
                        .digest(json.writeValueAsBytes(List.of(job, profile, source.weights())))));
        doReturn(job).when(jobService).lockAnalysisInput(jobId);
        doReturn(profile).when(studentCapabilityProfileService).lockCurrentProfile(actor);
        doReturn(record).when(matchMapper).selectOne(any());
    }

    private void stubRole(String roleType) {
        doReturn(new JobRoleDetectionResult(JobRole.fromString(roleType), 0.8, "测试识别"))
                .when(roleDetectionService).detect(any(), any());
    }

    private static final class JsonWriteFailure extends JacksonException {
        private JsonWriteFailure(String message) {
            super(message);
        }
    }

    private static JobStudentMatch ownedDraft() {
        JobStudentMatch draft = new JobStudentMatch();
        draft.setUserId(7L);
        draft.setJobId(3L);
        draft.setOverallScore(80);
        return draft;
    }

    private static JobListItemResponse buildJobDetail() {
        JobListItemResponse dto = new JobListItemResponse(null, null, "Java 后端开发", null, "ZDMJ",
                "Java + Spring + MySQL + Redis\n开发业务接口\n维护线上服务\n熟悉 Spring Boot\n熟悉 MySQL 索引", "深圳", null, null,
                null, null, null, List.of("Java", "Spring", "MySQL", "Redis"), null, null, null);

        return dto;
    }

    private static StudentProfileSnapshot buildStudentProfile() {
        return new StudentProfileSnapshot(null, "Java、Spring Boot、MySQL", "蓝桥杯省赛二等奖", "校赛二等奖",
                "自学 Redis", "曾在比赛 48h 内交付", "社团组织活动", "实习 3 个月", null, null,
                List.of("基础扎实"), List.of(new StudentCapabilitySuggestion("技能缺失", null,
                        "缺少 Kafka 相关实践", "在项目中补充消息队列场景")), "Java 方向应届生");
    }

    private static JobStudentMatchResponse buildAiResult() {

        Map<String, DimensionMatchResponse> dims = new LinkedHashMap<>();
        for (MatchDimension d : MatchDimension.values()) {
            dims.put(d.getCode(), new DimensionMatchResponse("job-" + d.getCode(), "stu-" + d.getCode(),
                    70, "gap-" + d.getCode(), List.of("e1", "e2")));
        }
        return new JobStudentMatchResponse(null, null, "java-backend", null, dims, null, List.of("Java 基础扎实"),
                List.of("缺少消息队列经验"), List.of("Java", "Spring", "MySQL"), List.of("Redis"), null, "整体可投递");
    }
}

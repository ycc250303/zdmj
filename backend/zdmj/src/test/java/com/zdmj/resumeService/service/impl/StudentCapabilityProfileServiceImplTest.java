package com.zdmj.resumeService.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.document.DocumentTextExtractor;
import com.zdmj.jobService.enums.JobRole;
import com.zdmj.jobService.dto.JobRoleDetectionResult;
import com.zdmj.jobService.service.impl.JobRoleDetectionServiceImpl;
import com.zdmj.modelService.service.ModelGateway;
import com.zdmj.modelService.dto.ModelRequest;
import com.zdmj.modelService.service.UserLlmConfigChecker;
import com.zdmj.resumeService.dto.StudentCapabilityScoreDetail;
import com.zdmj.resumeService.dto.StudentCapabilitySuggestion;
import com.zdmj.resumeService.dto.ResumeTextRequest;
import com.zdmj.resumeService.dto.StudentCapabilityAnalysis;
import com.zdmj.resumeService.dto.StudentProfileSnapshot;
import com.zdmj.resumeService.entity.StudentCapabilityProfile;
import com.zdmj.resumeService.mapper.StudentCapabilityProfileMapper;
import com.zdmj.testsupport.MutableClock;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证学生画像生成、评分归一化、版本写入及公开读取的业务契约。 */
@ExtendWith(MockitoExtension.class)
@SuppressWarnings("null")
class StudentCapabilityProfileServiceImplTest {

    private final CurrentActor actor = new CurrentActor(1L);

    @Mock
    private ModelGateway modelGateway;
    @Mock
    private UserLlmConfigChecker configChecker;
    @Mock
    private DocumentTextExtractor textExtractor;
    @Mock
    private StudentCapabilityProfileMapper studentCapabilityProfileMapper;

    @Mock
    private PlatformTransactionManager transactionManager;
    @Mock
    private TransactionStatus transactionStatus;
    private final MutableClock clock = new MutableClock(ZoneId.of("Asia/Shanghai"));

    private StudentCapabilityProfileServiceImpl service;
    private static boolean tableInfoInitialized;

    @BeforeEach
    void setUp() {
        initMybatisPlusLambdaCache();
        clock.setInstant(Instant.parse("2026-11-29T02:00:00Z"));
        lenient().when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        service = spy(new StudentCapabilityProfileServiceImpl(studentCapabilityProfileMapper, modelGateway, configChecker, JsonMapper.builder().configureForJackson2().build(),
                textExtractor, new JobRoleDetectionServiceImpl(modelGateway), new TransactionTemplate(transactionManager), clock));
    }

    @Test
    void 上传画像_未配置模型_在读取文件前拒绝() throws Exception {
        var file = Mockito.mock(MultipartFile.class);
        var failure = new BusinessException(ErrorCode.USER_LLM_NOT_CONFIGURED);
        doThrow(failure).when(configChecker).requireConfig(actor);
        org.junit.jupiter.api.Assertions.assertSame(failure,
                assertThrows(BusinessException.class, () -> service.generateProfile(actor, file)));
        verify(file, never()).getInputStream();
        Mockito.verifyNoInteractions(textExtractor, studentCapabilityProfileMapper);
        verify(modelGateway, never()).generateStructured(any(), any(), any());
    }

    @Test
    void 上传文件解析读取失败保留原因并关闭输入流() throws Exception {
        MultipartFile file = Mockito.mock(MultipartFile.class);
        InputStream input = Mockito.mock(InputStream.class);
        doReturn(false).when(file).isEmpty();
        doReturn(input).when(file).getInputStream();
        IOException cause = new IOException("request read failed");
        doThrow(cause).when(textExtractor).extractText(same(input), eq(100_000));

        BusinessException failure = assertThrows(BusinessException.class, () -> service.generateProfile(actor, file));

        assertEquals(ErrorCode.FILE_READ_FAILED.getCode(), failure.getCode());
        assertEquals(cause, failure.getCause());
        verify(input).close();
        verify(modelGateway, never()).generateStructured(any(), any(), any());
    }

    @Test
    void 带版本画像读取_保留全部JSON字段并隔离集合修改() throws Exception {
        var strengths = new ArrayList<>(Arrays.asList("Java", null));
        var suggestions = new ArrayList<>(Arrays.asList(
                new StudentCapabilitySuggestion("技能", "高", "缺少证据", "完善项目"), null));
        var source = new StudentProfileSnapshot("java-backend", "Java", "竞赛获奖", "创新实践",
                "自主学习", "按期交付", "协作沟通", "实习实践", 80,
                new StudentCapabilityScoreDetail(30, 20, 10, 10, 10), strengths, suggestions, "画像评价");
        var json = new ObjectMapper();
        var entity = new StudentCapabilityProfile();
        entity.setId(1L);
        entity.setRevision(2L);
        entity.setTargetRoleType(source.targetRoleType());
        entity.setProfessionalSkills(source.professionalSkills());
        entity.setHonorsAndAwards(source.honorsAndAwards());
        entity.setInnovationAbility(source.innovationAbility());
        entity.setLearningAbility(source.learningAbility());
        entity.setPressureResistance(source.pressureResistance());
        entity.setCommunicationAbility(source.communicationAbility());
        entity.setPracticalAbility(source.practicalAbility());
        entity.setCompetitivenessScore(source.competitivenessScore());
        entity.setScoreDetail(json.writeValueAsString(source.scoreDetail()));
        entity.setStrengths(strengths);
        entity.setSuggestions(json.writeValueAsString(source.suggestions()));
        entity.setSummary(source.summary());
        doReturn(entity).when(studentCapabilityProfileMapper).selectOne(any());
        var versioned = service.findVersionedProfile(actor);
        assertEquals(1L, versioned.id());
        assertEquals(2L, versioned.revision());
        var snapshot = versioned.profile();
        assertThat(json.<JsonNode>valueToTree(snapshot))
                .isEqualTo(json.<JsonNode>valueToTree(source));
        assertEquals(snapshot, service.getCurrentUserProfile(actor));
        strengths.clear();
        suggestions.clear();
        assertEquals(source, snapshot);
        assertThat(snapshot.strengths()).containsExactly("Java", null);
        assertThat(snapshot.suggestions()).hasSize(2);
        assertThrows(UnsupportedOperationException.class, () -> snapshot.strengths().clear());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.suggestions().clear());
        doReturn(null).when(studentCapabilityProfileMapper).selectOne(any());
        assertNull(service.findVersionedProfile(actor));
    }

    @Test
    void getCurrentUserProfile_notFound_shouldThrow404() {
        doReturn(null).when(studentCapabilityProfileMapper).selectOne(any());

        BusinessException ex = assertThrows(BusinessException.class, () -> service.getCurrentUserProfile(actor));

        assertEquals(ErrorCode.CAPABILITY_PROFILE_NOT_FOUND.getCode(), ex.getCode());
        verify(studentCapabilityProfileMapper).selectOne(any());
    }

    @Test
    void generateProfile_missingInput_shouldThrow400AndSkipLlm() {
        ResumeTextRequest req = new ResumeTextRequest(null);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.generateProfile(actor, req));

        assertEquals(ErrorCode.VALIDATION_ERROR.getCode(), ex.getCode());
        verify(modelGateway, never()).generateStructured(any(), any(ModelRequest.class), eq(StudentCapabilityAnalysis.class));
    }

    @ParameterizedTest
    @CsvSource({
            "true, 能力画像生成失败，请稍后重试",
            "false, 大模型生成能力画像失败，请稍后重试"
    })
    void generateProfile_modelFailure_shouldReturnScenarioMessage(boolean invalidSchema, String expectedMessage) {
        ResumeTextRequest req = new ResumeTextRequest("java spring boot redis mysql");
        RuntimeException failure = invalidSchema ? new IllegalStateException("bad schema") : new RuntimeException("timeout");
        doThrow(failure).when(modelGateway)
                .generateStructured(any(), any(ModelRequest.class), eq(StudentCapabilityAnalysis.class));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.generateProfile(actor, req));

        assertEquals(ErrorCode.CAPABILITY_PROFILE_GENERATION_FAILED.getCode(), ex.getCode());
        assertEquals(expectedMessage, ex.getMessage());
        verify(modelGateway).generateStructured(any(), any(ModelRequest.class), eq(StudentCapabilityAnalysis.class));
    }

    @ParameterizedTest
    @MethodSource("profileScores")
    void generateProfile_newProfile_shouldNormalizeAndSave(StudentCapabilityScoreDetail detail,
            Integer modelScore, int expectedScore) {
        ResumeTextRequest req = new ResumeTextRequest("java spring boot redis mysql");

        var json = new ObjectMapper();
        var raw = json.createObjectNode();
        raw.put("targetRoleType", "frontend");
        raw.set("competitivenessScore", json.valueToTree(modelScore));
        raw.set("scoreDetail", json.valueToTree(detail));
        raw.putArray("strengths").add("技能匹配");
        raw.put("summary", "可投递初级 Java 岗位");
        raw.putArray("suggestions").addObject().put("category", "技能缺失")
                .put("issue", "缺少 JVM 调优相关实践").put("recommendation", "补充压测数据");
        var ai = json.treeToValue(raw, StudentCapabilityAnalysis.class);
        doReturn(ai).when(modelGateway).generateStructured(any(), any(ModelRequest.class), eq(StudentCapabilityAnalysis.class));
        doReturn(null).when(studentCapabilityProfileMapper).selectOne(any());
        doAnswer(call -> {
            call.<StudentCapabilityProfile>getArgument(0).setId(99L);
            return 1;
        }).when(studentCapabilityProfileMapper).insertIfAbsent(any(StudentCapabilityProfile.class));

        StudentProfileSnapshot out = service.generateProfile(actor, req);

        assertNotNull(out);
        assertEquals("java-backend", out.targetRoleType());
        assertEquals(ai.suggestions(), out.suggestions());
        assertEquals(expectedScore, out.competitivenessScore());
        assertEquals(detail, out.scoreDetail());
        assertEquals("可投递初级 Java 岗位", out.summary());
        assertEquals(1, out.strengths().size());
        var saved = ArgumentCaptor.forClass(StudentCapabilityProfile.class);
        verify(studentCapabilityProfileMapper).insertIfAbsent(saved.capture());
        assertEquals(ai.strengths(), saved.getValue().getStrengths());
        assertEquals(ai.summary(), saved.getValue().getSummary());
        assertEquals(expectedScore, saved.getValue().getCompetitivenessScore());
        if (detail == null) {
            assertNull(saved.getValue().getScoreDetail());
        }
        verify(studentCapabilityProfileMapper, never()).replaceIfRevision(any(StudentCapabilityProfile.class), anyLong());
    }

    /**
     * 提供评分明细的部分值、满分及缺失场景，验证生成入口重算总分并保持空列语义。
     *
     * @return 评分明细、模型总分与预期保存总分；无参数
     */
    private static Stream<Arguments> profileScores() {
        return Stream.of(
                Arguments.of(new StudentCapabilityScoreDetail(null, null, 7, null, null), null, 7),
                Arguments.of(new StudentCapabilityScoreDetail(40, 20, 15, 15, 10), null, 100),
                Arguments.of(null, 88, 0),
                Arguments.of(null, null, 0));
    }

    /**
     * 构造仅提供评分的专项评估。
     * @param detail 模型评分明细，允许缺省
     * @return 专项评估结果
     */
    private static StudentCapabilityAnalysis analysisWithScores(StudentCapabilityScoreDetail detail) {
        return new StudentCapabilityAnalysis(null, null, null, null, null, null, null, detail, null, null, null);
    }

    @Test
    void generateProfile_withFile_shouldExtractTextAndCloseStream() throws Exception {
        MultipartFile file = Mockito.mock(MultipartFile.class);
        InputStream input = Mockito.mock(InputStream.class);
        when(file.isEmpty()).thenReturn(false);
        when(file.getInputStream()).thenReturn(input);
        when(textExtractor.extractText(same(input), eq(100_000)))
                .thenReturn("java spring boot redis mysql project experience");

        StudentCapabilityScoreDetail detail = new StudentCapabilityScoreDetail(20,
                null, null, null, null);

        var ai = analysisWithScores(detail);
        doReturn(ai).when(modelGateway).generateStructured(any(), any(ModelRequest.class), eq(StudentCapabilityAnalysis.class));
        doReturn(null).when(studentCapabilityProfileMapper).selectOne(any());
        doAnswer(call -> {
            call.<StudentCapabilityProfile>getArgument(0).setId(99L);
            return 1;
        }).when(studentCapabilityProfileMapper).insertIfAbsent(any(StudentCapabilityProfile.class));

        StudentProfileSnapshot out = service.generateProfile(actor, file);

        assertNotNull(out);
        verify(input).close();
    }

    @Test
    void generateProfile_emptyFile_shouldReject() {
        MultipartFile file = Mockito.mock(MultipartFile.class);
        when(file.isEmpty()).thenReturn(true);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.generateProfile(actor, file));

        assertEquals(ErrorCode.FILE_EMPTY.getCode(), ex.getCode());
        verify(modelGateway, never()).generateStructured(any(), any(), any());
    }

    @Test
    void generateProfile_existingProfile_shouldReplaceExpectedRevision() {
        ResumeTextRequest req = new ResumeTextRequest("java spring boot redis mysql");

        StudentCapabilityScoreDetail detail = new StudentCapabilityScoreDetail(30,
                15, 10, 8, 3);

        var ai = analysisWithScores(detail);
        doReturn(ai).when(modelGateway).generateStructured(any(), any(ModelRequest.class), eq(StudentCapabilityAnalysis.class));

        StudentCapabilityProfile existing = new StudentCapabilityProfile();
        existing.setId(88L);
        existing.setUserId(1L);
        existing.setRevision(7L);
        existing.setCreatedAt(LocalDateTime.of(2026, 11, 1, 10, 0));
        doReturn(existing).when(studentCapabilityProfileMapper).selectOne(any());
        doReturn(1).when(studentCapabilityProfileMapper).replaceIfRevision(any(StudentCapabilityProfile.class), eq(7L));

        StudentProfileSnapshot out = service.generateProfile(actor, req);

        assertNotNull(out);
        assertEquals(66, out.competitivenessScore());
        var saved = ArgumentCaptor.forClass(StudentCapabilityProfile.class);
        verify(studentCapabilityProfileMapper).replaceIfRevision(saved.capture(), eq(7L));
        assertEquals(88L, saved.getValue().getId());
        assertEquals(1L, saved.getValue().getUserId());
        assertEquals(8L, saved.getValue().getRevision());
        assertEquals(existing.getCreatedAt(), saved.getValue().getCreatedAt());
        assertEquals(LocalDateTime.now(clock), saved.getValue().getUpdatedAt());
        verify(transactionManager).commit(transactionStatus);
        verify(studentCapabilityProfileMapper, never()).insertIfAbsent(any(StudentCapabilityProfile.class));
    }

    @Test
    void detect_emptyText_shouldRewriteReasonAndSkipLlm() {
        JobRoleDetectionResult out = ReflectionTestUtils.invokeMethod(service, "detect", actor, "  ");

        assertNotNull(out);
        assertEquals(JobRole.UNKNOWN, out.role());
        assertEquals("简历文本为空", out.reason());
        verify(modelGateway, never()).generateStructured(any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"false,0", "true,0", "false,2", "true,2", "false,1"})
    void 保存结果异常_竞争返回业务冲突_无效行数或缺失编号终止事务(boolean existing, int affected) {
        var ai = analysisWithScores(null);
        doReturn(ai).when(modelGateway).generateStructured(any(), any(), eq(StudentCapabilityAnalysis.class));
        if (existing) {
            var expected = new StudentCapabilityProfile();
            expected.setId(88L);
            expected.setRevision(7L);
            doReturn(expected).when(studentCapabilityProfileMapper).selectOne(any());
            doReturn(affected).when(studentCapabilityProfileMapper).replaceIfRevision(any(), eq(7L));
        } else {
            doReturn(affected).when(studentCapabilityProfileMapper).insertIfAbsent(any());
        }

        RuntimeException exception = assertThrows(RuntimeException.class, () -> service.generateProfile(actor,
                new ResumeTextRequest("Java Spring Boot MySQL Redis")));

        if (affected == 0) {
            assertEquals(ErrorCode.CAPABILITY_PROFILE_GENERATION_CONFLICT.getCode(),
                    assertInstanceOf(BusinessException.class, exception).getCode());
        } else {
            assertInstanceOf(IllegalStateException.class, exception);
        }
        verify(transactionManager).rollback(transactionStatus);
        verify(transactionManager, never()).commit(any());
    }

    @Test
    void 提交失败_传播原异常并终止返回成功结果() {
        doReturn(analysisWithScores(null)).when(modelGateway)
                .generateStructured(any(), any(), eq(StudentCapabilityAnalysis.class));
        doAnswer(call -> {
            call.<StudentCapabilityProfile>getArgument(0).setId(99L);
            return 1;
        }).when(studentCapabilityProfileMapper).insertIfAbsent(any());
        var failure = new TransactionSystemException("提交失败");
        doThrow(failure).when(transactionManager).commit(transactionStatus);

        assertEquals(failure, assertThrows(TransactionSystemException.class,
                () -> service.generateProfile(actor, new ResumeTextRequest("Java Spring Boot MySQL Redis"))));
        verify(studentCapabilityProfileMapper).insertIfAbsent(any());
    }

    @Test
    void getCurrentUserProfileOrNull_notFound_shouldReturnNull() {
        doReturn(null).when(studentCapabilityProfileMapper).selectOne(any());

        StudentProfileSnapshot out = service.getCurrentUserProfileOrNull(actor);

        assertNull(out);
        verify(studentCapabilityProfileMapper).selectOne(any());
    }

    @Test
    void getCurrentUserProfile_profileExistsAndJsonValid_shouldHydrateNestedFields() {
        StudentCapabilityProfile profile = new StudentCapabilityProfile();
        profile.setUserId(1L);
        profile.setPromptName("resume-analysis/java-backend");
        profile.setCompetitivenessScore(72);
        profile.setScoreDetail("{\"contentCompletenessScore\":8}");
        profile.setSuggestions("[{\"category\":\"项目\",\"issue\":\"缺量化\",\"recommendation\":\"补充结果\"}]");
        profile.setStrengths(List.of("项目交付经验"));
        profile.setSummary("具备岗位基础能力");
        doReturn(profile).when(studentCapabilityProfileMapper).selectOne(any());

        StudentProfileSnapshot out = service.getCurrentUserProfile(actor);

        assertNotNull(out);
        assertEquals(72, out.competitivenessScore());
        assertNotNull(out.scoreDetail());
        assertEquals(8, out.scoreDetail().contentCompletenessScore());
        assertEquals(1, out.suggestions().size());
        assertEquals("项目", out.suggestions().get(0).category());
        assertEquals(profile.getStrengths(), out.strengths());
        assertEquals(profile.getSummary(), out.summary());
        verify(studentCapabilityProfileMapper).selectOne(any());
    }

    @Test
    void getCurrentUserProfileOrNull_jsonInvalid_shouldThrow() {
        StudentCapabilityProfile profile = new StudentCapabilityProfile();
        profile.setUserId(1L);
        profile.setPromptName("resume-analysis/frontend");
        profile.setCompetitivenessScore(61);
        profile.setScoreDetail("{bad-json");
        doReturn(profile).when(studentCapabilityProfileMapper).selectOne(any());

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> service.getCurrentUserProfileOrNull(actor));

        assertInstanceOf(JacksonException.class, ex.getCause());
        verify(studentCapabilityProfileMapper, never()).insertIfAbsent(any(StudentCapabilityProfile.class));
        verify(studentCapabilityProfileMapper, never()).replaceIfRevision(any(StudentCapabilityProfile.class), anyLong());
    }

    @Test
    void generateProfile_scoreDetailOutOfRange_shouldThrowBeforeSaving() {
        StudentCapabilityScoreDetail detail = new StudentCapabilityScoreDetail(50,
                null, null, null, null);

        var dto = analysisWithScores(detail);
        doReturn(dto).when(modelGateway).generateStructured(any(), any(), eq(StudentCapabilityAnalysis.class));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.generateProfile(actor, new ResumeTextRequest("Java Spring Boot MySQL Redis")));

        assertEquals(ErrorCode.CAPABILITY_PROFILE_SCORE_INVALID.getCode(), ex.getCode());
        assertNotNull(ex.getMessage());
        verify(studentCapabilityProfileMapper, never()).insertIfAbsent(any());
        verify(studentCapabilityProfileMapper, never()).replaceIfRevision(any(), anyLong());
    }

    @Test
    void generateProfile_whenScoreSerializationFails_shouldThrowAndSkipSave() {
        ResumeTextRequest req = new ResumeTextRequest("java spring boot redis mysql");

        ObjectMapper mapper = Mockito.mock(ObjectMapper.class);
        var failure = assertThrows(JacksonException.class, () -> new ObjectMapper().readTree("{"));
        doThrow(failure).when(mapper).writeValueAsString(any(StudentCapabilityScoreDetail.class));
        ReflectionTestUtils.setField(service, "objectMapper", mapper);

        StudentCapabilityScoreDetail detail = new StudentCapabilityScoreDetail(
                null, null, 7, null, null);

        var ai = analysisWithScores(detail);
        doReturn(ai).when(modelGateway).generateStructured(any(), any(ModelRequest.class), eq(StudentCapabilityAnalysis.class));
        doReturn(null).when(studentCapabilityProfileMapper).selectOne(any());

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> service.generateProfile(actor, req));

        assertInstanceOf(JacksonException.class, ex.getCause());
        verify(studentCapabilityProfileMapper, never()).insertIfAbsent(any(StudentCapabilityProfile.class));
        verify(studentCapabilityProfileMapper, never()).replaceIfRevision(any(StudentCapabilityProfile.class), anyLong());
    }

    @Test
    void generateProfile_pdfParseFailed_shouldThrow400() throws Exception {
        MultipartFile file = Mockito.mock(MultipartFile.class);
        InputStream input = Mockito.mock(InputStream.class);
        when(file.isEmpty()).thenReturn(false);
        when(file.getInputStream()).thenReturn(input);
        when(textExtractor.extractText(same(input), eq(100_000)))
                .thenThrow(new BusinessException(ErrorCode.VALIDATION_ERROR, "文件文本提取失败"));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.generateProfile(actor, file));

        assertEquals(ErrorCode.VALIDATION_ERROR.getCode(), ex.getCode());
        verify(input).close();
        verify(modelGateway, never()).generateStructured(any(), any(), any());
    }

    @Test
    void generateProfile_unreadableFile_shouldFail() throws Exception {
        MultipartFile file = Mockito.mock(MultipartFile.class);
        when(file.isEmpty()).thenReturn(false);
        when(file.getInputStream()).thenThrow(new IOException("disk"));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.generateProfile(actor, file));

        assertEquals(ErrorCode.FILE_READ_FAILED.getCode(), ex.getCode());
        verify(modelGateway, never()).generateStructured(any(), any(), any());
    }

    private static void initMybatisPlusLambdaCache() {
        if (tableInfoInitialized) {
            return;
        }
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, StudentCapabilityProfile.class);
        tableInfoInitialized = true;
    }
}

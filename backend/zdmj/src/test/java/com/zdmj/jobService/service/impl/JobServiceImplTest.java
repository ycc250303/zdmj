package com.zdmj.jobService.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.model.PageDTO;
import com.zdmj.jobService.dto.JobRequest;
import com.zdmj.jobService.dto.JobListItemResponse;
import com.zdmj.jobService.dto.JobPageQueryDTO;
import com.zdmj.jobService.dto.JobResponse;
import com.zdmj.jobService.entity.Company;
import com.zdmj.jobService.entity.Job;
import com.zdmj.jobService.enums.JobEmploymentEnum;
import com.zdmj.jobService.mapper.CompanyMapper;
import com.zdmj.jobService.mapper.JobMapper;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证岗位读写、缓存一致性及分页筛选的业务规则。 */
@ExtendWith(MockitoExtension.class)
class JobServiceImplTest {
    @Mock
    private CompanyMapper companyMapper;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOps;
    @Mock
    private JobMapper jobMapper;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final CurrentActor actor = new CurrentActor(42L);
    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
    private JobServiceImpl jobService;
    private static boolean tableInfoInitialized;

    @BeforeEach
    void setUp() {
        initMybatisPlusLambdaCache();
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        lenient().when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        lenient().when(redisTemplate.execute(any(RedisScript.class), any(List.class))).thenReturn(1L);
        lenient().when(redisTemplate.execute(any(RedisScript.class), any(List.class), anyString(), anyString(), anyString()))
                .thenReturn(1L);
        jobService = spy(new JobServiceImpl(jobMapper, companyMapper, redisTemplate, objectMapper,
                new TransactionTemplate(transactions), validator));
    }

    @Test
    void getDetail_null_marker_notFound_shouldThrow10001() {
        Long jobId = 101L;
        when(redisTemplate.hasKey(nullMarkerKey(jobId))).thenReturn(true);

        BusinessException ex = assertThrows(BusinessException.class, () -> jobService.getDetail(jobId));

        assertEquals(ErrorCode.JOB_NOT_FOUND.getCode(), ex.getCode());
        verify(jobMapper, never()).selectDetailById(any());
        verify(redisTemplate, never()).opsForValue();
    }

    @Test
    void getDetail_db_miss_notFound_shouldSetNullCacheAndThrow10001() {
        Long jobId = 102L;
        when(redisTemplate.hasKey(nullMarkerKey(jobId))).thenReturn(false);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(detailKey(jobId))).thenReturn(null);
        doReturn(null).when(jobMapper).selectDetailById(jobId);

        BusinessException ex = assertThrows(BusinessException.class, () -> jobService.getDetail(jobId));

        assertEquals(ErrorCode.JOB_NOT_FOUND.getCode(), ex.getCode());
        verify(redisTemplate).execute(any(RedisScript.class),
                eq(List.of("job:detail:version", nullMarkerKey(jobId))),
                eq("0"), eq("1"), eq("60"));
    }

    @Test
    void getDetail_cache_hit_shouldReturnCachedAndSkipDb() throws JacksonException {
        Long jobId = 103L;
        JobListItemResponse cached = new JobListItemResponse(null, null, "cached-java", null, null, null, null, null,
                null, null, null, null, null, null, null, null);

        when(redisTemplate.hasKey(nullMarkerKey(jobId))).thenReturn(false);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(detailKey(jobId))).thenReturn(objectMapper.writeValueAsString(cached));

        JobListItemResponse result = jobService.getDetail(jobId);

        assertEquals("cached-java", result.jobName());
        verify(jobMapper, never()).selectDetailById(any());
    }

    @Test
    void getDetail_db_hit_shouldCacheAndReturnDbValue() throws JacksonException {
        Long jobId = 104L;
        JobListItemResponse dbValue = new JobListItemResponse(null, null, "db-java", null, "ACME", null, null, null, null,
                null, null, null, null, null, null, null);

        when(redisTemplate.hasKey(nullMarkerKey(jobId))).thenReturn(false);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(detailKey(jobId))).thenReturn(null);
        doReturn(dbValue).when(jobMapper).selectDetailById(jobId);

        JobListItemResponse result = jobService.getDetail(jobId);

        assertEquals("db-java", result.jobName());
        assertEquals("ACME", result.companyName());
        verify(jobMapper).selectDetailById(jobId);
        verify(redisTemplate).execute(any(RedisScript.class),
                eq(List.of("job:detail:version", detailKey(jobId))), eq("0"),
                eq(objectMapper.writeValueAsString(dbValue)), eq("600"));
    }

    @Test
    void getDetail_whenRedisFails_shouldPropagate() {
        Long jobId = 105L;
        when(redisTemplate.hasKey(nullMarkerKey(jobId)))
                .thenThrow(new RedisConnectionFailureException("down"));

        assertThrows(RedisConnectionFailureException.class, () -> jobService.getDetail(jobId));

        verify(jobMapper, never()).selectDetailById(any());
    }

    @Test
    void getDetail_whenCacheJsonInvalid_shouldPropagate() {
        Long jobId = 106L;
        when(redisTemplate.hasKey(nullMarkerKey(jobId))).thenReturn(false);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(detailKey(jobId))).thenReturn("{");

        assertThrows(IllegalStateException.class, () -> jobService.getDetail(jobId));

        verify(jobMapper, never()).selectDetailById(any());
    }

    /**
     * 验证复用已有公司创建岗位时，链接缺省和显式提供的场景均保留业务字段。
     *
     * @param link 请求链接，null 表示未提供
     * @param expectedLink 响应链接，未提供时应为空字符串
     */
    @ParameterizedTest
    @CsvSource(value = {"NULL,''", "https://example.com/jobs/1,https://example.com/jobs/1"}, nullValues = "NULL")
    void 创建岗位_复用公司并初始化集合_按请求保存链接(String link, String expectedLink) {
        JobRequest dto = new JobRequest(null, "Java", "ZDMJ", null, null, null, null, "desc", "上海", 10000,
                20000, 2, link, null);

        Company company = new Company();
        company.setId(88L);
        company.setName("ZDMJ");
        doReturn(company).when(companyMapper).selectOne(any());
        doAnswer(call -> {
            Job job = call.getArgument(0);
            job.setId(1L);
            return 1;
        }).when(jobMapper).insert(any(Job.class));

        JobResponse created = jobService.create(actor, dto);

        assertEquals(88L, created.companyId());
        assertEquals("desc", created.description());
        assertNotNull(created.keywords());
        assertEquals(expectedLink, created.link());
        assertEquals(actor.userId(), created.userId());
        ArgumentCaptor<Job> jobCaptor = ArgumentCaptor.forClass(Job.class);
        verify(jobMapper).insert(jobCaptor.capture());
        assertEquals(actor.userId(), jobCaptor.getValue().getUserId());
    }

    @Test
    void delete_whenSuccess_shouldDeleteCacheAndNullMarker() {
        Long jobId = 501L;
        Job existing = new Job();
        existing.setId(jobId);
        existing.setUserId(actor.userId());
        doReturn(existing).when(jobMapper).selectById(jobId);
        doReturn(1).when(jobMapper).delete(any());

        jobService.delete(actor, jobId);

        verify(jobMapper).delete(any());
        verify(redisTemplate).execute(any(RedisScript.class),
                eq(List.of("job:detail:version", detailKey(jobId), nullMarkerKey(jobId))));
    }

    @Test
    void create_save_whenCompanyNotExists_shouldInsertCompany() {
        JobRequest dto = new JobRequest(null, "Backend", "NEW", null, null, null, null, "desc", "上海", 10000,
                20000, 2, null, null);

        doReturn(null).when(companyMapper).selectOne(any());
        doAnswer(invocation -> {
            Company c = invocation.getArgument(0);
            c.setId(900L);
            return 1;
        }).when(companyMapper).insertIfAbsent(any(Company.class));
        doAnswer(call -> {
            Job job = call.getArgument(0);
            job.setId(1L);
            return 1;
        }).when(jobMapper).insert(any(Job.class));

        JobResponse created = jobService.create(actor, dto);

        assertEquals(900L, created.companyId());
        verify(companyMapper).insertIfAbsent(any(Company.class));
        verify(jobMapper).insert(any(Job.class));
    }

    @Test
    void create_fail_whenCompanyInsertThrows_shouldPropagateFail() {
        JobRequest dto = new JobRequest(null, "Backend", "BAD", null, null, null, null, "desc", "上海", 10000,
                20000, 2, null, null);

        doReturn(null).when(companyMapper).selectOne(any());
        doAnswer(invocation -> {
            throw new RuntimeException("insert fail");
        }).when(companyMapper).insertIfAbsent(any(Company.class));

        RuntimeException ex = assertThrows(RuntimeException.class, () -> jobService.create(actor, dto));

        assertEquals("insert fail", ex.getMessage());
        verify(companyMapper).insertIfAbsent(any(Company.class));
        verify(jobMapper, never()).insert(any(Job.class));
    }

    @Test
    void create_同名公司并发冲突_复用已提交公司() {
        JobRequest dto = new JobRequest(null, "Backend", "NEW", null, null, null, null, "desc", "上海", 10000,
                20000, 2, null, null);
        Company existing = new Company();
        existing.setId(88L);
        doReturn(null, existing).when(companyMapper).selectOne(any());
        doReturn(0).when(companyMapper).insertIfAbsent(any(Company.class));
        doAnswer(call -> {
            ((Job) call.getArgument(0)).setId(1L);
            return 1;
        }).when(jobMapper).insert(any(Job.class));

        assertEquals(88L, jobService.create(actor, dto).companyId());
        verify(companyMapper).insertIfAbsent(any(Company.class));
    }

    @Test
    void create_同名冲突后公司不存在_立即终止() {
        JobRequest dto = new JobRequest(null, "Backend", "NEW", null, null, null, null, "desc", "上海", 10000,
                20000, 2, null, null);
        doReturn(null).when(companyMapper).selectOne(any());
        doReturn(0).when(companyMapper).insertIfAbsent(any(Company.class));

        assertThrows(IllegalStateException.class, () -> jobService.create(actor, dto));
        verify(jobMapper, never()).insert(any(Job.class));
    }

    @Test
    void update_notFound_shouldThrow10001AndSkipUpdate() {
        JobRequest dto = new JobRequest(405L, "旧岗位", "ZDMJ", null, null, null, null, "desc", "上海", 10000,
                20000, 2, null, null);

        doReturn(null).when(jobMapper).selectById(405L);

        BusinessException ex = assertThrows(BusinessException.class, () -> jobService.update(actor, dto));

        assertEquals(ErrorCode.JOB_NOT_FOUND.getCode(), ex.getCode());
        verify(jobMapper, never()).update(any(Job.class), any());
        verify(redisTemplate, never()).delete(anyString());
    }

    @Test
    void delete_notFound_shouldThrow10001AndSkipCacheEvict() {
        Long jobId = 502L;
        doReturn(null).when(jobMapper).selectById(jobId);

        BusinessException ex = assertThrows(BusinessException.class, () -> jobService.delete(actor, jobId));

        assertEquals(ErrorCode.JOB_NOT_FOUND.getCode(), ex.getCode());
        verify(jobMapper, never()).delete(any());
        verify(redisTemplate, never()).delete(detailKey(jobId));
        verify(redisTemplate, never()).delete(nullMarkerKey(jobId));
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, 99L})
    void update_系统岗位或他人岗位_拒绝且不写入(long ownerId) {
        JobRequest dto = new JobRequest(405L, "新岗位", "ZDMJ", null, null, null, null, "描述", "上海", 10000,
                20000, 2, null, null);
        Job existing = new Job();
        existing.setId(405L);
        existing.setUserId(ownerId);
        doReturn(existing).when(jobMapper).selectById(405L);

        BusinessException ex = assertThrows(BusinessException.class, () -> jobService.update(actor, dto));

        assertEquals(ErrorCode.NO_PERMISSION.getCode(), ex.getCode());
        verify(jobMapper, never()).update(any(Job.class), any());
        verify(companyMapper, never()).selectOne(any());
        verify(redisTemplate, never()).execute(any(RedisScript.class), any(List.class));
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, 99L})
    void delete_系统岗位或他人岗位_拒绝且不删除(long ownerId) {
        Long jobId = 503L;
        Job existing = new Job();
        existing.setId(jobId);
        existing.setUserId(ownerId);
        doReturn(existing).when(jobMapper).selectById(jobId);

        BusinessException ex = assertThrows(BusinessException.class, () -> jobService.delete(actor, jobId));

        assertEquals(ErrorCode.NO_PERMISSION.getCode(), ex.getCode());
        verify(jobMapper, never()).delete(any());
        verify(redisTemplate, never()).execute(any(RedisScript.class), any(List.class));
    }

    @Test
    void update_ownJob_shouldKeepOwnerAndUpdate() {
        JobRequest dto = new JobRequest(405L, "新岗位", "ZDMJ", null, null, null, null, "新描述", "上海", 10000,
                20000, 2, null, null);
        Job existing = new Job();
        existing.setId(405L);
        existing.setUserId(actor.userId());
        existing.setJobName("旧岗位");
        Company company = new Company();
        company.setId(88L);
        company.setName("ZDMJ");
        doReturn(existing).when(jobMapper).selectById(405L);
        doReturn(company).when(companyMapper).selectOne(any());
        doReturn(1).when(jobMapper).update(any(Job.class), any());

        JobResponse updated = jobService.update(actor, dto);

        assertEquals(actor.userId(), updated.userId());
        assertEquals("新岗位", updated.jobName());
        verify(jobMapper).update(eq(existing), any());
        assertEquals(actor.userId(), existing.getUserId());
    }

    @Test
    void create_字段约束不满足_按创建校验组拒绝且不访问数据库() {
        JobRequest dto = new JobRequest(null, " ", "ZDMJ", null, null, null, null, "", "上海", 10000, 20000, 7,
                null, null);

        BusinessException ex = assertThrows(BusinessException.class, () -> jobService.create(actor, dto));

        assertEquals(ErrorCode.VALIDATION_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("岗位名称不能为空"));
        assertTrue(ex.getMessage().contains("岗位描述不能为空"));
        assertTrue(ex.getMessage().contains("薪资类型最大值为3"));
        verify(companyMapper, never()).selectOne(any());
        verify(jobMapper, never()).insert(any(Job.class));
        verify(redisTemplate, never()).execute(any(RedisScript.class), any(List.class));
    }

    @Test
    void update_缺少岗位编号_按更新校验组拒绝且不查询岗位() {
        JobRequest dto = new JobRequest(null, "新岗位", "ZDMJ", null, null, null, null, "描述", "上海", 10000,
                20000, 2, null, null);

        BusinessException ex = assertThrows(BusinessException.class, () -> jobService.update(actor, dto));

        assertEquals(ErrorCode.VALIDATION_ERROR.getCode(), ex.getCode());
        assertTrue(ex.getMessage().contains("岗位ID不能为空"));
        verify(jobMapper, never()).selectById(any());
        verify(jobMapper, never()).update(any(Job.class), any());
    }

    @Test
    void getMyPage_shouldFilterByCurrentUserAndNormalizeQuery() {
        JobPageQueryDTO query = new JobPageQueryDTO();
        query.setJobName("  Java  ");
        Page<JobListItemResponse> mpPage = new Page<>(1, 20);
        mpPage.setRecords(List.of());
        mpPage.setTotal(0);
        doReturn(mpPage).when(jobMapper).selectJobPage(any(Page.class), any(JobPageQueryDTO.class),
                eq(actor.userId()));

        jobService.getMyPage(actor, query);

        ArgumentCaptor<JobPageQueryDTO> queryCaptor = ArgumentCaptor.forClass(JobPageQueryDTO.class);
        verify(jobMapper).selectJobPage(any(Page.class), queryCaptor.capture(), eq(actor.userId()));
        assertEquals("Java", queryCaptor.getValue().getJobName());
    }

    @Test
    void getDetail_getPage_shouldNormalizeQueryAndClampLimit() {
        JobPageQueryDTO query = new JobPageQueryDTO();
        query.setPage(0);
        query.setLimit(1000);
        query.setCompanyName("  ACME  ");
        query.setJobName("  Java工程师 ");
        query.setCompanySizes(List.of());
        query.setIndustries(List.of());
        query.setFundingTypes(List.of());
        JobListItemResponse row = new JobListItemResponse(null, null, "Java工程师", null, null, null, null, null, null, null,
                null, null, null, null, null, null);

        Page<JobListItemResponse> mpPage = new Page<>(1, 100);
        mpPage.setRecords(List.of(row));
        mpPage.setTotal(1);
        doReturn(mpPage).when(jobMapper).selectJobPage(any(Page.class), any(JobPageQueryDTO.class), any());

        PageDTO<JobListItemResponse> page = jobService.getPage(query);

        assertEquals(1, page.getPage());
        assertEquals(100, page.getLimit());
        assertEquals(1L, page.getTotal());
        assertEquals("Java工程师", page.getList().get(0).jobName());
        verify(jobMapper).selectJobPage(any(Page.class), any(JobPageQueryDTO.class), any());
    }

    @Test
    void getDetail_getPage_whenQueryNull_shouldUseDefaultPageAndLimit() {
        JobListItemResponse row = new JobListItemResponse(null, null, "默认分页岗位", null, null, null, null, null, null, null,
                null, null, null, null, null, null);

        Page<JobListItemResponse> mpPage = new Page<>(1, 20);
        mpPage.setRecords(List.of(row));
        mpPage.setTotal(0);
        doReturn(mpPage).when(jobMapper).selectJobPage(any(Page.class), any(JobPageQueryDTO.class), any());

        PageDTO<JobListItemResponse> page = jobService.getPage(null);

        assertEquals(1, page.getPage());
        assertEquals(20, page.getLimit());
        assertEquals(0L, page.getTotal());
        assertEquals("默认分页岗位", page.getList().get(0).jobName());
        verify(jobMapper).selectJobPage(any(Page.class), any(JobPageQueryDTO.class), any());
    }

    @Test
    void getDetail_getPage_profile_shouldTrimAndNullifyEmptyFilters() {
        JobPageQueryDTO query = new JobPageQueryDTO();
        query.setPage(2);
        query.setLimit(10);
        query.setCompanyName("  ACME  ");
        query.setJobName("  Java  ");
        query.setCompanySizes(List.of());
        query.setIndustries(List.of());
        query.setFundingTypes(List.of());
        Page<JobListItemResponse> mpPage = new Page<>(2, 10);
        mpPage.setRecords(List.of());
        mpPage.setTotal(0);
        doReturn(mpPage).when(jobMapper).selectJobPage(any(Page.class), any(JobPageQueryDTO.class), any());

        jobService.getPage(query);

        ArgumentCaptor<JobPageQueryDTO> captor = ArgumentCaptor.forClass(JobPageQueryDTO.class);
        ArgumentCaptor<Page> pageCaptor = ArgumentCaptor.forClass(Page.class);
        verify(jobMapper).selectJobPage(pageCaptor.capture(), captor.capture(), isNull());
        assertEquals(2, pageCaptor.getValue().getCurrent());
        assertEquals(10, pageCaptor.getValue().getSize());
        JobPageQueryDTO normalized = captor.getValue();
        assertEquals("ACME", normalized.getCompanyName());
        assertEquals("Java", normalized.getJobName());
        assertNull(normalized.getCompanySizes());
        assertNull(normalized.getIndustries());
        assertNull(normalized.getFundingTypes());
    }

    @Test
    void getPage_whenSalaryTypeWithoutEmployment_shouldSetResolvedSalaryType() {
        JobPageQueryDTO query = new JobPageQueryDTO();
        query.setSalaryType(3);
        query.setFilterSalaryMin(200000);
        query.setFilterSalaryMax(500000);
        Page<JobListItemResponse> mpPage = new Page<>(1, 20);
        mpPage.setRecords(List.of());
        mpPage.setTotal(0);
        doReturn(mpPage).when(jobMapper).selectJobPage(any(Page.class), any(JobPageQueryDTO.class), any());

        jobService.getPage(query);

        ArgumentCaptor<JobPageQueryDTO> captor = ArgumentCaptor.forClass(JobPageQueryDTO.class);
        verify(jobMapper).selectJobPage(any(Page.class), captor.capture(), isNull());
        JobPageQueryDTO normalized = captor.getValue();
        assertNull(normalized.getEmployment());
        assertEquals(3, normalized.getResolvedSalaryType());
        assertEquals(200000, normalized.getFilterSalaryMin());
        assertEquals(500000, normalized.getFilterSalaryMax());
    }

    @Test
    void getPage_whenEmploymentSet_shouldClearResolvedSalaryTypeAndKeepSalaryRange() {
        JobPageQueryDTO query = new JobPageQueryDTO();
        query.setEmployment(JobEmploymentEnum.FULL_TIME);
        query.setSalaryType(2);
        query.setFilterSalaryMin(15000);
        query.setFilterSalaryMax(30000);
        Page<JobListItemResponse> mpPage = new Page<>(1, 20);
        mpPage.setRecords(List.of());
        mpPage.setTotal(0);
        doReturn(mpPage).when(jobMapper).selectJobPage(any(Page.class), any(JobPageQueryDTO.class), any());

        jobService.getPage(query);

        ArgumentCaptor<JobPageQueryDTO> captor = ArgumentCaptor.forClass(JobPageQueryDTO.class);
        verify(jobMapper).selectJobPage(any(Page.class), captor.capture(), isNull());
        JobPageQueryDTO normalized = captor.getValue();
        assertEquals(JobEmploymentEnum.FULL_TIME, normalized.getEmployment());
        assertNull(normalized.getResolvedSalaryType());
        assertEquals(Boolean.TRUE, normalized.getFullTimeEmployment());
        assertEquals(15000, normalized.getFilterSalaryMin());
        assertEquals(30000, normalized.getFilterSalaryMax());
    }

    @Test
    void getPage_whenInternEmployment_shouldSetResolvedSalaryTypeOne() {
        JobPageQueryDTO query = new JobPageQueryDTO();
        query.setEmployment(JobEmploymentEnum.INTERN);
        Page<JobListItemResponse> mpPage = new Page<>(1, 20);
        mpPage.setRecords(List.of());
        mpPage.setTotal(0);
        doReturn(mpPage).when(jobMapper).selectJobPage(any(Page.class), any(JobPageQueryDTO.class), any());

        jobService.getPage(query);

        ArgumentCaptor<JobPageQueryDTO> captor = ArgumentCaptor.forClass(JobPageQueryDTO.class);
        verify(jobMapper).selectJobPage(any(Page.class), captor.capture(), isNull());
        JobPageQueryDTO normalized = captor.getValue();
        assertEquals(JobEmploymentEnum.INTERN, normalized.getEmployment());
        assertEquals(1, normalized.getResolvedSalaryType());
        assertNull(normalized.getFullTimeEmployment());
    }

    @Test
    void getPage_whenSalaryRangeWithoutType_shouldStripSalaryFilters() {
        JobPageQueryDTO query = new JobPageQueryDTO();
        query.setFilterSalaryMin(10000);
        query.setFilterSalaryMax(20000);
        Page<JobListItemResponse> mpPage = new Page<>(1, 20);
        mpPage.setRecords(List.of());
        mpPage.setTotal(0);
        doReturn(mpPage).when(jobMapper).selectJobPage(any(Page.class), any(JobPageQueryDTO.class), any());

        jobService.getPage(query);

        ArgumentCaptor<JobPageQueryDTO> captor = ArgumentCaptor.forClass(JobPageQueryDTO.class);
        verify(jobMapper).selectJobPage(any(Page.class), captor.capture(), isNull());
        JobPageQueryDTO normalized = captor.getValue();
        assertNull(normalized.getEmployment());
        assertNull(normalized.getResolvedSalaryType());
        assertNull(normalized.getFilterSalaryMin());
        assertNull(normalized.getFilterSalaryMax());
    }

    @Test
    void getPage_whenFilterSalaryMinGreaterThanMax_shouldThrow() {
        JobPageQueryDTO query = new JobPageQueryDTO();
        query.setEmployment(JobEmploymentEnum.FULL_TIME);
        query.setFilterSalaryMin(20000);
        query.setFilterSalaryMax(10000);

        BusinessException ex = assertThrows(BusinessException.class, () -> jobService.getPage(query));
        assertEquals(ErrorCode.VALIDATION_ERROR.getCode(), ex.getCode());
        assertEquals("最低薪资不能大于最高薪资", ex.getMessage());
        verify(jobMapper, never()).selectJobPage(any(Page.class), any(JobPageQueryDTO.class), any());
    }

    private static String detailKey(Long jobId) {
        return "job:detail:" + jobId;
    }

    private static String nullMarkerKey(Long jobId) {
        return "null:value:job:detail:" + jobId;
    }

    private static void initMybatisPlusLambdaCache() {
        if (tableInfoInitialized) {
            return;
        }
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Company.class);
        TableInfoHelper.initTableInfo(assistant, Job.class);
        tableInfoInitialized = true;
    }
}

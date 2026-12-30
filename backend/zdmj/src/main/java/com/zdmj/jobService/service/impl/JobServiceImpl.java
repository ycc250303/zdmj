package com.zdmj.jobService.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.model.CreateGroup;
import com.zdmj.common.model.PageDTO;
import com.zdmj.common.model.PageParameters;
import com.zdmj.common.model.PageRequests;
import com.zdmj.common.model.UpdateGroup;
import com.zdmj.jobService.dto.JobListItemResponse;
import com.zdmj.jobService.service.JobService;
import com.zdmj.jobService.dto.JobPageQueryDTO;
import com.zdmj.jobService.dto.JobRequest;
import com.zdmj.jobService.dto.JobResponse;
import com.zdmj.jobService.entity.Company;
import com.zdmj.jobService.entity.Job;
import com.zdmj.jobService.enums.JobEmploymentEnum;
import com.zdmj.jobService.mapper.CompanyMapper;
import com.zdmj.jobService.mapper.JobMapper;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/** 实现岗位查询、创建和归属校验，并维护岗位详情缓存。 */
@Service
@RequiredArgsConstructor
public class JobServiceImpl implements JobService {

    /** 详情缓存键前缀，完整键为 {@code job:detail:{id}}。 */
    private static final String DETAIL_KEY_PREFIX = "job:detail:";

    /** 空值标记前缀。与详情键拼接后为 {@code null:value:job:detail:{id}}。 */
    private static final String NULL_VALUE_KEY_PREFIX = "null:value:";

    /** 详情缓存有效期，单位秒。 */
    private static final long DETAIL_TTL_SECONDS = 10L * 60;

    /** 岗位不存在时的空值标记有效期，单位秒。 */
    private static final long NULL_TTL_SECONDS = 60L;

    /** 岗位详情缓存的失效版本；不设置过期时间，避免旧查询误认为版本未变化。 */
    private static final String CACHE_VERSION_KEY = "job:detail:version";

    /** 只有数据库读取期间没有发生岗位缓存失效，才允许回填详情或空值标记。 */
    private static final RedisScript<Long> CACHE_IF_UNCHANGED = loadScript("lua/cache_job_if_unchanged.lua");

    /** 原子推进版本并清除两类缓存，阻止失效之前启动的查询回填旧内容。 */
    private static final RedisScript<Long> INVALIDATE_CACHE = loadScript("lua/invalidate_job_cache.lua");

    private final JobMapper jobMapper;
    private final CompanyMapper companyMapper;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final Validator validator;

    private static RedisScript<Long> loadScript(String path) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(path));
        script.setResultType(Long.class);
        return script;
    }

    /**
     * 获取岗位分析输入
     * 
     * @param id 岗位ID
     * @return 岗位分析输入
     */
    @Override
    public JobListItemResponse findAnalysisInput(Long id) {
        return jobMapper.selectDetailById(id);
    }

    /**
     * 锁定岗位分析输入
     * 
     * @param id 岗位ID
     * @return 岗位分析输入
     */
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public JobListItemResponse lockAnalysisInput(Long id) {
        return jobMapper.selectAnalysisInputForShare(id);
    }

    /**
     * 获取岗位详情
     * 
     * @param id 岗位ID
     * @return 岗位详情
     */
    @Override
    @Transactional(propagation = Propagation.NEVER)
    public JobListItemResponse getDetail(Long id) {
        // 1. 检查岗位是否存在
        String detailKey = DETAIL_KEY_PREFIX + id;
        String nullMarkerKey = NULL_VALUE_KEY_PREFIX + detailKey;
        if (Boolean.TRUE.equals(redisTemplate.hasKey(nullMarkerKey))) {
            throw new BusinessException(ErrorCode.JOB_NOT_FOUND);
        }
        String cachedJson = redisTemplate.opsForValue().get(detailKey);
        if (cachedJson != null) {
            try {
                return objectMapper.readValue(cachedJson, JobListItemResponse.class);
            } catch (JacksonException exception) {
                throw new IllegalStateException("岗位详情缓存无法解析: " + detailKey, exception);
            }
        }
        // 2. 获取岗位详情
        String version = Objects.requireNonNullElse(redisTemplate.opsForValue().get(CACHE_VERSION_KEY), "0");
        JobListItemResponse dto = jobMapper.selectDetailById(id);
        if (dto == null) {
            cacheIfUnchanged(version, nullMarkerKey, "1", NULL_TTL_SECONDS);
            throw new BusinessException(ErrorCode.JOB_NOT_FOUND);
        }
        try {
            cacheIfUnchanged(version, detailKey, objectMapper.writeValueAsString(dto), DETAIL_TTL_SECONDS);
        } catch (JacksonException exception) {
            throw new IllegalStateException("岗位详情无法写入缓存: " + detailKey, exception);
        }
        return dto;
    }

    /**
     * 获取岗位列表
     * 
     * @param query 查询条件
     * @return 岗位列表
     */
    @Override
    public PageDTO<JobListItemResponse> getPage(JobPageQueryDTO query) {
        return selectPage(null, query);
    }

    /**
     * 分页查询当前用户创建的岗位
     *
     * @param actor 已认证操作者
     * @param query 查询条件
     * @return 当前用户创建的岗位分页结果
     */
    @Override
    public PageDTO<JobListItemResponse> getMyPage(CurrentActor actor, JobPageQueryDTO query) {
        return selectPage(actor.userId(), query);
    }

    /**
     * 归一化岗位查询条件，并按可选的创建者范围读取分页岗位。
     *
     * @param userId 创建者编号；为 null 时查询全部岗位
     * @param query 查询条件
     * @return 岗位分页结果
     */
    private PageDTO<JobListItemResponse> selectPage(Long userId, JobPageQueryDTO query) {
        // 1. 读取查询条件
        JobPageQueryDTO q = query != null ? query : new JobPageQueryDTO();
        PageParameters paging = PageRequests.normalize(q.getPage(), q.getLimit());

        q.setCompanySizes(emptyToNull(q.getCompanySizes()));
        q.setFundingTypes(emptyToNull(q.getFundingTypes()));
        q.setIndustries(emptyToNull(q.getIndustries()));
        q.setCompanyName(StringUtils.hasText(q.getCompanyName()) ? q.getCompanyName().trim() : null);
        q.setJobName(StringUtils.hasText(q.getJobName()) ? q.getJobName().trim() : null);
        resolveSalaryQuery(q);

        return PageDTO.from(jobMapper.selectJobPage(PageRequests.toPage(paging), q, userId));
    }

    /**
     * 解析薪资查询条件，设置薪资范围和用工类型
     * 
     * @param q 查询条件
     */
    private static void resolveSalaryQuery(JobPageQueryDTO q) {
        q.setFullTimeEmployment(null);
        if (q.getEmployment() != null) {
            if (q.getEmployment() == JobEmploymentEnum.INTERN) {
                q.setResolvedSalaryType(1);
            } else {
                q.setResolvedSalaryType(null);
                q.setFullTimeEmployment(true);
            }
        } else if (q.getSalaryType() != null) {
            int type = q.getSalaryType();
            if (type < 1 || type > 3) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "salaryType 必须为 1、2 或 3");
            }
            q.setResolvedSalaryType(type);
        } else {
            q.setResolvedSalaryType(null);
        }
        if (q.getEmployment() == null && q.getResolvedSalaryType() == null
                && !Boolean.TRUE.equals(q.getFullTimeEmployment())) {
            q.setFilterSalaryMin(null);
            q.setFilterSalaryMax(null);
        } else {
            Integer min = q.getFilterSalaryMin();
            Integer max = q.getFilterSalaryMax();
            if (min != null && max != null && min > max) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "最低薪资不能大于最高薪资");
            }
        }
    }

    private static <T> List<T> emptyToNull(List<T> list) {
        return list == null || list.isEmpty() ? null : list;
    }

    /**
     * 创建当前用户的岗位
     *
     * @param actor 已认证操作者，岗位归属取该用户编号
     * @param dto 岗位请求
     * @return 岗位响应
     * @throws BusinessException 创建参数违反约束时返回 1001
     */
    @Override
    @Transactional(propagation = Propagation.NEVER)
    public JobResponse create(CurrentActor actor, JobRequest dto) {
        validate(dto, CreateGroup.class);
        JobResponse response = Objects.requireNonNull(transactionTemplate.execute(status -> {
            Company company = resolveCompanyByName(dto);
            Job job = new Job();
            job.setUserId(actor.userId());
            fillJobFromDto(job, dto, company);
            if (jobMapper.insert(job) != 1 || job.getId() == null) {
                throw new IllegalStateException("新增岗位必须写入一条记录并回填编号");
            }
            return convertToResponse(job);
        }));
        deleteDetailCache(response.id());
        return response;
    }

    /**
     * 更新当前用户创建的岗位
     *
     * @param actor 已认证操作者
     * @param dto 岗位请求
     * @return 岗位响应
     * @throws BusinessException 更新参数违反约束时返回 1001
     */
    @Override
    @Transactional(propagation = Propagation.NEVER)
    public JobResponse update(CurrentActor actor, JobRequest dto) {
        validate(dto, UpdateGroup.class);
        JobResponse response = Objects.requireNonNull(transactionTemplate.execute(status -> {
            Job existing = requireOwnedJob(actor, dto.id());
            Company company = resolveCompanyByName(dto);
            fillJobFromDto(existing, dto, company);
            int rows = jobMapper.update(existing, new LambdaUpdateWrapper<Job>()
                    .eq(Job::getId, dto.id())
                    .eq(Job::getUserId, actor.userId()));
            if (rows == 0) {
                throw new BusinessException(ErrorCode.JOB_NOT_FOUND);
            }
            if (rows != 1) {
                throw new IllegalStateException("更新岗位必须影响一条记录");
            }
            return convertToResponse(existing);
        }));
        deleteDetailCache(dto.id());
        return response;
    }

    /**
     * 删除当前用户创建的岗位
     *
     * @param actor 已认证操作者
     * @param id 岗位编号
     */
    @Override
    @Transactional(propagation = Propagation.NEVER)
    public void delete(CurrentActor actor, Long id) {
        transactionTemplate.executeWithoutResult(status -> {
            requireOwnedJob(actor, id);
            int rows = jobMapper.delete(new LambdaQueryWrapper<Job>()
                    .eq(Job::getId, id)
                    .eq(Job::getUserId, actor.userId()));
            if (rows == 0) {
                throw new BusinessException(ErrorCode.JOB_NOT_FOUND);
            }
            if (rows != 1) {
                throw new IllegalStateException("删除岗位必须影响一条记录");
            }
        });
        deleteDetailCache(id);
    }

    /**
     * 按指定校验分组校验岗位请求，任意约束不满足时立即拒绝。
     *
     * @param request 待校验的岗位请求
     * @param group 创建或更新校验分组
     * @throws BusinessException 请求违反对应分组的字段约束
     */
    private void validate(JobRequest request, Class<?> group) {
        Set<ConstraintViolation<JobRequest>> violations = validator.validate(request, group);
        if (!violations.isEmpty()) {
            String detail = violations.stream()
                    .sorted(Comparator.comparing(violation -> violation.getPropertyPath().toString()))
                    .map(violation -> violation.getPropertyPath() + ": " + violation.getMessage())
                    .collect(Collectors.joining("; "));
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, detail);
        }
    }

    /**
     * 查询岗位并确认当前用户是创建者；系统岗位和其他用户的岗位立即拒绝。
     *
     * @param actor 已认证操作者
     * @param id 岗位编号
     * @return 当前用户创建的岗位
     * @throws BusinessException 岗位不存在时返回 10001，非创建者返回 1003
     */
    private Job requireOwnedJob(CurrentActor actor, Long id) {
        Job job = jobMapper.selectById(id);
        if (job == null) {
            throw new BusinessException(ErrorCode.JOB_NOT_FOUND);
        }
        if (!actor.userId().equals(job.getUserId())) {
            throw new BusinessException(ErrorCode.NO_PERMISSION);
        }
        return job;
    }

    private void fillJobFromDto(Job job, JobRequest dto, Company company) {
        patchJobFromDto(dto, job);
        job.setCompanyId(company.getId());
        job.setCompanyName(company.getName());
        if (job.getKeywords() == null) {
            job.setKeywords(new ArrayList<>());
        }
        if (job.getLink() == null) {
            job.setLink("");
        }
    }

    /**
     * 按名称复用公司；未命中时原子插入，并发冲突后读取已提交的同名公司。
     *
     * @param dto 岗位请求，其中公司名称作为唯一键
     * @return 已有或新建的公司，不覆盖已有公司资料
     * @throws IllegalStateException 插入结果异常或无法读取冲突公司时抛出
     */
    private Company resolveCompanyByName(JobRequest dto) {
        // 1. 按唯一名称查找已有公司
        Company company = companyMapper.selectOne(
                new LambdaQueryWrapper<Company>().eq(Company::getName, dto.companyName()));
        if (company != null) {
            return company;
        }
        // 2. 原子插入新公司，同名冲突时保留已有记录
        Company created = new Company();
        created.setName(dto.companyName());
        created.setSize(Objects.requireNonNullElse(dto.companySize(), 1));
        created.setType(dto.companyFundingType());
        created.setIndustries(dto.companyIndustries() == null ? new ArrayList<>() : dto.companyIndustries());
        created.setIntroduction(dto.companyIntroduction());
        int inserted = companyMapper.insertIfAbsent(created);
        if (inserted == 1 && created.getId() != null) {
            return created;
        }
        if (inserted != 0) {
            throw new IllegalStateException("新增公司必须写入一条记录并回填编号，或命中同名冲突");
        }
        // 3. READ COMMITTED 下以新语句读取并发事务已提交的公司
        Company existing = companyMapper.selectOne(
                new LambdaQueryWrapper<Company>().eq(Company::getName, dto.companyName()));
        if (existing == null) {
            throw new IllegalStateException("同名冲突后必须能够读取已有公司");
        }
        return existing;
    }

    private void patchJobFromDto(JobRequest dto, Job job) {
        if (dto.jobName() != null) {
            job.setJobName(dto.jobName());
        }
        if (dto.description() != null) {
            job.setDescription(dto.description());
        }
        if (dto.location() != null) {
            job.setLocation(dto.location());
        }
        if (dto.salaryMin() != null) {
            job.setSalaryMin(dto.salaryMin());
        }
        if (dto.salaryMax() != null) {
            job.setSalaryMax(dto.salaryMax());
        }
        if (dto.salaryType() != null) {
            job.setSalaryType(dto.salaryType());
        }
        if (dto.link() != null) {
            job.setLink(dto.link());
        }
        if (dto.keywords() != null) {
            job.setKeywords(dto.keywords());
        }
    }

    /**
     * 删除岗位详情缓存
     * 
     * @param id 岗位ID
     */
    private void deleteDetailCache(Long id) {
        String detailKey = DETAIL_KEY_PREFIX + id;
        try {
            Long result = redisTemplate.execute(INVALIDATE_CACHE,
                    List.of(CACHE_VERSION_KEY, detailKey, NULL_VALUE_KEY_PREFIX + detailKey));
            if (!Long.valueOf(1).equals(result)) {
                throw new IllegalStateException("岗位缓存失效脚本返回异常结果: " + id);
            }
        } catch (DataAccessException exception) {
            throw new BusinessException(ErrorCode.JOB_CACHE_INVALIDATION_FAILED, exception);
        }
    }

    /**
     * 按读取前的版本回填缓存；版本变化时保留本次数据库读取结果，仅放弃缓存回填。
     *
     * @param version    数据库读取前的缓存失效版本
     * @param key        详情或空值标记的缓存键
     * @param value      缓存内容
     * @param ttlSeconds 缓存有效秒数
     */
    private void cacheIfUnchanged(String version, String key, String value, long ttlSeconds) {
        Long result = redisTemplate.execute(CACHE_IF_UNCHANGED, List.of(CACHE_VERSION_KEY, key),
                version, value, Long.toString(ttlSeconds));
        if (!Long.valueOf(0).equals(result) && !Long.valueOf(1).equals(result)) {
            throw new IllegalStateException("岗位缓存回填脚本返回异常结果: " + key);
        }
    }

    /**
     * 将岗位实体转换为创建或更新响应，包含创建者归属。
     *
     * @param job 已保存的岗位
     * @return 岗位响应
     */
    private JobResponse convertToResponse(Job job) {
        return new JobResponse(job.getId(), job.getUserId(), job.getJobName(), job.getCompanyId(), job.getCompanyName(),
                job.getDescription(), job.getLocation(), job.getSalaryMin(), job.getSalaryMax(),
                job.getSalaryType(), job.getKeywords(), job.getLink());
    }
}

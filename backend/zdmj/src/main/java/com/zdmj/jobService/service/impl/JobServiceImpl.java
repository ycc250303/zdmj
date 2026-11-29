package com.zdmj.jobService.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.model.PageDTO;
import com.zdmj.common.model.PageParameters;
import com.zdmj.common.model.PageRequests;
import com.zdmj.jobService.api.JobListItemResponse;
import com.zdmj.jobService.api.JobReader;
import com.zdmj.jobService.dto.JobPageQueryDTO;
import com.zdmj.jobService.dto.JobRequest;
import com.zdmj.jobService.dto.JobResponse;
import com.zdmj.jobService.entity.Company;
import com.zdmj.jobService.entity.Job;
import com.zdmj.jobService.enums.JobEmploymentEnum;
import com.zdmj.jobService.mapper.CompanyMapper;
import com.zdmj.jobService.mapper.JobMapper;
import com.zdmj.jobService.service.JobService;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class JobServiceImpl implements JobService, JobReader {

    /** 详情缓存键前缀，完整键为 {@code job:detail:v2:{id}}。 */
    private static final String DETAIL_KEY_PREFIX = "job:detail:v2:";

    /** 空值标记前缀。与详情键拼接后为 {@code null:value:job:detail:v2:{id}}。 */
    private static final String NULL_VALUE_KEY_PREFIX = "null:value:";

    /** 详情缓存有效期，单位秒。 */
    private static final long DETAIL_TTL_SECONDS = 10L * 60;

    /** 岗位不存在时的空值标记有效期，单位秒。 */
    private static final long NULL_TTL_SECONDS = 60L;

    private final JobMapper jobMapper;
    private final CompanyMapper companyMapper;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    /**
     * 查询岗位详情。
     * 先读取空值标记，命中则抛出岗位不存在；再读取详情缓存，命中则反序列化后返回。
     * 缓存未命中时查询数据库。数据库没有记录时写入 60 秒空值标记并抛出岗位不存在。
     * 查到记录时写入 10 分钟详情缓存并返回。Redis 读写失败或缓存无法解析时异常向上抛出。
     *
     * @param id 岗位编号
     * @return 岗位详情
     */
    @Override
    public JobListItemResponse findAnalysisInput(Long id) {
        return jobMapper.selectDetailById(id);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public JobListItemResponse lockAnalysisInput(Long id) {
        return jobMapper.selectAnalysisInputForShare(id);
    }

    @Override
    public JobListItemResponse getDetail(Long id) {
        String detailKey = DETAIL_KEY_PREFIX + id;
        String nullMarkerKey = NULL_VALUE_KEY_PREFIX + detailKey;
        if (Boolean.TRUE.equals(redisTemplate.hasKey(nullMarkerKey))) {
            throw new BusinessException(ErrorCode.JOB_NOT_FOUND);
        }
        String cachedJson = redisTemplate.opsForValue().get(detailKey);
        if (cachedJson != null) {
            try {
                return objectMapper.readValue(cachedJson, JobListItemResponse.class);
            } catch (JsonProcessingException exception) {
                throw new IllegalStateException("岗位详情缓存无法解析: " + detailKey, exception);
            }
        }
        JobListItemResponse dto = jobMapper.selectDetailById(id);
        if (dto == null) {
            redisTemplate.opsForValue().set(nullMarkerKey, "1", NULL_TTL_SECONDS, TimeUnit.SECONDS);
            throw new BusinessException(ErrorCode.JOB_NOT_FOUND);
        }
        try {
            redisTemplate.opsForValue().set(
                    detailKey,
                    objectMapper.writeValueAsString(dto),
                    DETAIL_TTL_SECONDS,
                    TimeUnit.SECONDS);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("岗位详情无法写入缓存: " + detailKey, exception);
        }
        return dto;
    }

    @Override
    public PageDTO<JobListItemResponse> getPage(JobPageQueryDTO query) {
        JobPageQueryDTO q = query != null ? query : new JobPageQueryDTO();
        PageParameters paging = PageRequests.normalize(q.getPage(), q.getLimit());

        q.setCompanySizes(emptyToNull(q.getCompanySizes()));
        q.setFundingTypes(emptyToNull(q.getFundingTypes()));
        q.setIndustries(emptyToNull(q.getIndustries()));
        q.setCompanyName(StringUtils.hasText(q.getCompanyName()) ? q.getCompanyName().trim() : null);
        q.setJobName(StringUtils.hasText(q.getJobName()) ? q.getJobName().trim() : null);
        resolveSalaryQuery(q);

        return PageDTO.from(jobMapper.selectJobPage(PageRequests.toPage(paging), q));
    }

    /**
     * 用工类型与 salaryType 互斥；薪资区间仅在已明确薪资单位时生效。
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
        if (q.getEmployment() == null && q.getResolvedSalaryType() == null && !Boolean.TRUE.equals(q.getFullTimeEmployment())) {
            q.setFilterSalaryMin(null);
            q.setFilterSalaryMax(null);
        } else {
            validateSalaryFilterRange(q);
        }
    }

    private static void validateSalaryFilterRange(JobPageQueryDTO q) {
        Integer min = q.getFilterSalaryMin();
        Integer max = q.getFilterSalaryMax();
        if (min != null && max != null && min > max) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "最低薪资不能大于最高薪资");
        }
    }

    private static <T> List<T> emptyToNull(List<T> list) {
        if (list == null || list.isEmpty()) {
            return null;
        }
        return list;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public JobResponse create(JobRequest dto) {
        Company company = resolveCompanyByName(dto);
        Job job = new Job();
        fillJobFromDto(job, dto, company);
        jobMapper.insert(job);
        return convertToResponse(job);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public JobResponse update(JobRequest dto) {
        Job existing = jobMapper.selectById(dto.id());
        if (existing == null) {
            throw new BusinessException(ErrorCode.JOB_NOT_FOUND);
        }
        Company company = resolveCompanyByName(dto);
        fillJobFromDto(existing, dto, company);
        jobMapper.updateById(existing);
        deleteDetailCache(dto.id());
        return convertToResponse(existing);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void delete(Long id) {
        if (jobMapper.deleteById(id) == 0) {
            throw new BusinessException(ErrorCode.JOB_NOT_FOUND);
        }
        deleteDetailCache(id);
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
     * 按公司名精确匹配，若不存在则自动创建
     */
    private Company resolveCompanyByName(JobRequest dto) {
        Company company = companyMapper.selectOne(
                new LambdaQueryWrapper<Company>().eq(Company::getName, dto.companyName()));
        if (company != null) {
            return company;
        }
        Company created = new Company();
        created.setName(dto.companyName());
        created.setSize(Objects.requireNonNullElse(dto.companySize(), 1));
        created.setType(dto.companyFundingType());
        created.setIndustries(dto.companyIndustries() == null ? new ArrayList<>() : dto.companyIndustries());
        created.setIntroduction(dto.companyIntroduction());
        companyMapper.insert(created);
        return created;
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

    private void deleteDetailCache(Long id) {
        String detailKey = DETAIL_KEY_PREFIX + id;
        redisTemplate.delete(detailKey);
        redisTemplate.delete(NULL_VALUE_KEY_PREFIX + detailKey);
    }

    private JobResponse convertToResponse(Job job) {
        return new JobResponse(job.getId(), job.getJobName(), job.getCompanyId(), job.getCompanyName(),
                job.getDescription(), job.getLocation(), job.getSalaryMin(), job.getSalaryMax(),
                job.getSalaryType(), job.getKeywords(), job.getLink());
    }
}

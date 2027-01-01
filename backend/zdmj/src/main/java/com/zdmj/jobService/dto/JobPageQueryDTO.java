package com.zdmj.jobService.dto;

import com.zdmj.jobService.enums.JobEmploymentEnum;
import java.util.List;
import lombok.Data;

/** 全部岗位与我的岗位共用的筛选条件，使用可写属性供 Spring MVC 绑定查询参数。 */
@Data
public class JobPageQueryDTO {

    /** 页码，缺省或小于 1 时取 1。 */
    private Integer page;

    /** 每页条数，默认 20，最多 100。 */
    private Integer limit;

    /** 公司规模码值，对应 companies.size，多选时重复传递 companySizes。 */
    private List<Integer> companySizes;

    /** 融资阶段码值，对应 companies.type，多选时重复传递 fundingTypes。 */
    private List<Integer> fundingTypes;

    /** 行业名称，对应 companies.industries，多选时匹配任一行业。 */
    private List<String> industries;

    /** 公司名称关键词，对应岗位公司名称与 companies.name。 */
    private String companyName;

    /** 用工类型，INTERN 匹配日薪，FULL_TIME 匹配月薪和年薪。 */
    private JobEmploymentEnum employment;

    /** 薪资类型，对应 jobs.salary_type，1 日薪、2 月薪、3 年薪，指定用工类型时忽略。 */
    private Integer salaryType;

    /** 薪资下限，单位为元，指定用工类型或薪资类型时生效。 */
    private Integer filterSalaryMin;

    /** 薪资上限，单位为元，指定用工类型或薪资类型时生效。 */
    private Integer filterSalaryMax;

    /** 岗位名称关键词，对应 jobs.job_name。 */
    private String jobName;
}

package com.zdmj.jobService.service;

import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.model.PageDTO;
import com.zdmj.jobService.api.JobListItemResponse;
import com.zdmj.jobService.dto.JobPageQueryDTO;
import com.zdmj.jobService.dto.JobRequest;
import com.zdmj.jobService.dto.JobResponse;

/** 管理共享岗位，并为匹配和报告提供岗位分析输入及事务内锁定读取。 */
public interface JobService {

    /**
     * 从数据库读取岗位分析输入，不使用详情缓存。
     * @param id 岗位编号
     * @return 岗位及公司信息，不存在时返回 null
     */
    JobListItemResponse findAnalysisInput(Long id);

    /**
     * 在调用方事务中共享锁定岗位及公司，锁保持至事务结束。
     * @param id 岗位编号
     * @return 岗位及公司信息，不存在时返回 null
     */
    JobListItemResponse lockAnalysisInput(Long id);

    /**
     * 读取岗位详情，命中缓存直接返回；未命中时读取数据库并按缓存失效版本回填。
     *
     * @param id 岗位编号
     * @return 岗位及公司详情
     * @throws BusinessException 岗位已删除或不存在时返回 10001
     */
    JobListItemResponse getDetail(Long id);

    PageDTO<JobListItemResponse> getPage(JobPageQueryDTO query);

    /**
     * 创建共享岗位，必要时创建公司；数据库提交后清除该编号的详情及空值缓存。
     *
     * @param request 岗位导入内容
     * @return 已保存的岗位
     * @throws BusinessException 提交后缓存失效失败时返回 10002，数据库保留已提交内容
     */
    JobResponse create(JobRequest request);

    /**
     * 更新共享岗位，采用数据库写入顺序覆盖；提交后清除详情及空值缓存。
     *
     * @param request 包含岗位编号的更新内容
     * @return 本次写入的岗位
     * @throws BusinessException 岗位不存在时返回 10001；提交后缓存失效失败时返回 10002
     */
    JobResponse update(JobRequest request);

    /**
     * 删除岗位并在提交后清除缓存，保留用户的历史匹配和职业报告。
     *
     * @param id 岗位编号
     * @throws BusinessException 岗位不存在时返回 10001；提交后缓存失效失败时返回 10002
     */
    void delete(Long id);
}

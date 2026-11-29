package com.zdmj.jobService.api;

/** 提供共享岗位详情，隐藏岗位维护与缓存实现。 */
public interface JobReader {
    /**
     * 读取岗位详情，沿用岗位详情缓存与缺失语义。
     * @param id 岗位编号
     * @return 包含公司信息的不可变岗位详情
     * @throws com.zdmj.common.exception.BusinessException 岗位不存在
     */
    JobListItemResponse getDetail(Long id);

    /** 直接读取数据库中的分析输入，绕过缓存；不存在时返回 null。 */
    JobListItemResponse findAnalysisInput(Long id);

    /** 在调用方事务中共享锁定岗位及公司，读取分析输入；不存在时返回 null，锁保持到事务结束。 */
    JobListItemResponse lockAnalysisInput(Long id);
}

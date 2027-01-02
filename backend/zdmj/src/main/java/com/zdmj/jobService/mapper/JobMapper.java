package com.zdmj.jobService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.zdmj.jobService.dto.JobListItemResponse;
import com.zdmj.jobService.dto.JobPageQueryDTO;
import com.zdmj.jobService.entity.Job;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface JobMapper extends BaseMapper<Job> {

    /** 
     * 查询岗位详情
     * @param id 岗位ID
     * @return 岗位详情
     */
    JobListItemResponse selectDetailById(@Param("id") Long id);

    /** 共享锁定岗位与公司，保护分析输入直到当前事务结束。 */
    JobListItemResponse selectAnalysisInputForShare(@Param("id") Long id);

    /**
     * 分页查询岗位列表，传入用户编号时只查询该用户创建的岗位（分页由 MyBatis-Plus 插件处理，勿在 SQL 中手写 LIMIT）。
     *
     * @param page 分页参数
     * @param q 筛选条件
     * @param userId 创建者编号；为 null 时不限制创建者
     * @return 岗位分页结果
     */
    IPage<JobListItemResponse> selectJobPage(IPage<JobListItemResponse> page, @Param("q") JobPageQueryDTO q,
            @Param("userId") Long userId);
}

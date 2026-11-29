package com.zdmj.matchService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.zdmj.matchService.dto.JobStudentMatchListItemResponse;
import com.zdmj.matchService.entity.JobStudentMatch;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface JobStudentMatchMapper extends BaseMapper<JobStudentMatch> {

    /** 首次创建，唯一业务键冲突时返回零，成功时回填编号。 */
    int insertIfAbsent(@Param("match") JobStudentMatch match);

    /** 按编号、归属和预期版本完整替换；冲突时返回零。 */
    int replaceIfRevision(@Param("match") JobStudentMatch match, @Param("expectedRevision") long expectedRevision);

    /**
     * 分页查询当前用户的匹配记录（INNER JOIN jobs，岗位已删则不返回）。
     *
     * @param page   分页参数
     * @param userId 用户 ID
     * @return 列表项分页
     */
    IPage<JobStudentMatchListItemResponse> selectMyMatchPage(IPage<JobStudentMatchListItemResponse> page,
                                                        @Param("userId") Long userId);
}

package com.zdmj.resumeService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zdmj.resumeService.dto.ResumeProject;
import com.zdmj.resumeService.entity.ProjectExperience;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 项目经历 Mapper
 */
@Mapper
public interface ProjectExperienceMapper extends BaseMapper<ProjectExperience> {

    /**
     * 根据用户 ID 查询全部项目经历
     */
    List<ProjectExperience> selectByUserId(@Param("userId") Long userId);
    /**
     * 按用户归属完整写入可编辑字段，保留创建时间与内部状态。
     * 可选字段为空时写入 SQL NULL。
     *
     * @param userId 当前用户编号
     * @param dto 完整栏目条目
     * @param updatedAt 本次修改时间
     * @return 实际修改行数
     */
    int replaceOwned(@Param("userId") Long userId,
            @Param("dto") ResumeProject dto,
            @Param("updatedAt") LocalDateTime updatedAt);
}

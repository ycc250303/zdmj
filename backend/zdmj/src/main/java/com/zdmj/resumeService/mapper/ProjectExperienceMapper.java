package com.zdmj.resumeService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zdmj.resumeService.entity.ProjectExperience;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 项目经历 Mapper
 */
@Mapper
public interface ProjectExperienceMapper extends BaseMapper<ProjectExperience> {

    /**
     * 根据用户 ID 查询全部项目经历
     */
    List<ProjectExperience> selectByUserId(@Param("userId") Long userId);
    /** 按用户归属完整写入可编辑字段；可选字段为空时写入 SQL NULL，保留创建时间与内部状态。 */
    int replaceOwned(@Param("userId") Long userId,
            @Param("dto") com.zdmj.resumeService.dto.ProjectExperienceRequest dto,
            @Param("updatedAt") java.time.LocalDateTime updatedAt);
}

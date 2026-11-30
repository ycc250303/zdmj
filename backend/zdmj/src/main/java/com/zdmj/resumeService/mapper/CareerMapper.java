package com.zdmj.resumeService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zdmj.resumeService.dto.CareerRequest;
import com.zdmj.resumeService.entity.Career;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 工作/实习经历 Mapper
 */
@Mapper
public interface CareerMapper extends BaseMapper<Career> {

    /**
     * 根据用户 ID 查询全部工作经历
     */
    List<Career> selectByUserId(@Param("userId") Long userId);
    /** 按用户归属完整写入可编辑字段；可选字段为空时写入 SQL NULL，保留创建时间与内部状态。 */
    int replaceOwned(@Param("userId") Long userId,
            @Param("dto") CareerRequest dto,
            @Param("updatedAt") LocalDateTime updatedAt);
}

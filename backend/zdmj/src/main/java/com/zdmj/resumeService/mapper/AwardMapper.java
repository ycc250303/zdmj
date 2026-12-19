package com.zdmj.resumeService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zdmj.resumeService.dto.ResumeAward;
import com.zdmj.resumeService.entity.Award;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 简历栏目条目的查询与按用户归属完整写入。 */
@Mapper
public interface AwardMapper extends BaseMapper<Award> {

    List<Award> selectByUserId(@Param("userId") Long userId);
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
            @Param("dto") ResumeAward dto,
            @Param("updatedAt") LocalDateTime updatedAt);
}

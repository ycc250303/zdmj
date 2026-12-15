package com.zdmj.resumeService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zdmj.resumeService.dto.ResumeSkill;
import com.zdmj.resumeService.entity.Skill;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 技能Mapper接口
 * 继承 MyBatis-Plus 的 BaseMapper，自动拥有基础的 CRUD 方法
 */
@Mapper
public interface SkillMapper extends BaseMapper<Skill> {

    /**
     * 根据用户ID查询所有技能
     * 自定义方法，使用 MyBatis XML 实现
     *
     * @param userId 用户ID
     * @return 技能列表
     */
    List<Skill> selectByUserId(@Param("userId") Long userId);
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
            @Param("dto") ResumeSkill dto,
            @Param("updatedAt") LocalDateTime updatedAt);
}

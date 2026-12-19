package com.zdmj.modelService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zdmj.modelService.entity.UserLlmConfig;

import org.apache.ibatis.annotations.Mapper;

/**
 * 访问当前用户的模型配置记录，提供按用户编号查询、删除及原子插入或覆盖能力。
 */
@Mapper
public interface UserLlmConfigMapper extends BaseMapper<UserLlmConfig> {
    /**
     * 原子插入或覆盖用户配置，冲突时保留创建时间。
     *
     * @param config 包含用户编号、模型编号、密文与应用时间的完整配置
     * @return 影响行数，成功时必须为 1
     */
    int upsert(UserLlmConfig config);
}

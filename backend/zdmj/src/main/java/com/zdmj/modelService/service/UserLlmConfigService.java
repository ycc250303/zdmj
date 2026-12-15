package com.zdmj.modelService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.modelService.dto.ResolvedModelConfig;
import com.zdmj.modelService.dto.UserLlmConfigRequest;
import com.zdmj.modelService.dto.UserLlmConfigResponse;

import java.util.Optional;

/** 管理用户模型配置，为配置展示和模块内部模型调用提供统一读取契约。 */
public interface UserLlmConfigService {

    /**
     * 查询当前用户的模型设置及可选模型目录。
     *
     * @param actor 当前操作者，配置读取限定为其本人
     * @return 当前配置及可选模型，没有记录时 configured 为 false，密钥仅返回掩码
     */
    UserLlmConfigResponse getMyConfig(CurrentActor actor);

    /**
     * 读取当前用户配置并解密密钥，明文仅供模块内部的本次模型调用使用。
     *
     * @param actor 已由调用入口检查的当前操作者，配置读取限定为其本人
     * @return 已解析的配置；仅配置记录不存在时返回空结果
     * @throws com.zdmj.common.exception.BusinessException 模型非法或密钥不可用时抛出
     */
    Optional<ResolvedModelConfig> findConfig(CurrentActor actor);

    /**
     * 在数据库事务外探测模型与密钥，成功后加密并完整替换当前用户配置。
     * 探测失败时保留原配置；并发写入按数据库执行顺序覆盖。
     * 创建时间保持不变，更新时间来自应用时钟，新调用在事务提交后读取新配置。
     *
     * <p>返回值：无。
     *
     * @param actor 当前操作者
     * @param request 模型编号与供应商密钥
     * @throws com.zdmj.common.exception.BusinessException 未登录、模型非法、探测失败或密钥加密失败
     */
    void saveMyConfig(CurrentActor actor, UserLlmConfigRequest request);

    /**
     * 删除当前用户配置，提交后的新调用按未配置处理。
     *
     * <p>返回值：无。没有配置时重复删除仍然成功。
     *
     * @param actor 当前操作者，删除范围限定为其本人
     */
    void deleteMyConfig(CurrentActor actor);
}

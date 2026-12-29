package com.zdmj.modelService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;

/**
 * 向业务模块提供本人模型配置预检查，配置读取和密钥解析由 AI 模块负责。
 * 检查不发送供应商请求，不向调用方暴露配置或明文密钥。
 */
public interface UserLlmConfigChecker {

    /**
     * 在业务写入或耗时准备前检查本人配置，检查失败时立即终止，无返回值。
     * 通过后不缓存配置，实际模型调用仍读取当时已提交的配置。
     *
     * @param actor 服务端显式传入的当前操作者，检查范围限定为其本人
     * @throws BusinessException 身份缺失、未配置、模型非法或密钥无法解析时抛出
     */
    void requireConfig(CurrentActor actor);
}

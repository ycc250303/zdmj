package com.zdmj.modelService.service;

import com.zdmj.modelService.dto.ModelRequest;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;

import org.springframework.ai.chat.model.ChatModel;

/**
 * 按当前用户配置提供对话模型，并负责文本及结构化调用的请求组织与结果转换。
 */
public interface ModelGateway {

    /**
     * 获取本轮专用的对话模型，供 Agent 自行组织消息和工具调用。
     *
     * @param actor 当前操作者，配置仅从本人账户读取
     * @return 使用当前用户配置、支持流式取消的模型
     * @throws BusinessException 用户未登录或模型配置不可用
     */
    ChatModel getChatModel(CurrentActor actor);

    /**
     * 按用户配置完成一次文本生成。
     *
     * @param actor   当前操作者，缺失时抛出 {@link ErrorCode#USER_NOT_LOGIN}
     * @param request 生成请求
     * @return 模型文本
     * @throws BusinessException 用户未登录，或模型配置不可用
     */
    String generate(CurrentActor actor, ModelRequest request);

    /**
     * 按用户配置完成一次结构化生成。
     *
     * @param actor      当前操作者，缺失时抛出 {@link ErrorCode#USER_NOT_LOGIN}
     * @param request    模型输入
     * @param outputType 非空的结构化结果类型
     * @param <T>        结果类型
     * @return 解析后的对象
     * @throws BusinessException        用户未登录，或模型配置不可用
     * @throws IllegalStateException    模型输出无法解析为目标类型
     * @throws IllegalArgumentException 结构化结果类型为空
     */
    <T> T generateStructured(CurrentActor actor, ModelRequest request, Class<T> outputType);
}

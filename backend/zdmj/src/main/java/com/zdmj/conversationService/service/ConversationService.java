package com.zdmj.conversationService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.model.PageDTO;
import com.zdmj.conversationService.dto.ConversationConfig;
import com.zdmj.conversationService.dto.ConversationResponse;

/**
 * 会话 Service
 */
public interface ConversationService {

    /**
     * 校验会话存在且归属当前用户，无返回值。
     *
     * @param actor 已认证操作者
     * @param id 会话编号
     */
    void requireOwned(CurrentActor actor, Long id);

    /**
     * 创建会话
     *
     * @param actor 已认证操作者，包含用户编号
     * @param config 完整检索范围，必须指定系统知识库开关和个人文档范围
     * @return 新会话
     */
    ConversationResponse create(CurrentActor actor, ConversationConfig config);

    /**
     * 根据ID查询会话（HTTP 出参）
     *
     * @param actor 已认证操作者，包含用户编号
     */
    ConversationResponse getById(CurrentActor actor, Long id);

    /**
     * 分页查询当前用户会话，默认每页20条，上限100条，按更新时间与编号倒序
     *
     * @param actor 已认证操作者，包含用户编号
     */
    PageDTO<ConversationResponse> getByPage(CurrentActor actor, Integer page, Integer limit);

    /**
     * 修改会话标题
     *
     * @param actor 已认证操作者，包含用户编号
     */
    ConversationResponse updateTitle(CurrentActor actor, Long id, String title);

    /**
     * 原子替换完整检索配置，仅在版本匹配且尚未发出首条消息时允许。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param id 会话编号
     * @param config 完整检索范围
     * @param configVersion 最近读取的配置版本
     * @return 本次事务更新后的会话
     */
    ConversationResponse updateConfig(CurrentActor actor, Long id, ConversationConfig config, long configVersion);

    /**
     * 删除会话
     *
     * @param actor 已认证操作者，包含用户编号
     */
    void delete(CurrentActor actor, Long id);
}

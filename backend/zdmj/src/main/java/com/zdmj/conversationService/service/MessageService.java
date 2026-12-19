package com.zdmj.conversationService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.model.PageDTO;
import com.zdmj.conversationService.dto.ChatStreamRequest;
import com.zdmj.conversationService.dto.MessageResponse;

import reactor.core.publisher.Flux;

import org.springframework.http.codec.ServerSentEvent;

/**
 * 消息 Service
 */
public interface MessageService {

    /**
     * 根据会话ID分页查询消息列表（按 sequence 升序）
     *
     * @param actor 已认证操作者，包含用户编号
     */
    PageDTO<MessageResponse> getMessagesByConversationId(CurrentActor actor, Long conversationId, Integer page, Integer limit);

    /**
     * 订阅后准备问答并发送工具进度与回答正文，结束保存后输出流内错误。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param request 会话编号与当前问题
     * @return 工具、正文及错误 SSE 事件，首个事件前的错误继续传播
     */
    Flux<ServerSentEvent<String>> createStream(CurrentActor actor, ChatStreamRequest request);
}

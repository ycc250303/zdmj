package com.zdmj.agentService.service;

import com.zdmj.agentService.dto.ChatStreamRequest;
import com.zdmj.common.context.CurrentActor;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;

/** 负责一轮 Agent 对话的执行、流式反馈和结束处理。 */
public interface AgentChatService {

    /**
     * 订阅后准备问答并发送工具进度与回答正文，结束保存后输出流内错误。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param request 会话编号与当前问题
     * @return 工具、正文及错误 SSE 事件，首个事件前的错误继续传播
     */
    Flux<ServerSentEvent<String>> createStream(CurrentActor actor, ChatStreamRequest request);
}

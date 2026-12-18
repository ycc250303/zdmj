package com.zdmj.agentService.service.impl;

import com.zdmj.agentService.api.AgentRequest;
import com.zdmj.agentService.api.AgentService;
import com.zdmj.agentService.tools.AgentTool;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.knowledgeService.api.KnowledgeRagService;
import com.zdmj.modelService.api.ModelGateway;
import com.zdmj.modelService.api.ModelRequest;
import com.zdmj.modelService.api.PromptName;
import com.zdmj.modelService.api.PromptSpec;

import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 按会话授权范围准备资料，使用统一对话提示词组织一轮 Agent 回答。
 */
@Service
@RequiredArgsConstructor
public class AgentServiceImpl implements AgentService {

    private final KnowledgeRagService knowledgeRagService;
    private final ModelGateway modelGateway;
    private final List<AgentTool<?>> tools;

    /**
     * 订阅后准备本轮输入并流式生成回答，检索失败或取消时不启动回答模型。
     *
     * @param actor   服务端已认证的操作者
     * @param request 本轮问题、会话历史和检索范围
     * @return 按模型输出顺序返回的可取消文本增量流
     */
    @Override
    public Flux<String> streamAnswer(CurrentActor actor, AgentRequest request) {
        return Mono.fromCallable(() -> prepareAnswerRequest(actor, request))
                .subscribeOn(Schedulers.boundedElastic())
                // 1.检索完成后为每次订阅独立绑定操作者和工具额度
                .flatMapMany(input -> modelGateway.stream(actor, input,
                        tools.stream().map(tool -> tool.bind(actor)).toArray(ToolCallback[]::new)));
    }

    /**
     * 根据会话授权范围获取资料，使用统一提示词保留原问题和历史消息。
     *
     * @param actor   已认证操作者
     * @param request 本轮对话输入
     * @return 包含提示词及本轮上下文的模型请求
     */
    private ModelRequest prepareAnswerRequest(CurrentActor actor, AgentRequest request) {
        // 1.个人文档和系统知识库均关闭时跳过检索
        boolean retrieve = request.ragDocumentIds() == null || !request.ragDocumentIds().isEmpty()
                || request.useSystemKnowledge();
        String context = retrieve ? knowledgeRagService.retrieveContext(
                actor,
                request.conversationId(),
                request.message(),
                request.ragDocumentIds(),
                request.useSystemKnowledge())
                : "";

        // 2.统一传入本轮资料，空字符串表示关闭检索或没有可用正文
        return new ModelRequest(request.message(),
                PromptSpec.of(PromptName.SYSTEM.key(), Map.of("context", context)), request.history());
    }
}

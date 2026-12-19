package com.zdmj.agentService.tools;

import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.zdmj.agentService.api.AgentRequest;
import com.zdmj.knowledgeService.api.KnowledgeRagService;
import java.time.Duration;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.util.Assert;
import org.springframework.stereotype.Component;

/** 绑定会话授权范围，直接使用模型提供的检索词查询个人文档和系统知识库。 */
@Component
public final class SearchKnowledgeTool extends AgentTool {

    private final KnowledgeRagService knowledge;

    /**
     * 创建可在不同会话间复用的检索工具，最多调用五次，每次等待十五秒。
     * @param knowledge 知识检索服务
     */
    public SearchKnowledgeTool(KnowledgeRagService knowledge) {
        super(5, Duration.ofSeconds(15));
        this.knowledge = knowledge;
    }

    /**
     * 按本轮个人文档与系统知识库配置判断是否开放检索。
     * @param request 服务端已校验的会话输入
     * @return 至少一个知识范围开启时返回真
     */
    @Override
    public boolean isAvailable(AgentRequest request) {
        return request.useSystemKnowledge() || request.ragDocumentIds() == null || !request.ragDocumentIds().isEmpty();
    }

    /**
     * 在服务端授权的范围内检索资料。
     * @param query 非空且不超过4000个字符的检索词
     * @param context 服务端绑定的操作者上下文
     * @return 检索正文，无可用资料时返回空字符串
     */
    @Tool(name = "search_knowledge", description = "按检索词查询当前会话授权的知识库，获取岗位要求、技能和学习资料。")
    public String searchKnowledge(
            @ToolParam(description = "非空且不超过4000个字符的检索词") String query, ToolContext context) {
        Assert.isTrue(query != null && !query.isBlank() && query.length() <= 4000,
                "检索词不能为空且长度不能超过4000个字符");
        var request = ToolContextHelper.getMetadata(context, "request", AgentRequest.class)
                .orElseThrow(() -> new IllegalStateException("工具上下文缺少有效的会话输入"));
        Assert.isTrue(isAvailable(request), "当前会话未开启知识库");
        return knowledge.retrieveAgentContext(actor(context),
                request.conversationId(), query, request.ragDocumentIds(), request.useSystemKnowledge());
    }
}

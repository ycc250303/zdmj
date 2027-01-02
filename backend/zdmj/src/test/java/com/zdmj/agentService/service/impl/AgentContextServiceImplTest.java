package com.zdmj.agentService.service.impl;

import com.zdmj.agentService.dto.ChatStreamRequest;
import com.zdmj.common.context.AiObservations;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.conversationService.dto.ConversationConfig;
import com.zdmj.conversationService.dto.ConversationTurn;
import com.zdmj.conversationService.dto.MessageHistory;
import com.zdmj.conversationService.enums.MessageRoleEnum;
import com.zdmj.modelService.dto.PromptTemplate;
import com.zdmj.modelService.service.PromptService;
import io.micrometer.observation.Observation;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证历史筛选、上下文顺序和当前问题的追加次数。 */
class AgentContextServiceImplTest {

    @Test
    void 组装模型输入_保留非空回复和未回答的问题_当前问题只追加一次() {
        var prompts = mock(PromptService.class);
        when(prompts.getAgentSystemPrompt()).thenReturn(new PromptTemplate("system", 1, "求职助手", null));
        var contextService = new AgentContextServiceImpl(prompts, List.of(),
                new AiObservations(new ObjectMapper(), false, "test", 1000));
        var history = List.of(new MessageHistory(MessageRoleEnum.USER, "第一问"),
                new MessageHistory(MessageRoleEnum.ASSISTANT, "已收到的正文"),
                new MessageHistory(MessageRoleEnum.USER, "第二问"),
                new MessageHistory(MessageRoleEnum.ASSISTANT, "  "));
        var snapshot = new ConversationTurn(6L, history, new ConversationConfig(true, List.of(8L, 9L)));

        var request = new ChatStreamRequest(42L, "当前问题");
        var actor = new CurrentActor(1L);
        var context = contextService.prepare(actor, request, snapshot, Observation.NOOP);

        assertThat(contextService.historyTurnLimit()).isEqualTo(20);
        assertThat(context.toolContext().getContext()).hasSize(3)
                .containsEntry("actor", actor)
                .containsEntry("conversationId", request.conversationId())
                .containsEntry("config", snapshot.config());
        assertThat(context.systemPrompt()).isEqualTo("求职助手");
        assertThat(context.messages()).extracting(Message::getText)
                .containsExactly("第一问", "已收到的正文", "第二问", "当前问题");
        assertThat(context.messages()).extracting(Message::getMessageType)
                .containsExactly(MessageType.USER, MessageType.ASSISTANT, MessageType.USER, MessageType.USER);
    }

    @Test
    void 历史角色缺失或用户正文空白_准备上下文时立即失败() {
        var prompts = mock(PromptService.class);
        var service = new AgentContextServiceImpl(prompts, List.of(),
                new AiObservations(new ObjectMapper(), false, "test", 1000));
        var actor = new CurrentActor(1L);
        var request = new ChatStreamRequest(42L, "继续");
        var config = new ConversationConfig(false, null);
        var missingRole = new ConversationTurn(4L, List.of(new MessageHistory(null, "任务")), config);
        var blank = new ConversationTurn(4L, List.of(new MessageHistory(MessageRoleEnum.USER, " ")), config);

        assertThatThrownBy(() -> service.prepare(actor, request, missingRole, Observation.NOOP))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> service.prepare(actor, request, blank, Observation.NOOP))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("历史消息内容不能为空白");
        org.mockito.Mockito.verifyNoInteractions(prompts);
    }
}

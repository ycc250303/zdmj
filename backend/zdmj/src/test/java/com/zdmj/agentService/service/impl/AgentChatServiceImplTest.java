package com.zdmj.agentService.service.impl;

import com.zdmj.agentService.dto.ChatStreamRequest;
import com.zdmj.agentService.service.AgentService;
import com.zdmj.common.context.AiObservations;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.conversationService.dto.ConversationConfig;
import com.zdmj.conversationService.dto.ConversationTurn;
import com.zdmj.conversationService.enums.MessageGenerationStatusEnum;
import com.zdmj.conversationService.service.ConversationService;
import com.zdmj.conversationService.service.MessageService;
import com.zdmj.modelService.service.PromptService;
import com.zdmj.modelService.service.UserLlmConfigChecker;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import java.util.List;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

/** 验证对话开始前的检查顺序和已提交消息的失败处理。 */
@ExtendWith(MockitoExtension.class)
class AgentChatServiceImplTest {

    private final CurrentActor actor = new CurrentActor(1L);
    @Mock private ConversationService conversationService;
    @Mock private MessageService messages;
    @Mock private AgentService agentService;
    @Mock private UserLlmConfigChecker configChecker;
    private AgentChatServiceImpl agentChatService;

    @BeforeEach
    void setUp() {
        var mapper = new ObjectMapper();
        var observations = new AiObservations(mapper, false, "test", 1000);
        var contextService = new AgentContextServiceImpl(Mockito.mock(PromptService.class), List.of(), observations);
        agentChatService = new AgentChatServiceImpl(conversationService, messages, contextService, agentService,
                ObservationRegistry.NOOP, observations, configChecker, mapper);
    }

    @Test
    void createStream_missingModelConfig_shouldRejectBeforeWritingMessagesOrRetrieving() {
        var failure = new BusinessException(ErrorCode.USER_LLM_NOT_CONFIGURED);
        doThrow(failure).when(configChecker).requireConfig(actor);

        Assertions.assertThat(assertThrows(BusinessException.class, () -> agentChatService
                .createStream(actor, new ChatStreamRequest(510L, "问题"))
                .collectList().block(Duration.ofSeconds(5)))).isSameAs(failure);

        var order = Mockito.inOrder(conversationService, configChecker);
        order.verify(conversationService).requireOwned(actor, 510L);
        order.verify(configChecker).requireConfig(actor);
        Mockito.verifyNoInteractions(messages, agentService);
    }

    @Test
    void createStream_withoutSubscription_shouldNotReadWriteOrStartAnswer() {
        agentChatService.createStream(actor, new ChatStreamRequest(500L, "问题"));
        Mockito.verifyNoInteractions(conversationService, configChecker, messages, agentService);
    }

    @Test
    void 消息提交后Agent执行失败_保存失败状态并传播原始异常() {
        var request = new ChatStreamRequest(12L, "问题");
        var snapshot = new ConversationTurn(2L, List.of(), new ConversationConfig(false, null));
        var failure = new IllegalArgumentException("历史正文非法");
        doReturn(snapshot).when(messages).beginGeneration(actor, 12L, "问题", 20);
        doReturn(Flux.error(failure)).when(agentService).streamAnswer(actor, request, snapshot);
        doReturn(true).when(messages).finishGeneration(actor, 12L, 2L, "", MessageGenerationStatusEnum.FAILED, List.of());

        Assertions.assertThatThrownBy(() -> agentChatService.createStream(actor, request)
                .blockLast(Duration.ofSeconds(5))).isSameAs(failure);

        var order = Mockito.inOrder(messages, agentService);
        order.verify(messages).beginGeneration(actor, 12L, "问题", 20);
        order.verify(agentService).streamAnswer(actor, request, snapshot);
        order.verify(messages).finishGeneration(actor, 12L, 2L, "", MessageGenerationStatusEnum.FAILED, List.of());
    }
}

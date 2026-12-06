package com.zdmj.aiService.service.impl;

import com.zdmj.common.context.AiObservations;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.prompt.ChatOptions;
import com.zdmj.aiService.api.ModelHistoryMessage;
import com.zdmj.aiService.api.ModelMessageRole;
import com.zdmj.aiService.api.ModelRequest;
import com.zdmj.aiService.dto.ResolvedModelConfig;
import com.zdmj.aiService.enums.ModelCode;
import com.zdmj.aiService.support.ModelClientFactory;
import com.zdmj.aiService.service.UserLlmConfigService;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.prompt.PromptLoader;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 用户未保存模型配置时，对话与结构化调用立即返回 2010，不构建供应商客户端。
 */
@ExtendWith(MockitoExtension.class)
class ModelGatewayImplTest {

    @Mock
    private PromptLoader promptLoader;
    @Mock
    private UserLlmConfigService configurationReader;
    @Mock
    private ModelClientFactory clients;

    @Test
    void requireConfig_missingUser_shouldRejectBeforeReadingConfiguration() {
        var failure = assertThrows(BusinessException.class, () -> gateway().requireConfig(null));
        assertEquals(ErrorCode.USER_NOT_LOGIN, failure.getErrorCode());
        verifyNoInteractions(configurationReader, clients, promptLoader);
    }

    @Test
    void requireConfig_absentConfiguration_shouldRejectWithoutBuildingClient() {
        when(configurationReader.findConfig(any())).thenReturn(Optional.empty());
        var failure = assertThrows(BusinessException.class, () -> gateway().requireConfig(new CurrentActor(1L)));
        assertEquals(ErrorCode.USER_LLM_NOT_CONFIGURED, failure.getErrorCode());
        verifyNoInteractions(clients, promptLoader);
    }

    @Test
    void requireConfig_successThenConfigurationRemoved_shouldRecheckOnActualCall() {
        var actor = new CurrentActor(1L);
        when(configurationReader.findConfig(actor)).thenReturn(
                Optional.of(new ResolvedModelConfig(ModelCode.DEEPSEEK_FLASH, "test-key")), Optional.empty());
        var gateway = gateway();
        gateway.requireConfig(actor);
        verifyNoInteractions(clients, promptLoader);
        assertEquals(ErrorCode.USER_LLM_NOT_CONFIGURED, assertThrows(BusinessException.class,
                () -> gateway.generate(actor, new ModelRequest("hi", null, null))).getErrorCode());
        verify(configurationReader, Mockito.times(2)).findConfig(actor);
        verifyNoInteractions(clients, promptLoader);
    }

    @ParameterizedTest
    @EnumSource(value = ErrorCode.class,
            names = {"USER_LLM_CONFIG_INVALID", "USER_LLM_API_KEY_DECRYPT_FAILED"})
    void requireConfig_invalidConfiguration_shouldPreserveOriginalFailure(ErrorCode code) {
        var actor = new CurrentActor(1L);
        var failure = new BusinessException(code);
        when(configurationReader.findConfig(actor)).thenThrow(failure);
        Assertions.assertSame(failure, assertThrows(BusinessException.class, () -> gateway().requireConfig(actor)));
        verifyNoInteractions(clients, promptLoader);
    }

    @Test
    void generate_whenUserNotConfigured_shouldThrowAndNotBuildClient() {
        when(configurationReader.findConfig(any())).thenReturn(Optional.empty());
        ModelGatewayImpl gateway = gateway();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> gateway.generate(new CurrentActor(1L), new ModelRequest("hi", null, null)));

        assertEquals(ErrorCode.USER_LLM_NOT_CONFIGURED.getCode(), ex.getCode());
        verify(clients, never()).buildUserModel(any(), any());
    }

    @Test
    void generateStructured_whenUserNotConfigured_shouldThrowAndNotBuildClient() {
        when(configurationReader.findConfig(any())).thenReturn(Optional.empty());
        ModelGatewayImpl gateway = gateway();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> gateway.generateStructured(new CurrentActor(1L),
                        new ModelRequest("resume", "resume-import-parse", null), Sample.class));

        assertEquals(ErrorCode.USER_LLM_NOT_CONFIGURED.getCode(), ex.getCode());
        verify(clients, never()).buildUserModel(any(), any());
    }

    @Test
    void operationParameters_whenMissing_shouldRejectBeforeBuildingClient() {
        ModelGatewayImpl gateway = gateway();
        ModelRequest input = new ModelRequest("hi", null, null);

        assertThrows(IllegalArgumentException.class,
                () -> gateway.generateStructured(new CurrentActor(1L), input, null));
        assertThrows(NullPointerException.class,
                () -> gateway.stream(new CurrentActor(1L), null));

        verifyNoInteractions(configurationReader, clients, promptLoader);
    }

    @Test
    void calls_shouldReadCurrentConfigurationAndUseExplicitHistoryWithoutLeaking() {
        CurrentActor actor = new CurrentActor(1L);
        var first = new ResolvedModelConfig(
                ModelCode.DEEPSEEK_FLASH, "first-key");
        var updated = new ResolvedModelConfig(
                ModelCode.QWEN_PLUS, "updated-key");
        when(configurationReader.findConfig(actor)).thenReturn(Optional.of(first), Optional.of(updated),
                Optional.of(updated), Optional.empty());
        var model = Mockito.mock(ChatModel.class);
        when(model.getOptions()).thenReturn(ChatOptions.builder().build());
        var reply = new ChatResponse(List.of(
                new Generation(
                        new AssistantMessage("reply"))));
        when(model.call(any(Prompt.class))).thenReturn(reply);
        when(model.stream(any(Prompt.class)))
                .thenReturn(Flux.just(reply));
        when(clients.buildUserModel(any(), any())).thenReturn(model);
        var gateway = new ModelGatewayImpl(promptLoader, configurationReader, clients,
                ObservationRegistry.NOOP, new AiObservations(new tools.jackson.databind.ObjectMapper(), false, "test", 20000));

        assertEquals("reply", gateway.stream(actor, new ModelRequest("first", null, null,
                List.of(new ModelHistoryMessage(ModelMessageRole.USER, "previous"),
                        new ModelHistoryMessage(ModelMessageRole.ASSISTANT, "partial")),
                "历史回复生成失败"))
                .collectList().block(Duration.ofSeconds(5)).getFirst());
        assertEquals("reply", gateway.generate(actor, new ModelRequest("plain", null, null)));
        assertEquals("reply", gateway.stream(actor, new ModelRequest("second", null, null))
                .collectList().block(Duration.ofSeconds(5)).getFirst());
        var streams = ArgumentCaptor.forClass(Prompt.class);
        verify(model, Mockito.times(2)).stream(streams.capture());
        assertEquals(List.of("previous", "partial", "first"), streams.getAllValues().getFirst().getInstructions()
                .stream().filter(m -> m.getMessageType() != MessageType.SYSTEM)
                .map(Message::getText).toList());
        Assertions.assertTrue(streams.getAllValues().getFirst().getSystemMessage()
                .getText().contains("历史回复生成失败"));
        assertEquals(List.of("second"), streams.getAllValues().getLast().getInstructions().stream()
                .map(Message::getText).toList());
        var prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompt.capture());
        assertEquals(List.of("plain"), prompt.getValue().getInstructions().stream()
                .map(Message::getText).toList());
        verify(clients).buildUserModel(first.model(), first.apiKey());
        verify(clients, Mockito.times(2)).buildUserModel(updated.model(), updated.apiKey());
        assertEquals(ErrorCode.USER_LLM_NOT_CONFIGURED, assertThrows(BusinessException.class,
                () -> gateway.generate(actor, new ModelRequest("deleted", null, null))).getErrorCode());
    }

    private ModelGatewayImpl gateway() {
        return new ModelGatewayImpl(promptLoader, configurationReader, clients,
                ObservationRegistry.NOOP, new AiObservations(new tools.jackson.databind.ObjectMapper(), false, "test", 20000));
    }

    private static final class Sample {
    }
}

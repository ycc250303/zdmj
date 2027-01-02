package com.zdmj.aiService.service.impl;

import com.zdmj.common.context.AiObservations;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.prompt.ChatOptions;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.modelService.dto.ModelRequest;
import com.zdmj.modelService.dto.PromptSpec;
import com.zdmj.modelService.dto.PromptTemplate;
import com.zdmj.modelService.dto.ResolvedModelConfig;
import com.zdmj.modelService.enums.ModelCode;
import com.zdmj.modelService.service.PromptService;
import com.zdmj.modelService.service.UserLlmConfigService;
import com.zdmj.modelService.service.impl.ModelGatewayImpl;
import com.zdmj.modelService.support.ModelClientFactory;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 验证模型网关与 Agent 的配置读取、业务消息传递及缺失配置时的立即失败行为。
 */
@ExtendWith(MockitoExtension.class)
class ModelGatewayImplTest {

    @Mock
    private PromptService promptService;
    @Mock
    private UserLlmConfigService configurationReader;
    @Mock
    private ModelClientFactory clients;

    /** 验证Agent 获取模型时拒绝缺失身份。 */
    @Test
    void Agent模型入口_身份缺失_立即失败() {
        BusinessException exception = assertThrows(BusinessException.class,
                () -> gateway().getChatModel(null));

        assertEquals(ErrorCode.USER_NOT_LOGIN, exception.getErrorCode());
        verifyNoInteractions(configurationReader, clients, promptService);
    }

    /** 验证独立同步入口保留身份检查，缺失身份时不执行模型请求。 */
    @Test
    void 同步入口_身份缺失_立即抛出未登录异常() {
        ModelGatewayImpl gateway = gateway();
        ModelRequest request = new ModelRequest("问题", new PromptSpec("knowledgebase-query-rewrite"));

        assertEquals(ErrorCode.USER_NOT_LOGIN, assertThrows(BusinessException.class,
                () -> gateway.generate(null, request)).getErrorCode());
        assertEquals(ErrorCode.USER_NOT_LOGIN, assertThrows(BusinessException.class,
                () -> gateway.generateStructured(null, request, String.class)).getErrorCode());
        verifyNoInteractions(configurationReader, clients, promptService);
    }

    /** 验证缺失配置时 Agent 执行立即失败，不创建供应商客户端。 */
    @Test
    void Agent入口_未配置模型_立即失败且不创建客户端() {
        CurrentActor actor = new CurrentActor(1L);
        when(configurationReader.findConfig(actor)).thenReturn(Optional.empty());

        BusinessException exception = assertThrows(BusinessException.class,
                () -> gateway().getChatModel(actor));

        assertEquals(ErrorCode.USER_LLM_NOT_CONFIGURED, exception.getErrorCode());
        verify(clients, never()).buildUserModel(any(), any());
    }

    @Test
    void generate_whenUserNotConfigured_shouldThrowAndNotBuildClient() {
        when(configurationReader.findConfig(any())).thenReturn(Optional.empty());
        ModelGatewayImpl gateway = gateway();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> gateway.generate(new CurrentActor(1L), new ModelRequest("hi", new PromptSpec("knowledgebase-query-rewrite"))));

        assertEquals(ErrorCode.USER_LLM_NOT_CONFIGURED.getCode(), ex.getCode());
        verify(clients, never()).buildUserModel(any(), any());
    }

    @Test
    void generateStructured_whenUserNotConfigured_shouldThrowAndNotBuildClient() {
        when(configurationReader.findConfig(any())).thenReturn(Optional.empty());
        ModelGatewayImpl gateway = gateway();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> gateway.generateStructured(new CurrentActor(1L),
                        new ModelRequest("resume", new PromptSpec("resume-import-parse")), String.class));

        assertEquals(ErrorCode.USER_LLM_NOT_CONFIGURED.getCode(), ex.getCode());
        verify(clients, never()).buildUserModel(any(), any());
    }

    @Test
    void operationParameters_whenMissing_shouldRejectBeforeBuildingClient() {
        ModelGatewayImpl gateway = gateway();
        ModelRequest input = new ModelRequest("hi", new PromptSpec("knowledgebase-query-rewrite"));

        assertThrows(IllegalArgumentException.class,
                () -> gateway.generateStructured(new CurrentActor(1L), input, null));
        assertThrows(NullPointerException.class,
                () -> gateway.generate(new CurrentActor(1L), null));

        verifyNoInteractions(configurationReader, clients, promptService);
    }

    @Test
    void calls_shouldReadCurrentConfigurationForEachRequest() {
        CurrentActor actor = new CurrentActor(1L);
        var first = new ResolvedModelConfig(
                ModelCode.DEEPSEEK_FLASH, "first-key");
        var updated = new ResolvedModelConfig(
                ModelCode.QWEN_PLUS, "updated-key");
        when(configurationReader.findConfig(actor)).thenReturn(Optional.of(first), Optional.of(updated),
                Optional.of(updated), Optional.empty());
        when(promptService.render(any())).thenReturn(new PromptTemplate("knowledgebase-query-rewrite", 1, "改写指令", "plain"));
        var model = Mockito.mock(ChatModel.class);
        when(model.getOptions()).thenReturn(ChatOptions.builder().build());
        var reply = new ChatResponse(List.of(
                new Generation(
                        new AssistantMessage("reply"))));
        when(model.call(any(Prompt.class))).thenReturn(reply);
        when(clients.buildUserModel(any(), any())).thenReturn(model);
        var gateway = new ModelGatewayImpl(promptService, configurationReader, clients,
                ObservationRegistry.NOOP, new AiObservations(new tools.jackson.databind.ObjectMapper(), false, "test", 20000));

        assertSame(model, gateway.getChatModel(actor));
        assertEquals("reply", gateway.generate(actor, new ModelRequest("plain", new PromptSpec("knowledgebase-query-rewrite"))));
        assertSame(model, gateway.getChatModel(actor));
        var prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompt.capture());
        assertEquals(List.of("改写指令", "plain"), prompt.getValue().getInstructions().stream()
                .map(Message::getText).toList());
        verify(promptService).render(any());
        verify(clients).buildUserModel(first.model(), first.apiKey());
        verify(clients, Mockito.times(2)).buildUserModel(updated.model(), updated.apiKey());
        assertEquals(ErrorCode.USER_LLM_NOT_CONFIGURED, assertThrows(BusinessException.class,
                () -> gateway.generate(actor, new ModelRequest("deleted", new PromptSpec("knowledgebase-query-rewrite")))).getErrorCode());
    }

    private ModelGatewayImpl gateway() {
        return new ModelGatewayImpl(promptService, configurationReader, clients,
                ObservationRegistry.NOOP, new AiObservations(new tools.jackson.databind.ObjectMapper(), false, "test", 20000));
    }
}

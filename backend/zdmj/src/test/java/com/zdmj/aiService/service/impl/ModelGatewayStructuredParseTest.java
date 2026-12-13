package com.zdmj.aiService.service.impl;

import com.zdmj.common.context.AiObservations;
import io.micrometer.observation.ObservationRegistry;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClient.CallResponseSpec;
import org.springframework.ai.chat.client.ChatClient.ChatClientRequestSpec;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.converter.StructuredOutputConverter;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiChatModel.ResponseFormat;

import com.zdmj.common.prompt.PromptLoader;
import com.zdmj.llmService.api.ModelRequest;
import com.zdmj.llmService.service.UserLlmConfigService;
import com.zdmj.llmService.service.impl.ModelGatewayImpl;
import com.zdmj.llmService.support.ModelClientFactory;
import com.zdmj.common.context.CurrentActor;

import lombok.Data;

/**
 * 验证结构化路径走 JSON Mode + {@code entity(converter)}，且文本路径不带 JSON Mode。
 */
@ExtendWith(MockitoExtension.class)
class ModelGatewayStructuredParseTest {

    @Mock
    private PromptLoader promptLoader;
    @Mock
    private ChatClient chatClient;
    @Mock
    private ChatClientRequestSpec spec;
    @Mock
    private CallResponseSpec callSpec;

    private ModelGatewayImpl gateway;

    @BeforeEach
    void setUp() {
        gateway = new FixedClientGateway(promptLoader, chatClient);
        lenient().when(chatClient.prompt()).thenReturn(spec);
        lenient().when(spec.options(any(OpenAiChatOptions.Builder.class))).thenReturn(spec);
        lenient().when(spec.user(anyString())).thenReturn(spec);
        lenient().when(spec.call()).thenReturn(callSpec);
    }

    @Test
    void generateStructured_whenSingleLineJsonFence_shouldParse() {
        stubEntityConvert("```json {\"name\":\"Dee\",\"score\":4} ```");

        SampleOut parsed = gateway.generateStructured(
                new CurrentActor(1L), new ModelRequest("msg", null, null), SampleOut.class);

        assertEquals("Dee", parsed.getName());
        assertEquals(4, parsed.getScore());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t\n"})
    void generateStructured_whenModelTextMissing_shouldFailAtConverter(String modelText) {
        stubEntityConvert(modelText);

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> gateway.generateStructured(
                        new CurrentActor(1L), new ModelRequest("msg", null, null), SampleOut.class));

        assertEquals("模型结构化响应不能为空", exception.getMessage());
    }

    @Test
    void generateStructured_shouldEnableJsonObjectModeAndKeepJsonWordInUserMessage() {
        stubEntityConvert("{\"name\":\"Cara\",\"score\":1}");

        SampleOut parsed = gateway.generateStructured(
                new CurrentActor(1L), new ModelRequest("简历原文", null, null), SampleOut.class);

        assertEquals("Cara", parsed.getName());
        assertEquals(1, parsed.getScore());

        ArgumentCaptor<OpenAiChatOptions.Builder> optionsCaptor = ArgumentCaptor.forClass(OpenAiChatOptions.Builder.class);
        verify(spec).options(optionsCaptor.capture());
        OpenAiChatOptions options = optionsCaptor.getValue().build();
        assertEquals(ResponseFormat.Type.JSON_OBJECT, options.getResponseFormat().getType());

        ArgumentCaptor<String> userCaptor = ArgumentCaptor.forClass(String.class);
        verify(spec).user(userCaptor.capture());
        assertTrue(userCaptor.getValue().contains("简历原文"));
        assertTrue(userCaptor.getValue().toLowerCase().contains("json"));
    }

    @Test
    void generateStructured_whenEntityNull_shouldThrow() {
        when(callSpec.entity(any(StructuredOutputConverter.class))).thenReturn(null);

        assertThrows(IllegalStateException.class,
                () -> gateway.generateStructured(
                        new CurrentActor(1L), new ModelRequest("msg", null, null), SampleOut.class));
    }

    @Test
    void generate_shouldNotSetJsonObjectOptions() {
        when(callSpec.content()).thenReturn("ok");

        String text = gateway.generate(new CurrentActor(1L), new ModelRequest("hi", null, null));

        assertEquals("ok", text);
        verify(spec, never()).options(any());
    }

    @SuppressWarnings("unchecked")
    private void stubEntityConvert(String llmText) {
        when(callSpec.entity(any(StructuredOutputConverter.class))).thenAnswer(invocation -> {
            StructuredOutputConverter<SampleOut> converter = invocation.getArgument(0);
            return converter.convert(llmText);
        });
    }

    private static final class FixedClientGateway extends ModelGatewayImpl {

        private final ChatClient fixedClient;

        private FixedClientGateway(PromptLoader promptLoader, ChatClient fixedClient) {
            super(promptLoader, mock(UserLlmConfigService.class), mock(ModelClientFactory.class),
                    ObservationRegistry.NOOP, new AiObservations(new tools.jackson.databind.ObjectMapper(), false, "test", 20000));
            this.fixedClient = fixedClient;
        }

        @Override
        protected ChatClient userChatClient(CurrentActor actor) {
            return fixedClient;
        }
    }

    @Data
    static class SampleOut {
        private String name;
        private int score;
    }
}

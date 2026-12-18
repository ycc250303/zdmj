package com.zdmj.agentService.service.impl;

import com.zdmj.agentService.api.AgentRequest;
import com.zdmj.agentService.api.AgentService;
import com.zdmj.agentService.tools.ReadResumeTool;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.knowledgeService.api.KnowledgeRagService;
import com.zdmj.modelService.api.ModelGateway;
import com.zdmj.modelService.api.ModelHistoryMessage;
import com.zdmj.modelService.api.ModelMessageRole;
import com.zdmj.modelService.api.ModelRequest;
import com.zdmj.modelService.api.PromptSpec;
import com.zdmj.resumeService.service.ResumeService;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 验证 Agent 按授权范围检索资料、开放本轮工具并保留身份与历史快照。 */
class AgentServiceImplTest {

    private final CurrentActor actor = new CurrentActor(7L);
    private final KnowledgeRagService knowledge = mock(KnowledgeRagService.class);
    private final ModelGateway gateway = mock(ModelGateway.class);
    private final AgentService agent = new AgentServiceImpl(knowledge, gateway, List.of());

    @ParameterizedTest
    @MethodSource("knowledgeScopes")
    void 有资料时按授权范围检索并保留原问题和历史(List<Long> documentIds, boolean useSystemKnowledge) {
        List<ModelHistoryMessage> history = List.of(
                new ModelHistoryMessage(ModelMessageRole.USER, "介绍项目"),
                new ModelHistoryMessage(ModelMessageRole.ASSISTANT, "项目使用了"));
        var inputHistory = new ArrayList<>(history);
        List<Long> inputIds = documentIds == null ? null : new ArrayList<>(documentIds);
        AgentRequest request = new AgentRequest(42L, "继续", inputHistory, inputIds, useSystemKnowledge);
        inputHistory.clear();
        if (inputIds != null) {
            inputIds.add(99L);
        }

        when(knowledge.retrieveContext(actor, 42L, "继续", documentIds, useSystemKnowledge))
                .thenReturn("项目资料");
        ModelRequest expected = new ModelRequest("继续", PromptSpec.of("system", Map.of("context", "项目资料")), history);
        when(gateway.stream(actor, expected)).thenReturn(Flux.just("项目", "说明"));

        Flux<String> answer = agent.streamAnswer(actor, request);
        verifyNoInteractions(knowledge, gateway);
        assertEquals(List.of("项目", "说明"), answer.collectList().block(Duration.ofSeconds(5)));
        verify(knowledge).retrieveContext(same(actor), eq(42L), eq("继续"), eq(documentIds), eq(useSystemKnowledge));
        verify(gateway).stream(same(actor), eq(expected));
    }

    @Test
    void 关闭全部知识来源时跳过检索并直接回答() {
        var request = new AgentRequest(42L, "问题", List.of(), List.of(), false);
        var expected = new ModelRequest("问题", PromptSpec.of("system", Map.of("context", "")));
        when(gateway.stream(actor, expected)).thenReturn(Flux.just("回答"));

        Flux<String> answer = agent.streamAnswer(actor, request);
        verifyNoInteractions(knowledge, gateway);
        assertEquals(List.of("回答"), answer.collectList().block(Duration.ofSeconds(5)));
        verifyNoInteractions(knowledge);
        verify(gateway).stream(same(actor), eq(expected));
    }

    @Test
    void 无可用正文时传入空资料并保留历史() {
        var history = List.of(new ModelHistoryMessage(ModelMessageRole.USER, "上次问题"));
        var request = new AgentRequest(42L, "继续", history, List.of(8L), false);
        when(knowledge.retrieveContext(actor, 42L, "继续", List.of(8L), false)).thenReturn("");
        var expected = new ModelRequest("继续", PromptSpec.of("system", Map.of("context", "")), history);
        when(gateway.stream(actor, expected)).thenReturn(Flux.just("回答"));

        assertEquals(List.of("回答"), agent.streamAnswer(actor, request).collectList().block(Duration.ofSeconds(5)));
        verify(gateway).stream(same(actor), eq(expected));
    }

    @Test
    void 检索失败时保留原始异常且不生成回答() {
        var request = new AgentRequest(42L, "问题", List.of(), List.of(8L), false);
        var failure = new IllegalStateException("检索失败");
        when(knowledge.retrieveContext(actor, 42L, "问题", List.of(8L), false)).thenThrow(failure);

        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> agent.streamAnswer(actor, request).collectList().block(Duration.ofSeconds(5))));
        verifyNoInteractions(gateway);
    }

    @Test
    void 每次订阅开放简历工具并创建独立回调() {
        var resumeService = mock(ResumeService.class);
        var agentWithTools = new AgentServiceImpl(knowledge, gateway, List.of(new ReadResumeTool(resumeService)));
        var request = new AgentRequest(42L, "问题", List.of(), List.of(), false);
        when(gateway.stream(eq(actor), any(ModelRequest.class), any(ToolCallback.class)))
                .thenReturn(Flux.just("回答"));

        Flux<String> answer = agentWithTools.streamAnswer(actor, request);
        verifyNoInteractions(gateway);
        assertEquals(List.of("回答"), answer.collectList().block(Duration.ofSeconds(5)));
        assertEquals(List.of("回答"), answer.collectList().block(Duration.ofSeconds(5)));

        var tools = ArgumentCaptor.forClass(ToolCallback.class);
        verify(gateway, times(2)).stream(eq(actor), any(ModelRequest.class), tools.capture());
        assertNotSame(tools.getAllValues().getFirst(), tools.getAllValues().getLast());
        assertEquals("read_resume", tools.getValue().getToolDefinition().name());
        verifyNoInteractions(knowledge, resumeService);
    }

    private static Stream<Arguments> knowledgeScopes() {
        return Stream.of(
                Arguments.of(null, false),
                Arguments.of(null, true),
                Arguments.of(List.of(), true),
                Arguments.of(List.of(8L, 3L, 8L), false),
                Arguments.of(List.of(8L, 3L, 8L), true));
    }
}

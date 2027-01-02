package com.zdmj.agentService.service.impl;

import com.zdmj.agentService.dto.ChatStreamRequest;
import com.zdmj.conversationService.dto.ConversationTurn;
import com.zdmj.conversationService.dto.ConversationConfig;
import com.zdmj.conversationService.dto.MessageHistory;
import com.zdmj.conversationService.enums.MessageRoleEnum;
import com.zdmj.agentService.dto.AgentEvent;
import com.zdmj.conversationService.enums.ToolCallStatus;
import com.zdmj.agentService.tools.ReadResumeTool;
import com.zdmj.agentService.tools.SearchKnowledgeTool;
import com.zdmj.common.context.AiObservations;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.knowledgeService.service.KnowledgeRagService;
import com.zdmj.modelService.service.ModelGateway;
import com.zdmj.modelService.dto.PromptTemplate;
import com.zdmj.modelService.service.PromptService;
import com.zdmj.resumeService.dto.ResumeContent;
import com.zdmj.resumeService.dto.ResumePersonalInfo;
import com.zdmj.resumeService.service.ResumeService;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import reactor.core.publisher.Sinks;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 使用真实 ReactAgent 和可控模型验证工具选择、消息顺序、身份、终止与取消。 */
class AgentServiceImplTest {

    private final CurrentActor actor = new CurrentActor(7L);
    private final KnowledgeRagService knowledge = mock(KnowledgeRagService.class);
    private final ModelGateway gateway = mock(ModelGateway.class);
    private final ChatModel model = mock(ChatModel.class);
    private final PromptService prompts = mock(PromptService.class);
    private final ResumeService resumes = mock(ResumeService.class);
    private final AiObservations observations = new AiObservations(new ObjectMapper(), false, "test", 1000);
    private final AgentContextServiceImpl contextService = new AgentContextServiceImpl(prompts,
            List.of(new ReadResumeTool(resumes), new SearchKnowledgeTool(knowledge)), observations);
    private final AgentServiceImpl agent = new AgentServiceImpl(gateway, contextService, ObservationRegistry.NOOP,
            observations);
    private final ChatStreamRequest request = new ChatStreamRequest(42L, "匹配岗位");
    private final ConversationTurn snapshot = new ConversationTurn(2L, List.of(),
            new ConversationConfig(false, List.of(8L)));

    @BeforeEach
    void configure() {
        when(model.getOptions()).thenReturn(OpenAiChatOptions.builder().build());
        when(gateway.getChatModel(actor)).thenReturn(model);
        when(prompts.getAgentSystemPrompt()).thenReturn(new PromptTemplate("system", 5, "按需使用工具", null));
    }

    @ParameterizedTest
    @MethodSource("knowledgeScopes")
    void 按需检索并保留授权范围和历史快照(List<Long> ids, boolean system) {
        var history = new ArrayList<>(List.of(new MessageHistory(MessageRoleEnum.USER, "介绍项目"),
                new MessageHistory(MessageRoleEnum.ASSISTANT, "项目使用了")));
        var selected = ids == null ? null : new ArrayList<>(ids);
        var input = new ConversationTurn(4L, history, new ConversationConfig(system, selected));
        history.clear();
        if (selected != null) {
            selected.add(99L);
        }
        when(model.stream(any(Prompt.class))).thenReturn(search("1", "项目"), reply("回答"));
        boolean personal = ids == null || !ids.isEmpty();
        if (personal) {
            when(knowledge.listSearchablePersonalTitles(eq(actor), eq(ids))).thenReturn(List.of("项目复盘"));
        }
        when(knowledge.retrieveAgentContext(actor, 42L, "项目", ids, system)).thenReturn("项目资料");
        var answer = agent.streamAnswer(actor, new ChatStreamRequest(42L, "继续"), input);
        verifyNoInteractions(knowledge, gateway);
        var events = answer.collectList().block(Duration.ofSeconds(5));
        assertThat(events).hasSize(3);
        assertThat(events.getFirst().toolCall().status()).isEqualTo(ToolCallStatus.RUNNING);
        assertThat(events.get(1).toolCall().status()).isEqualTo(ToolCallStatus.SUCCESS);
        assertThat(events.getLast()).isEqualTo(new AgentEvent("回答", null));
        var calls = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).stream(calls.capture());
        var first = calls.getAllValues().getFirst();
        String context = first.getSystemMessage().getText();
        assertThat(context).startsWith("按需使用工具\n\n【本轮知识库范围】");
        assertThat(context.contains("系统知识库覆盖")).isEqualTo(system);
        assertThat(context.contains("个人文档标题")).isEqualTo(personal);
        if (personal) {
            assertThat(context).endsWith("[\"项目复盘\"]");
            verify(knowledge).listSearchablePersonalTitles(eq(actor), eq(ids));
        }
        assertThat(first.getInstructions()).extracting(m -> m.getText())
                .containsExactly(context, "介绍项目", "项目使用了", "继续");
        assertThat(calls.getValue().getSystemMessage().getText()).isEqualTo(context);
        assertThat(result(calls.getValue())).contains("项目资料");
        verify(knowledge).retrieveAgentContext(actor, 42L, "项目", ids, system);
        verifyNoMoreInteractions(knowledge);
    }

    @Test
    void 关闭知识库时仅提供简历并允许直接追问() {
        var input = new ConversationTurn(2L, List.of(), new ConversationConfig(false, List.of()));
        when(model.stream(any(Prompt.class))).thenReturn(reply("目标岗位是什么？"));
        var answer = agent.streamAnswer(actor, new ChatStreamRequest(42L, "帮我规划"), input);
        for (int i = 0; i < 2; i++) {
            assertThat(answer.collectList().block(Duration.ofSeconds(5)))
                    .containsExactly(new AgentEvent("目标岗位是什么？", null));
        }
        verify(gateway, times(2)).getChatModel(actor);
        var calls = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).stream(calls.capture());
        assertThat(calls.getValue().getSystemMessage().getText()).isEqualTo("按需使用工具");
        var options = (OpenAiChatOptions) calls.getValue().getOptions();
        assertThat(options.getToolCallbacks()).extracting(t -> t.getToolDefinition().name()).containsExactly("read_resume");
        verifyNoInteractions(knowledge, resumes);
    }

    @Test
    void 个人目录为空时关闭检索_下一轮重新读取且不污染模板() {
        when(knowledge.listSearchablePersonalTitles(eq(actor), eq(List.of(8L))))
                .thenReturn(List.of(), List.of("更新后的标题"));
        when(model.stream(any(Prompt.class))).thenReturn(reply("回答"));
        for (int i = 0; i < 2; i++) {
            assertThat(agent.streamAnswer(actor, request, snapshot).collectList().block(Duration.ofSeconds(5)))
                    .containsExactly(new AgentEvent("回答", null));
        }
        var calls = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).stream(calls.capture());
        var first = calls.getAllValues().getFirst();
        assertThat(first.getSystemMessage().getText()).contains("没有可检索的文档").doesNotContain("更新后的标题");
        assertThat(((OpenAiChatOptions) first.getOptions()).getToolCallbacks())
                .extracting(t -> t.getToolDefinition().name()).containsExactly("read_resume");
        assertThat(calls.getValue().getSystemMessage().getText())
                .endsWith("[\"更新后的标题\"]").doesNotContain("没有可检索的文档");
        assertThat(prompts.getAgentSystemPrompt().system()).isEqualTo("按需使用工具");
    }

    @Test
    void 目录查询失败时直接传播异常且不发起模型调用() {
        var failure = new IllegalStateException("目录查询失败");
        when(knowledge.listSearchablePersonalTitles(eq(actor), eq(List.of(8L)))).thenThrow(failure);
        assertThatThrownBy(() -> agent.streamAnswer(actor, request, snapshot).blockLast(Duration.ofSeconds(5))).isSameAs(failure);
        verify(model, never()).stream(any(Prompt.class));
    }

    @Test
    void 连续读取简历和两次检索并将每次结果交回模型() {
        when(knowledge.listSearchablePersonalTitles(eq(actor), eq(List.of(8L)))).thenReturn(List.of("岗位资料"));
        when(resumes.getMyResumeContent(actor)).thenReturn(new ResumeContent(List.of(), List.of(), List.of(),
                List.of(), List.of(), new ResumePersonalInfo("张三", "", "", "")));
        when(knowledge.retrieveAgentContext(actor, 42L, "后端", List.of(8L), false)).thenReturn("Java");
        when(knowledge.retrieveAgentContext(actor, 42L, "Java", List.of(8L), false)).thenReturn("岗位要求");
        when(model.stream(any(Prompt.class))).thenReturn(tool("1", "read_resume", "{}"),
                search("2", "后端"), search("3", "Java"), reply("匹配"));
        var events = agent.streamAnswer(actor, request, snapshot).collectList().block(Duration.ofSeconds(5));
        assertThat(events).hasSize(7);
        assertThat(events.getLast()).isEqualTo(new AgentEvent("匹配", null));
        var calls = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(4)).stream(calls.capture());
        verify(knowledge).listSearchablePersonalTitles(eq(actor), eq(List.of(8L)));
        assertThat(calls.getAllValues()).allSatisfy(call ->
                assertThat(call.getSystemMessage().getText()).endsWith("[\"岗位资料\"]"));
        assertThat(result(calls.getAllValues().get(1))).contains("张三");
        assertThat(result(calls.getAllValues().get(2))).contains("Java");
        assertThat(result(calls.getValue())).contains("岗位要求");
        verify(resumes).getMyResumeContent(actor);
    }

    @Test
    void 工具失败后立即终止并保留失败事件() {
        when(knowledge.listSearchablePersonalTitles(eq(actor), eq(List.of(8L)))).thenReturn(List.of("岗位资料"));
        when(model.stream(any(Prompt.class))).thenReturn(search("1", "Java"));
        when(knowledge.retrieveAgentContext(actor, 42L, "Java", List.of(8L), false))
                .thenThrow(new IllegalStateException("检索失败"));
        var events = new ArrayList<AgentEvent>();
        assertThatThrownBy(() -> agent.streamAnswer(actor, request, snapshot).doOnNext(events::add).blockLast(Duration.ofSeconds(5)))
                .hasStackTraceContaining("检索失败");
        assertThat(events).extracting(e -> e.toolCall().status()).containsExactly(ToolCallStatus.RUNNING, ToolCallStatus.FAILED);
        verify(model).stream(any(Prompt.class));
    }

    @ParameterizedTest
    @EnumSource(value = SignalType.class, names = {"ON_COMPLETE", "ON_ERROR", "CANCEL"})
    void 执行结束后保留实际回复与状态并关闭观测(SignalType signal) throws Exception {
        var stopped = new CopyOnWriteArrayList<Observation.Context>();
        var service = observedAgent(stopped);
        var failure = new IllegalStateException("模型失败");
        var cancelled = new CountDownLatch(1);
        var source = switch (signal) {
            case ON_COMPLETE -> reply("部分回复");
            case ON_ERROR -> reply("部分回复").concatWith(Flux.error(failure));
            case CANCEL -> reply("部分回复").concatWith(Flux.never());
            default -> throw new AssertionError("未定义的结束方式");
        };
        when(model.stream(any(Prompt.class))).thenReturn(source.doOnCancel(cancelled::countDown));
        var received = new CountDownLatch(1);
        var error = new AtomicReference<Throwable>();
        var subscription = service.streamAnswer(actor, request, snapshot)
                .subscribe(event -> received.countDown(), error::set);
        try {
            assertThat(received.await(3, TimeUnit.SECONDS)).isTrue();
            if (signal == SignalType.CANCEL) {
                subscription.dispose();
                assertThat(cancelled.await(3, TimeUnit.SECONDS)).isTrue();
            }
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(3))
                    .untilAsserted(() -> assertThat(stopped).hasSize(1));
            var observation = stopped.getFirst();
            assertThat(observation.getHighCardinalityKeyValue("langfuse.observation.output").getValue())
                    .isEqualTo("\"部分回复\"");
            assertThat(observation.getHighCardinalityKeyValue("langfuse.observation.metadata.status").getValue())
                    .isEqualTo(switch (signal) {
                        case ON_COMPLETE -> "COMPLETED";
                        case CANCEL -> "CANCELLED";
                        default -> "FAILED";
                    });
            if (signal == SignalType.ON_ERROR) {
                assertThat(error.get()).isSameAs(failure);
                assertThat(observation.getError()).isSameAs(failure);
            } else {
                assertThat(error.get()).isNull();
                assertThat(observation.getError()).isNull();
            }
        } finally {
            subscription.dispose();
        }
    }

    @Test
    void 模型准备失败时仍关闭本轮观测() {
        var stopped = new CopyOnWriteArrayList<Observation.Context>();
        var service = observedAgent(stopped);
        var failure = new IllegalStateException("模型配置不可用");
        when(gateway.getChatModel(actor)).thenThrow(failure);
        assertThatThrownBy(() -> service.streamAnswer(actor, request, snapshot).blockLast(Duration.ofSeconds(5)))
                .isSameAs(failure);
        org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(stopped).hasSize(1));
        var observation = stopped.getFirst();
        assertThat(observation.getError()).isSameAs(failure);
        assertThat(observation.getHighCardinalityKeyValue("langfuse.observation.metadata.status").getValue())
                .isEqualTo("FAILED");
        assertThat(observation.getHighCardinalityKeyValue("langfuse.observation.output")).isNull();
    }

    @Test
    void 整轮超时应取消模型且仅记录一次超时() throws InterruptedException {
        var stopped = new CopyOnWriteArrayList<Observation.Context>();
        var service = observedAgent(stopped);
        var timer = Sinks.<Long>one();
        var started = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var error = new AtomicReference<Throwable>();
        when(model.stream(any(Prompt.class))).thenReturn(Flux.<ChatResponse>never()
                .doOnSubscribe(s -> started.countDown()).doOnCancel(cancelled::countDown));
        // 1.手动触发整轮截止信号，保留真实的模型订阅和取消过程
        try (var clock = Mockito.mockStatic(Mono.class, Mockito.CALLS_REAL_METHODS)) {
            clock.when(() -> Mono.delay(Duration.ofSeconds(180))).thenReturn(timer.asMono());
            var subscription = service.streamAnswer(actor, request, snapshot).subscribe(event -> { }, error::set);
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(timer.tryEmitValue(0L)).isEqualTo(Sinks.EmitResult.OK);
                assertThat(cancelled.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(error.get()).isInstanceOf(TimeoutException.class);
                assertThat(stopped).hasSize(1);
                var observation = stopped.getFirst();
                assertThat(observation.getError()).isSameAs(error.get());
                assertThat(observation.getHighCardinalityKeyValue("langfuse.observation.metadata.status").getValue())
                        .isEqualTo("TIMEOUT");
            } finally {
                subscription.dispose();
            }
        }
    }

    private AgentServiceImpl observedAgent(List<Observation.Context> stopped) {
        var registry = ObservationRegistry.create();
        ObservationHandler<Observation.Context> handler = mock(ObservationHandler.class);
        when(handler.supportsContext(any())).thenReturn(true);
        doAnswer(invocation -> {
            Observation.Context context = invocation.getArgument(0);
            if ("career-agent".equals(context.getName())) {
                stopped.add(context);
            }
            return null;
        }).when(handler).onStop(any());
        registry.observationConfig().observationHandler(handler);
        var helper = new AiObservations(new ObjectMapper(), true, "test", 1000);
        return new AgentServiceImpl(gateway, new AgentContextServiceImpl(prompts, List.of(), helper), registry, helper);
    }

    private static String result(Prompt prompt) {
        return ((ToolResponseMessage) prompt.getInstructions().getLast()).getResponses().getFirst().responseData();
    }

    private static Flux<ChatResponse> reply(String text) {
        return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(text)))));
    }

    private static Flux<ChatResponse> search(String id, String query) {
        return tool(id, "search_knowledge", "{\"query\":\"" + query + "\"}");
    }

    private static Flux<ChatResponse> tool(String id, String name, String args) {
        var call = new AssistantMessage.ToolCall(id, "function", name, args);
        var message = AssistantMessage.builder().content("").toolCalls(List.of(call)).build();
        return Flux.just(new ChatResponse(List.of(new Generation(message))));
    }

    private static Stream<Arguments> knowledgeScopes() {
        return Stream.of(Arguments.of(null, false), Arguments.of(null, true), Arguments.of(List.of(), true),
                Arguments.of(List.of(8L, 3L, 8L), false), Arguments.of(List.of(8L, 3L, 8L), true));
    }
}

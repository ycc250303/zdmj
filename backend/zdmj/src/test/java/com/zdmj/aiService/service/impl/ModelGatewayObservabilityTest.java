package com.zdmj.aiService.service.impl;

import com.zdmj.agentService.dto.ChatStreamRequest;
import com.zdmj.conversationService.dto.ConversationTurn;
import com.zdmj.conversationService.dto.ConversationConfig;
import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientAsync;
import com.sun.net.httpserver.HttpServer;
import com.zdmj.common.config.OpenAiClientResources;
import com.zdmj.common.context.AiObservations;
import com.zdmj.agentService.service.impl.AgentContextServiceImpl;
import com.zdmj.agentService.service.impl.AgentServiceImpl;
import com.zdmj.agentService.tools.ReadResumeTool;
import com.zdmj.agentService.tools.AgentTool;
import com.zdmj.agentService.tools.SearchKnowledgeTool;
import com.zdmj.knowledgeService.config.RagConfig;
import com.zdmj.knowledgeService.mapper.KnowledgeDocumentMapper;
import com.zdmj.knowledgeService.mapper.KnowledgeVectorMapper;
import com.zdmj.knowledgeService.service.impl.EmbeddingServiceImpl;
import com.zdmj.knowledgeService.service.impl.KnowledgeRagServiceImpl;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import com.zdmj.resumeService.service.ResumeService;
import com.zdmj.resumeService.dto.ResumeContent;
import com.zdmj.resumeService.dto.ResumePersonalInfo;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.modelService.dto.ModelRequest;
import com.zdmj.modelService.dto.PromptSpec;
import com.zdmj.modelService.dto.PromptTemplate;
import com.zdmj.modelService.dto.ResolvedModelConfig;
import com.zdmj.modelService.enums.ModelCode;
import com.zdmj.modelService.service.PromptService;
import com.zdmj.modelService.service.UserLlmConfigService;
import com.zdmj.modelService.service.impl.ModelGatewayImpl;
import com.zdmj.modelService.support.ModelClientFactory;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Hooks;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** 使用本机 HTTP 模型和实际 OpenTelemetry 导出数据验证模型调用的层次、用量、隐私及结束行为。 */
class ModelGatewayObservabilityTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final CurrentActor actor = new CurrentActor(7L);
    private final ObservationRegistry registry = ObservationRegistry.create();
    private final List<SpanData> exported = new CopyOnWriteArrayList<>();
    private final AtomicInteger requests = new AtomicInteger();
    private SdkTracerProvider provider;
    private OpenAiClientResources resources;
    private ModelClientFactory factory;
    private HttpServer server;
    private ObservationRegistry originalRegistry;
    private String content = "回复 a@example.com 13812345678";
    private volatile tools.jackson.databind.JsonNode modelBody;
    private int responseStatus = 200;
    private boolean failAfterChunk;
    private List<String> toolSequence = List.of("read_resume");

    @BeforeEach
    void setUp() throws Exception {
        var exporter = mock(SpanExporter.class);
        when(exporter.export(anyCollection())).thenAnswer(invocation -> {
            Collection<SpanData> spans = invocation.getArgument(0);
            exported.addAll(spans);
            return CompletableResultCode.ofSuccess();
        });
        when(exporter.shutdown()).thenReturn(CompletableResultCode.ofSuccess());
        provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
        var tracer = new OtelTracer(provider.get("test"), new OtelCurrentTraceContext(), event -> { });
        registry.observationConfig().observationHandler(new AiObservations(objectMapper, false, "test", 20000))
                .observationHandler(new DefaultTracingObservationHandler(tracer));
        originalRegistry = ObservationThreadLocalAccessor.getInstance().getObservationRegistry();
        ObservationThreadLocalAccessor.getInstance().setObservationRegistry(registry);
        Hooks.enableAutomaticContextPropagation();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requests.incrementAndGet();
            modelBody = objectMapper.readTree(exchange.getRequestBody());
            boolean stream = modelBody.path("stream").asBoolean();
            String body = responseStatus != 200 ? "{\"error\":{\"message\":\"provider failed\"}}"
                    : stream ? streamResponse() : objectMapper.writeValueAsString(Map.of(
                            "id", "test", "object", "chat.completion", "created", 1, "model", "test-model",
                            "choices", List.of(Map.of("index", 0, "message", Map.of("role", "assistant", "content", content),
                                    "finish_reason", "stop")),
                            "usage", Map.of("prompt_tokens", 11, "completion_tokens", 5, "total_tokens", 16)));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", stream ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(responseStatus, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        resources = new OpenAiClientResources(registry, Optional.of(ModelClientFactory.openAiStreamingInterceptor()));
        factory = spy(new ModelClientFactory(registry, resources));
        doAnswer(invocation -> redirect((ChatModel) invocation.callRealMethod()))
                .when(factory).buildUserModel(any(), any());
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        resources.close();
        provider.close();
        Hooks.disableAutomaticContextPropagation();
        ObservationThreadLocalAccessor.getInstance().setObservationRegistry(originalRegistry);
    }

    @Test
    void 流式工具回传结果并导出同一轮的工具观测() {
        var helper = new AiObservations(objectMapper, true, "test", 20000);
        registry.observationConfig().observationPredicate(helper).observationFilter(helper);
        var resumes = mock(ResumeService.class);
        when(resumes.getMyResumeContent(actor)).thenReturn(new ResumeContent(List.of(), List.of(),
                List.of(), List.of(), List.of(), new ResumePersonalInfo("测试用户", "", "", "")));
        var request = new ChatStreamRequest(42L, "读取我的简历");
        assertThat(agent(helper, new ReadResumeTool(resumes)).streamAnswer(actor, request, snapshot(false)).collectList().block(Duration.ofSeconds(5)))
                .filteredOn(event -> event.text() != null).extracting(event -> event.text()).containsExactly(content);
        assertThat(requests.get()).isEqualTo(2);
        assertThat(modelBody.at("/tools/0/function/name").asString()).isEqualTo("read_resume");
        assertThat(modelBody.at("/messages/3/role").asString()).isEqualTo("tool");
        assertThat(modelBody.at("/messages/3/tool_call_id").asString()).isEqualTo("call-1");
        assertThat(modelBody.at("/messages/3/content").asString()).contains("测试用户");
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(exported)
                .filteredOn(span -> "career-agent".equals(span.getName())).hasSize(1));
        var generation = exported.stream().filter(span -> "career-agent".equals(span.getName())).findFirst().orElseThrow();
        assertThat(generations()).hasSize(2).allSatisfy(span ->
                assertThat(span.getParentSpanId()).isEqualTo(generation.getSpanId()));
        assertThat(exported).filteredOn(span -> "tool".equals(attribute(span, "langfuse.observation.type")))
                .singleElement().satisfies(span -> {
                    assertThat(span.getParentSpanId()).isEqualTo(generation.getSpanId());
                    assertThat(span.getTraceId()).isEqualTo(generation.getTraceId());
                    assertThat(attribute(span, "langfuse.observation.output")).contains("测试用户");
                });
    }

    @Test
    void Agent与工具模型观测共享父级并保留原生用量和提示词版本() {
        var helper = new AiObservations(objectMapper, true, "test", 20000);
        registry.observationConfig().observationPredicate(helper).observationFilter(helper);
        var resumes = mock(ResumeService.class);
        when(resumes.getMyResumeContent(actor)).thenReturn(new ResumeContent(List.of(), List.of(),
                List.of(), List.of(), List.of(), new ResumePersonalInfo("测试用户", "13812345678", "", "")));
        var service = agent(helper, new ReadResumeTool(resumes));
        var root = helper.create(registry, "answer-conversation", "chain", actor, "读取我的简历")
                .highCardinalityKeyValue("langfuse.session.id", "conversation:42").start();
        try {
            assertThat(service.streamAnswer(actor, new ChatStreamRequest(42L, "读取我的简历"), snapshot(false))
                    .contextWrite(context -> context.put(ObservationThreadLocalAccessor.KEY, root))
                    .collectList().block(Duration.ofSeconds(5)))
                    .filteredOn(event -> event.text() != null).extracting(event -> event.text()).containsExactly(content);
        } finally {
            root.stop();
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(exported).hasSize(5));
        var agent = exported.stream().filter(span -> "agent".equals(attribute(span, "langfuse.observation.type")))
                .findFirst().orElseThrow();
        var turn = exported.stream().filter(span -> "answer-conversation".equals(span.getName()))
                .findFirst().orElseThrow();
        assertThat(agent.getParentSpanId()).isEqualTo(turn.getSpanId());
        assertThat(generations()).hasSize(2).allSatisfy(span -> {
            assertThat(span.getParentSpanId()).isEqualTo(agent.getSpanId());
            assertThat(attribute(span, "langfuse.observation.prompt.name")).isEqualTo("system");
            assertThat(attribute(span, "langfuse.observation.prompt.version")).isEqualTo("7");
        });
        assertThat(generations()).extracting(span -> attribute(span, "langfuse.observation.metadata.usageAvailable"))
                .containsExactly("false", "true");
        assertThat(attribute(generations().getLast(), "gen_ai.usage.output_tokens")).isEqualTo("5");
        assertThat(exported).filteredOn(span -> "tool".equals(attribute(span, "langfuse.observation.type")))
                .singleElement().satisfies(span -> {
                    assertThat(span.getParentSpanId()).isEqualTo(agent.getSpanId());
                    assertThat(attribute(span, "langfuse.observation.output")).contains("[手机号已隐藏]");
                });
        assertThat(exported).allSatisfy(span -> {
            assertThat(span.getTraceId()).isEqualTo(turn.getTraceId());
            assertThat(attribute(span, "langfuse.user.id")).isEqualTo(actor.userId().toString());
            assertThat(attribute(span, "langfuse.session.id")).isEqualTo("conversation:42");
            assertThat(span.getAttributes().toString()).doesNotContain("13812345678", "a@example.com");
        });
        assertThat(requests.get()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void 读取简历后检索_九个节点共享追踪且模型用量独立(boolean capture) {
        var helper = new AiObservations(objectMapper, capture, "test", 20000);
        registry.observationConfig().observationPredicate(helper).observationFilter(helper);
        toolSequence = List.of("read_resume", "search_knowledge");
        var resumes = mock(ResumeService.class);
        when(resumes.getMyResumeContent(actor)).thenReturn(new ResumeContent(List.of(), List.of(),
                List.of(), List.of(), List.of(), new ResumePersonalInfo("测试用户", "13812345678", "", "")));
        var documents = mock(KnowledgeDocumentMapper.class);
        when(documents.availableScopes(7L, List.of(), 2)).thenReturn(List.of(2));
        server.createContext("/v1/embeddings", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] data = objectMapper.writeValueAsBytes(Map.of("object", "list", "model", "text-embedding-v4",
                    "data", List.of(Map.of("index", 0, "object", "embedding", "embedding", List.of(0.5, 0.2))),
                    "usage", Map.of("prompt_tokens", 4, "total_tokens", 4)));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, data.length);
            try (var output = exchange.getResponseBody()) {
                output.write(data);
            }
        });
        var options = resources.clientOptions("http://127.0.0.1:" + server.getAddress().getPort(), "test", 4000, 4000);
        var embedding = OpenAiEmbeddingModel.builder().openAiClient(new com.openai.client.OpenAIClientImpl(options))
                .options(OpenAiEmbeddingOptions.builder().model("text-embedding-v4").build()).observationRegistry(registry).build();
        var rag = new KnowledgeRagServiceImpl(new EmbeddingServiceImpl(embedding), new RagConfig(), documents,
                mock(KnowledgeVectorMapper.class), gateway(helper), registry, helper);
        var service = agent(helper, new ReadResumeTool(resumes), new SearchKnowledgeTool(rag));
        var root = helper.create(registry, "answer-conversation", "chain", actor, "问题").start();
        try {
            service.streamAnswer(actor, new ChatStreamRequest(42L, "问题"), snapshot(true))
                    .contextWrite(c -> c.put(ObservationThreadLocalAccessor.KEY, root)).blockLast(Duration.ofSeconds(5));
        } finally {
            root.stop();
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(exported).hasSize(9));
        var agent = span("career-agent");
        assertThat(agent.getParentSpanId()).isEqualTo(span("answer-conversation").getSpanId());
        assertThat(exported).extracting(SpanData::getTraceId).containsOnly(agent.getTraceId());
        assertThat(generations()).extracting(v -> attribute(v, "gen_ai.usage.input_tokens")).containsExactly("10", "20", "11");
        assertThat(generations()).extracting(v -> attribute(v, "gen_ai.usage.output_tokens")).containsExactly("1", "2", "5");
        assertThat(generations()).allSatisfy(v -> assertThat(v.getParentSpanId()).isEqualTo(agent.getSpanId()));
        var tools = exported.stream().filter(v -> "tool".equals(attribute(v, "langfuse.observation.type"))).toList();
        assertThat(tools).extracting(v -> attribute(v, "langfuse.observation.metadata.sequence")).containsExactly("1", "2");
        assertThat(tools).allSatisfy(v -> {
            assertThat(v.getParentSpanId()).isEqualTo(agent.getSpanId());
            assertThat(attribute(v, "langfuse.observation.metadata.executed")).isEqualTo("true");
        });
        var search = span("execute_tool search_knowledge");
        assertThat(span("retrieve-knowledge").getParentSpanId()).isEqualTo(search.getSpanId());
        assertThat(span("embedding text-embedding-v4").getParentSpanId()).isEqualTo(search.getSpanId());
        assertThat(exported).allSatisfy(v -> {
            assertThat(v.getAttributes().toString()).doesNotContain("13812345678", "a@example.com");
            if (!capture) {
                assertThat(attribute(v, "langfuse.observation.input")).isNull();
                assertThat(attribute(v, "langfuse.observation.output")).isNull();
            }
        });
    }

    private SpanData span(String name) {
        return exported.stream().filter(span -> name.equals(span.getName())).findFirst().orElseThrow();
    }

    @Test
    void 再次请求简历_记录两次尝试且只执行一次() {
        var helper = new AiObservations(objectMapper, false, "test", 20000);
        registry.observationConfig().observationPredicate(helper).observationFilter(helper);
        toolSequence = List.of("read_resume", "read_resume");
        var resumes = mock(ResumeService.class);
        when(resumes.getMyResumeContent(actor)).thenReturn(new ResumeContent(List.of(), List.of(),
                List.of(), List.of(), List.of(), new ResumePersonalInfo("测试用户", "", "", "")));
        var service = agent(helper, new ReadResumeTool(resumes));
        var request = new ChatStreamRequest(42L, "读取我的简历");
        assertThatThrownBy(() -> service.streamAnswer(actor, request, snapshot(false)).blockLast(Duration.ofSeconds(5)))
                .hasStackTraceContaining("工具本轮调用次数已达上限");
        await().untilAsserted(() -> assertThat(exported).hasSize(5));
        var tools = exported.stream().filter(v -> "tool".equals(attribute(v, "langfuse.observation.type"))).toList();
        String prefix = "langfuse.observation.metadata.";
        assertThat(tools).extracting(v -> attribute(v, prefix + "attempt")).containsExactly("1", "2");
        assertThat(tools).extracting(v -> attribute(v, prefix + "executed")).containsExactly("true", "false");
        assertThat(tools).extracting(v -> attribute(v, prefix + "status")).containsExactly("SUCCESS", "LIMIT_EXCEEDED");
        assertThat(attribute(span("career-agent"), prefix + "status")).isEqualTo("LIMIT_EXCEEDED");
        org.mockito.Mockito.verify(resumes).getMyResumeContent(actor);
        assertThat(requests.get()).isEqualTo(2);
    }

    @Test
    void 工具异常传播且不再次请求模型() {
        var failure = new IllegalStateException("查询失败");
        var resumes = mock(ResumeService.class);
        when(resumes.getMyResumeContent(actor)).thenThrow(failure);
        var service = agent(new AiObservations(objectMapper, false, "test", 20000), new ReadResumeTool(resumes));
        var request = new ChatStreamRequest(42L, "读取我的简历");
        assertThatThrownBy(() -> service.streamAnswer(actor, request, snapshot(false)).blockLast(Duration.ofSeconds(5)))
                .isInstanceOf(ToolExecutionException.class).hasCause(failure);
        assertThat(requests.get()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({
            "text,false,knowledgebase-query-rewrite,0,1024",
            "text,true,knowledgebase-query-rewrite,0,1024",
            "structured,false,resume-import-parse,0.3,8192",
            "structured,true,job-detect,0,1024",
            "structured,true,resume-analysis/java-backend,0.3,8192",
            "structured,true,job-student-match/default,0.3,8192",
            "structured,true,career-report/generate,0.3,8192",
    })
    void 模型调用_按业务设置生成参数并遵守观测采集开关(String mode, boolean capture, String name,
            double temperature, int maxTokens) {
        var helper = new AiObservations(objectMapper, capture, "test", 20000);
        registry.observationConfig().observationPredicate(helper).observationFilter(helper);
        var gateway = gateway(helper);
        var request = new ModelRequest("提问 b@example.com", new PromptSpec(name));
        var root = Observation.createNotStarted("answer-conversation", registry)
                .highCardinalityKeyValue("langfuse.session.id", "conversation:1").start();
        try (var scope = root.openScope()) {
            switch (mode) {
                case "text" -> assertThat(gateway.generate(actor, request)).isEqualTo(content);
                case "structured" -> {
                    content = "{\"answer\":\"ok\"}";
                    assertThat(gateway.generateStructured(actor, request, Map.class))
                            .containsEntry("answer", "ok");
                }
                default -> throw new IllegalArgumentException(mode);
            }
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(generations()).hasSize(1));
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertThat(exported).filteredOn(span -> ("generate-" + mode).equals(span.getName())).hasSize(1));
            var generation = generations().getFirst();
            assertThat(attribute(generation, "langfuse.observation.prompt.name")).isEqualTo(name);
            assertThat(attribute(generation, "langfuse.observation.prompt.version")).isEqualTo("7");
            assertThat(modelBody.get("temperature").asDouble()).isEqualTo(temperature);
            assertThat(modelBody.get("max_tokens").asInt()).isEqualTo(maxTokens);
            assertThat(modelBody.path("messages").size()).isEqualTo(2);
            String user = modelBody.path("messages").get(1).path("content").asString();
            assertThat(user).containsOnlyOnce(request.message());
            if (mode.equals("structured")) {
                assertThat(user).startsWith("任务：" + request.message()).contains("JSON Schema");
                assertThat(modelBody.path("response_format").path("type").asString()).isEqualTo("json_object");
            } else {
                assertThat(user).isEqualTo("任务：" + request.message());
            }
            assertThat(attribute(generation, "gen_ai.request.model")).isEqualTo(ModelCode.DEEPSEEK_FLASH.apiModelName());
            assertThat(attribute(generation, "gen_ai.usage.input_tokens")).isEqualTo("11");
            assertThat(attribute(generation, "gen_ai.usage.output_tokens")).isEqualTo("5");
            assertThat(attribute(generation, "langfuse.user.id")).isEqualTo("7");
            assertThat(attribute(generation, "langfuse.session.id")).isEqualTo("conversation:1");
            assertThat(generation.getTraceId()).isEqualTo(exported.stream()
                    .filter(span -> attribute(span, "langfuse.observation.type") != null)
                    .findFirst().orElseThrow().getTraceId());
            // 1.模型直接属于业务观测，框架包装和网络观测不导出。
            String operation = "generate-" + mode;
            var business = exported.stream().filter(span -> operation.equals(span.getName())).findFirst().orElseThrow();
            assertThat(generation.getParentSpanId()).isEqualTo(business.getSpanId());
            assertThat(exported).hasSize(2);
            assertThat(attribute(business, "langfuse.observation.type")).isEqualTo("chain");
            if (capture) {
                assertThat(attribute(business, "langfuse.observation.output")).isNotBlank();
                assertThat(attribute(generation, "langfuse.observation.input")).contains("[邮箱已隐藏]")
                        .doesNotContain("b@example.com");
                assertThat(attribute(generation, "langfuse.observation.output")).contains(mode.equals("structured") ? "ok" : "[手机号已隐藏]");
            } else {
                assertThat(attribute(generation, "langfuse.observation.input")).isNull();
                assertThat(attribute(generation, "langfuse.observation.output")).isNull();
            }
            assertThat(exported.toString()).doesNotContain("sk-test_secret123");
            assertThat(requests.get()).isEqualTo(1);
        } finally {
            root.stop();
        }
        assertThat(registry.getCurrentObservation()).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 模型失败_同步与流式均导出失败观测_不重试且不伪造最终输出(boolean stream) {
        responseStatus = 500;
        var helper = new AiObservations(objectMapper, true, "test", 20000);
        registry.observationConfig().observationPredicate(helper).observationFilter(helper);
        var gateway = gateway(helper);
        var request = new ModelRequest("问题", new PromptSpec("knowledgebase-query-rewrite"));
        var assertion = assertThatThrownBy(() -> {
            if (stream) answer(helper).blockLast(Duration.ofSeconds(5));
            else gateway.generate(actor, request);
        });
        assertion.isInstanceOf(com.openai.errors.OpenAIException.class);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(generations()).hasSize(1));
        assertThat(generations().getFirst().getStatus().getStatusCode())
                .isEqualTo(io.opentelemetry.api.trace.StatusCode.ERROR);
        assertThat(attribute(generations().getFirst(), "langfuse.observation.output")).isNull();
        assertThat(requests.get()).isEqualTo(1);
        assertThat(registry.getCurrentObservation()).isNull();
    }

    @Test
    void 结构化解析失败_保留成功模型调用与失败业务步骤_不重复请求() {
        content = "invalid-json";
        var helper = new AiObservations(objectMapper, true, "test", 20000);
        registry.observationConfig().observationPredicate(helper).observationFilter(helper);
        assertThatThrownBy(() -> gateway(helper).generateStructured(actor,
                new ModelRequest("问题", new PromptSpec("resume-import-parse")), Map.class)).isInstanceOf(RuntimeException.class);
        assertThat(generations()).hasSize(1);
        assertThat(generations().getFirst().getStatus().getStatusCode())
                .isEqualTo(io.opentelemetry.api.trace.StatusCode.UNSET);
        assertThat(exported).filteredOn(span -> "generate-structured".equals(span.getName()))
                .singleElement().satisfies(span -> {
                    assertThat(span.getStatus().getStatusCode()).isEqualTo(io.opentelemetry.api.trace.StatusCode.ERROR);
                    assertThat(attribute(span, "langfuse.observation.output")).isNull();
                });
        assertThat(requests.get()).isEqualTo(1);
        assertThat(registry.getCurrentObservation()).isNull();
    }

    @Test
    void 流式调用取消_关闭模型与业务观测_不残留线程上下文() {
        var helper = new AiObservations(objectMapper, true, "test", 20000);
        registry.observationConfig().observationPredicate(helper).observationFilter(helper);
        assertThat(answer(helper)
                .take(1).collectList().block(Duration.ofSeconds(5))).containsExactly(content);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(generations()).hasSize(1);
            assertThat(exported).filteredOn(span -> "career-agent".equals(span.getName()))
                    .singleElement().satisfies(span -> {
                        assertThat(attribute(span, "langfuse.observation.output")).contains("回复");
                        assertThat(attribute(span, "langfuse.observation.metadata.status")).isEqualTo("CANCELLED");
                    });
        });
        assertThat(requests.get()).isEqualTo(1);
        assertThat(registry.getCurrentObservation()).isNull();
    }

    @Test
    void 流式重复订阅_各自记录完整输出_不会拼接上次结果() {
        var helper = new AiObservations(objectMapper, true, "test", 20000);
        registry.observationConfig().observationPredicate(helper).observationFilter(helper);
        var source = answer(helper);
        assertThat(source.collectList().block(Duration.ofSeconds(5))).containsExactly(content);
        assertThat(source.collectList().block(Duration.ofSeconds(5))).containsExactly(content);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(exported).filteredOn(span -> "career-agent".equals(span.getName()))
                        .hasSize(2).allSatisfy(span -> assertThat(attribute(span, "langfuse.observation.output"))
                                .isEqualTo(objectMapper.writeValueAsString("回复 [邮箱已隐藏] [手机号已隐藏]"))));
        assertThat(requests.get()).isEqualTo(2);
    }

    @Test
    void 流式部分回复后失败_业务节点保留部分输出及错误() {
        failAfterChunk = true;
        var helper = new AiObservations(objectMapper, true, "test", 20000);
        registry.observationConfig().observationPredicate(helper).observationFilter(helper);
        assertThatThrownBy(() -> answer(helper)
                .blockLast(Duration.ofSeconds(5))).isInstanceOf(RuntimeException.class);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(exported).filteredOn(span -> "career-agent".equals(span.getName()))
                        .singleElement().satisfies(span -> {
                            assertThat(attribute(span, "langfuse.observation.output")).contains("回复", "[邮箱已隐藏]");
                            assertThat(span.getStatus().getStatusCode())
                                    .isEqualTo(io.opentelemetry.api.trace.StatusCode.ERROR);
                        }));
        assertThat(requests.get()).isEqualTo(1);
    }

    private reactor.core.publisher.Flux<String> answer(AiObservations helper) {
        return agent(helper).streamAnswer(actor, new ChatStreamRequest(42L, "问题"), snapshot(false))
                .mapNotNull(event -> event.text());
    }

    private ConversationTurn snapshot(boolean useSystemKnowledge) {
        return new ConversationTurn(2L, List.of(), new ConversationConfig(useSystemKnowledge, List.of()));
    }

    private AgentServiceImpl agent(AiObservations helper, AgentTool... tools) {
        var prompts = mock(PromptService.class);
        when(prompts.getAgentSystemPrompt()).thenReturn(new PromptTemplate("system", 7, "按需使用工具", null));
        return new AgentServiceImpl(gateway(helper),
                new AgentContextServiceImpl(prompts, List.of(tools), helper), registry, helper);
    }

    /**
     * 使用生产网关和工厂，配置读取只提供测试用户的模拟凭据。
     *
     * @param helper 当前用例的内容处理规则
     * @return 实际执行业务调用的模型网关
     */
    private ModelGatewayImpl gateway(AiObservations helper) {
        var configurations = mock(UserLlmConfigService.class);
        when(configurations.findConfig(actor)).thenReturn(Optional.of(
                new ResolvedModelConfig(ModelCode.DEEPSEEK_FLASH, "sk-test_secret123")));
        var prompts = mock(PromptService.class);
        when(prompts.render(any())).thenAnswer(invocation -> {
            ModelRequest request = invocation.getArgument(0);
            return new PromptTemplate(request.prompt().name(), 7, "测试系统消息", "任务：" + request.message());
        });
        return new ModelGatewayImpl(prompts, configurations, factory, registry, helper);
    }

    /**
     * 仅替换测试供应商地址，保留生产参数、传输和观测。
     *
     * @param client 工厂创建的本次模型客户端
     * @return 指向本机服务的原客户端
     */
    private ChatModel redirect(ChatModel client) {
        var model = (OpenAiChatModel) ReflectionTestUtils.getField(client, "chatModel");
        var sync = (OpenAIClient) ReflectionTestUtils.getField(model, "openAiClient");
        var async = (OpenAIClientAsync) ReflectionTestUtils.getField(model, "openAiClientAsync");
        String address = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        var options = (com.openai.core.ClientOptions) ReflectionTestUtils.getField(client, "clientOptions");
        ReflectionTestUtils.setField(client, "clientOptions", options.toBuilder().baseUrl(address).build());
        ReflectionTestUtils.setField(model, "openAiClient", sync.withOptions(builder -> builder.baseUrl(address)));
        ReflectionTestUtils.setField(model, "openAiClientAsync", async.withOptions(builder -> builder.baseUrl(address)));
        return client;
    }

    /**
     * 生成包含末尾用量片段的供应商流式响应，无输入参数。
     *
     * @return 完整 SSE 测试响应
     */
    private String streamResponse() {
        // 1.按模型请求顺序返回工具指令，每次使用独立编号和用量
        int index = requests.get();
        if (modelBody.has("tools") && !modelBody.get("tools").isEmpty() && index <= toolSequence.size()) {
            String name = toolSequence.get(index - 1);
            String args = name.equals("read_resume") ? "{}" : objectMapper.writeValueAsString(Map.of("query", "Java"));
            String usage = toolSequence.size() == 1 ? "" :
                    "data: " + objectMapper.writeValueAsString(Map.of("id", "test", "object", "chat.completion.chunk",
                            "created", 1, "model", "test-model", "choices", List.of(), "usage",
                            Map.of("prompt_tokens", 10 * index, "completion_tokens", index, "total_tokens", 11 * index)));

            return """
                    data: {"id":"test","object":"chat.completion.chunk","created":1,"model":"test-model","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call-%d","type":"function","function":{"name":"%s","arguments":%s}}]}}]}

                    data: {"id":"test","object":"chat.completion.chunk","created":1,"model":"test-model","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}

                    %s

                    data: [DONE]

                    """.formatted(index, name, objectMapper.writeValueAsString(args), usage);
        }
        return "data: " + objectMapper.writeValueAsString(Map.of(
                "id", "test", "object", "chat.completion.chunk", "created", 1, "model", "test-model",
                "choices", List.of(Map.of("index", 0, "delta", Map.of("role", "assistant", "content", content)))))
                + (failAfterChunk ? "\n\ndata: {\"error\":{\"message\":\"stream failed\",\"type\":\"server_error\"}}\n\n" : "")
                + "\n\ndata: {\"id\":\"test\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"test-model\","
                + "\"choices\":[],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":5,\"total_tokens\":16}}"
                + "\n\ndata: [DONE]\n\n";
    }

    /**
     * 取得已导出的真实模型观测，无输入参数。
     *
     * @return 按结束顺序排列的模型调用
     */
    private List<SpanData> generations() {
        return exported.stream().filter(span -> "generation".equals(attribute(span, "langfuse.observation.type"))).toList();
    }

    /**
     * 读取已结束观测的字符串属性。
     *
     * @param span 已导出的不可变观测数据
     * @param key 属性名称
     * @return 属性值，合法缺失时为空
     */
    private String attribute(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }
}

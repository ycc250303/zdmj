package com.zdmj.common.context;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.ObservationHandler;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationContext;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 验证观测属性继承、模型消息表示、内容采集边界、脱敏和 Unicode 截断。 */
class AiObservationsTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AiObservations observations = new AiObservations(objectMapper, true, "test", 20000);

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void 构造观测_环境为空_立即拒绝(String environment) {
        assertThatThrownBy(() -> new AiObservations(objectMapper, false, environment, 100))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("观测环境不能为空");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void 构造观测_长度限制非正数_立即拒绝(int limit) {
        assertThatThrownBy(() -> new AiObservations(objectMapper, false, "test", limit))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("观测内容长度限制必须大于零");
    }

    @Test
    @SuppressWarnings("unchecked")
    void 创建业务观测_显式身份与请求编号_保留业务关联且不占用分布式追踪编号() {
        var registry = ObservationRegistry.create();
        // 1.启用本地观测，避免无处理器时注册器返回空操作观测。
        ObservationHandler<Observation.Context> handler = mock(ObservationHandler.class);
        when(handler.supportsContext(org.mockito.ArgumentMatchers.any())).thenReturn(true);
        registry.observationConfig().observationHandler(handler);
        MDC.put(TraceIdAccessor.KEY, "request-123");
        MDC.put("traceId", "otel-trace");
        var observation = observations.create(registry, "retrieve", "retriever", new CurrentActor(7L), "问题");

        assertThat(value(observation.getContext(), "langfuse.user.id")).isEqualTo("7");
        assertThat(value(observation.getContext(), "langfuse.trace.metadata.requestId")).isEqualTo("request-123");
        assertThat(value(observation.getContext(), "langfuse.observation.type")).isEqualTo("retriever");
        assertThat(value(observation.getContext(), "langfuse.observation.input")).isEqualTo("\"问题\"");
        assertThat(MDC.get("traceId")).isEqualTo("otel-trace");
    }

    @Test
    void 关闭采集_业务和模型正文均不序列化_仍保留观测类型() {
        var serializer = mock(ObjectMapper.class);
        var disabled = new AiObservations(serializer, false, "test", 20);
        var context = ChatModelObservationContext.builder().provider("openai").prompt(new Prompt("机密")).build();
        context.setResponse(new ChatResponse(List.of(new Generation(new AssistantMessage("机密回复")))));

        disabled.input(context, Map.of("apiKey", "sk-secret"));
        disabled.output(context, "机密回复");
        disabled.map(context);

        verifyNoInteractions(serializer);
        assertThat(context.getHighCardinalityKeyValue("langfuse.observation.input")).isNull();
        assertThat(context.getHighCardinalityKeyValue("langfuse.observation.output")).isNull();
        assertThat(value(context, "langfuse.observation.type")).isEqualTo("generation");
    }

    @Test
    void 业务观测保留自有类型与正文且原生模型属性不被覆盖() {
        var business = new Observation.Context();
        business.addHighCardinalityKeyValue(KeyValue.of("langfuse.observation.type", "agent"));
        observations.input(business, "用户目标");
        observations.output(business, "任务结果");
        observations.map(business);
        assertThat(value(business, "langfuse.observation.type")).isEqualTo("agent");
        assertThat(value(business, "langfuse.observation.input")).isEqualTo("\"用户目标\"");
        assertThat(value(business, "langfuse.observation.output")).isEqualTo("\"任务结果\"");
        var model = ChatModelObservationContext.builder().provider("openai").prompt(new Prompt("问题")).build();
        model.addHighCardinalityKeyValue(KeyValue.of("gen_ai.request.model", "actual-model"));
        model.addHighCardinalityKeyValue(KeyValue.of("gen_ai.usage.output_tokens", "5"));
        observations.map(model);
        assertThat(value(model, "langfuse.observation.type")).isEqualTo("generation");
        assertThat(value(model, "gen_ai.request.model")).isEqualTo("actual-model");
        assertThat(value(model, "gen_ai.usage.output_tokens")).isEqualTo("5");
        assertThat(observations.isCaptureContentEnabled()).isTrue();
        assertThat(new AiObservations(objectMapper, false, "test", 20).isCaptureContentEnabled()).isFalse();
    }

    @Test
    void 开启采集_正文中的邮箱手机号和密钥被隐藏_输出为合法JSON() {
        var context = new Observation.Context();
        observations.output(context, Map.of("content", "a@example.com 13812345678 sk-test_secret123 pk-test_public123"));

        String json = value(context, "langfuse.observation.output");
        assertThat(objectMapper.readTree(json).path("content").asText())
                .isEqualTo("[邮箱已隐藏] [手机号已隐藏] [密钥已隐藏] [密钥已隐藏]");
        assertThat(json).doesNotContain("example.com", "13812345678", "test_secret123", "test_public123");
    }

    @Test
    void 内容超限_按Unicode码点截断_保留合法JSON及截断标记() {
        var limited = new AiObservations(objectMapper, true, "test", 4);
        var context = new Observation.Context();
        limited.input(context, "😀😀😀😀😀");

        var json = objectMapper.readTree(value(context, "langfuse.observation.input"));
        assertThat(json.path("truncated").asBoolean()).isTrue();
        assertThat(json.path("preview").asText()).isEqualTo("\"😀😀😀");
        assertThat(value(context, "langfuse.observation.metadata.input_truncated")).isEqualTo("true");
        limited.output(context, "😀😀");
        assertThat(objectMapper.readTree(value(context, "langfuse.observation.output")).asText()).isEqualTo("😀😀");
        assertThat(context.getHighCardinalityKeyValue("langfuse.observation.metadata.output_truncated")).isNull();
    }

    @Test
    void 合法空结果_序列化为JSON空值() {
        var context = new Observation.Context();
        observations.output(context, null);
        assertThat(objectMapper.readTree(value(context, "langfuse.observation.output")).isNull()).isTrue();
    }

    @Test
    void 序列化失败_保留原异常_不伪造正文() {
        var serializer = mock(ObjectMapper.class);
        var failure = new IllegalStateException("序列化失败");
        org.mockito.Mockito.when(serializer.writeValueAsString("input")).thenThrow(failure);
        var helper = new AiObservations(serializer, true, "test", 20);
        assertThatThrownBy(() -> helper.input(new Observation.Context(), "input")).isSameAs(failure);
    }

    @Test
    void 继承公共属性_最近父级优先且不覆盖本级_不继承正文与步骤字段() {
        var root = mock(Observation.class);
        var parent = mock(Observation.class);
        var rootContext = new Observation.Context();
        rootContext.addHighCardinalityKeyValue(KeyValue.of("langfuse.user.id", "1"));
        rootContext.addHighCardinalityKeyValue(KeyValue.of("langfuse.session.id", "root-session"));
        var parentContext = new Observation.Context();
        parentContext.setParentObservation(root);
        parentContext.addHighCardinalityKeyValue(KeyValue.of("langfuse.user.id", "2"));
        parentContext.addHighCardinalityKeyValue(KeyValue.of("langfuse.trace.metadata.feature", "conversation"));
        parentContext.addHighCardinalityKeyValue(KeyValue.of("langfuse.observation.input", "secret"));
        parentContext.addHighCardinalityKeyValue(KeyValue.of("langfuse.observation.type", "chain"));
        org.mockito.Mockito.when(root.getContextView()).thenReturn(rootContext);
        org.mockito.Mockito.when(parent.getContextView()).thenReturn(parentContext);
        var context = new Observation.Context();
        context.setParentObservation(parent);
        context.addHighCardinalityKeyValue(KeyValue.of("langfuse.session.id", "own-session"));

        assertThat(observations.map(context)).isSameAs(context);
        assertThat(value(context, "langfuse.user.id")).isEqualTo("2");
        assertThat(value(context, "langfuse.session.id")).isEqualTo("own-session");
        assertThat(value(context, "langfuse.trace.metadata.feature")).isEqualTo("conversation");
        assertThat(value(context, "langfuse.environment")).isEqualTo("test");
        assertThat(context.getHighCardinalityKeyValue("langfuse.observation.input")).isNull();
        assertThat(context.getHighCardinalityKeyValue("langfuse.observation.type")).isNull();
    }

    @Test
    void 模型消息包含工具调用_保持角色顺序及调用编号_忽略未授权元数据() {
        var call = AssistantMessage.builder().content(null).properties(Map.of("apiKey", "private-metadata"))
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "search", "{\"q\":\"Java\"}")))
                .build();
        var results = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("call-1", "search", "资料"),
                new ToolResponseMessage.ToolResponse("call-2", "profile", "画像"))).build();
        var context = ChatModelObservationContext.builder().provider("openai").prompt(new Prompt(List.of(
                new SystemMessage("系统提示"), new UserMessage("问题"), call, results))).build();
        context.setResponse(new ChatResponse(List.of(new Generation(new AssistantMessage("最终回复")))));

        observations.map(context);

        var input = objectMapper.readTree(value(context, "langfuse.observation.input"));
        assertThat(input.size()).isEqualTo(5);
        assertThat(input.path(0).path("role").asText()).isEqualTo("system");
        assertThat(input.path(1).path("role").asText()).isEqualTo("user");
        assertThat(input.path(2).path("role").asText()).isEqualTo("assistant");
        assertThat(input.path(2).path("content").isNull()).isTrue();
        assertThat(input.path(2).path("tool_calls").path(0).path("id").asText()).isEqualTo("call-1");
        assertThat(input.path(2).path("tool_calls").path(0).path("function").path("name").asText()).isEqualTo("search");
        assertThat(input.path(3).path("tool_call_id").asText()).isEqualTo("call-1");
        assertThat(input.path(4).path("tool_call_id").asText()).isEqualTo("call-2");
        assertThat(input.toString()).doesNotContain("private-metadata", "apiKey");
        assertThat(objectMapper.readTree(value(context, "langfuse.observation.output"))
                .path(0).path("content").asText()).isEqualTo("最终回复");
    }

    @Test
    void 模型失败未产生响应_记录已有输入_不伪造输出或用量() {
        var context = ChatModelObservationContext.builder().provider("openai").prompt(new Prompt("问题")).build();
        observations.map(context);
        assertThat(value(context, "langfuse.observation.input")).contains("问题");
        assertThat(context.getHighCardinalityKeyValue("langfuse.observation.output")).isNull();
        assertThat(context.getHighCardinalityKeyValue("gen_ai.usage.output_tokens")).isNull();
    }

    @Test
    void 向量和客户端观测_映射专属类型_不采集未经许可的向量正文() {
        var embedding = EmbeddingModelObservationContext.builder().provider("openai")
                .embeddingRequest(new EmbeddingRequest(List.of("文档"), null)).build();
        var client = ChatClientObservationContext.builder().request(mock(ChatClientRequest.class)).build();
        observations.map(embedding);
        assertThat(observations.test("spring.ai.chat.client", client)).isFalse();
        assertThat(value(embedding, "langfuse.observation.type")).isEqualTo("embedding");
        assertThat(value(embedding, "langfuse.observation.input")).contains("文档");
        assertThat(embedding.getHighCardinalityKeyValue("langfuse.observation.output")).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http.server.requests", "spring.security.http.secured.requests", "redis.command",
            "okhttp.requests", "spring.ai.chat.client", "spring.ai.advisor", "call", "stream", "tool_calling"})
    void 普通请求和框架包装_不创建观测(String name) {
        assertThat(observations.test(name, new Observation.Context())).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"answer-conversation", "retrieve-knowledge", "retrieve-report-knowledge",
            "generate-text", "generate-structured", "generate-stream", "test-model-connection"})
    void 核心业务步骤_创建观测(String name) {
        assertThat(observations.test(name, new Observation.Context())).isTrue();
    }

    @Test
    void 实际模型调用_按上下文类型保留() {
        var model = ChatModelObservationContext.builder().provider("openai").prompt(new Prompt("问题")).build();
        var embedding = EmbeddingModelObservationContext.builder().provider("openai")
                .embeddingRequest(new EmbeddingRequest(List.of("资料"), null)).build();
        assertThat(observations.test("gen_ai.client.operation", model)).isTrue();
        assertThat(observations.test("gen_ai.client.operation", embedding)).isTrue();
        embedding.setResponse(new org.springframework.ai.embedding.EmbeddingResponse(List.of(
                new org.springframework.ai.embedding.Embedding(new float[] {0.1f, 0.2f}, 0))));
        observations.map(embedding);
        var result = objectMapper.readTree(value(embedding, "langfuse.observation.output"));
        assertThat(result.path("count").asInt()).isEqualTo(1);
        assertThat(result.path("dimensions").path(0).asInt()).isEqualTo(2);
        assertThat(result.toString()).doesNotContain("0.1", "0.2");
    }

    @Test
    void 实际工具执行_记录参数与结果_失败时不伪造输出() {
        var tool = org.springframework.ai.tool.observation.ToolCallingObservationContext.builder()
                .toolDefinition(mock(org.springframework.ai.tool.definition.ToolDefinition.class))
                .toolCallArguments("{\"query\":\"Java\"}").build();
        assertThat(observations.test("spring.ai.tool", tool)).isTrue();
        observations.map(tool);
        assertThat(value(tool, "langfuse.observation.type")).isEqualTo("tool");
        assertThat(value(tool, "langfuse.observation.input")).contains("Java");
        assertThat(tool.getHighCardinalityKeyValue("langfuse.observation.output")).isNull();
        tool.setToolCallResult("资料");
        observations.map(tool);
        assertThat(value(tool, "langfuse.observation.output")).contains("资料");
    }

    /**
     * 读取必须存在的观测属性，缺少属性时直接暴露断言失败。
     *
     * @param context 待检查的观测上下文
     * @param key 必须存在的属性名称
     * @return 属性值
     */
    private String value(Observation.Context context, String key) {
        assertThat(context.getHighCardinalityKeyValue(key)).as(key).isNotNull();
        return context.getHighCardinalityKeyValue(key).getValue();
    }
}

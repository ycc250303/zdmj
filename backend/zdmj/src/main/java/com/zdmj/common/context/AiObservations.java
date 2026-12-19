package com.zdmj.common.context;

import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.Observation.Context;
import io.micrometer.observation.ObservationFilter;
import io.micrometer.observation.ObservationPredicate;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationContext;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.micrometer.observation.autoconfigure.ObservationHandlerGroup;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.util.Assert;
import tools.jackson.databind.ObjectMapper;

/**
 * 保留 Spring AI 原生模型与工具观测，补充业务关联、提示词版本及 Langfuse 内容映射。
 * 模型参数和用量由 Spring AI 提供；正文默认关闭，开启后统一脱敏和截断。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public final class AiObservations implements ObservationFilter, ObservationPredicate, ObservationHandler<Context> {

    private static final String PROMPT_NAME = "langfuse.observation.prompt.name";
    private static final String PROMPT_VERSION = "langfuse.observation.prompt.version";

    private static final Set<String> BUSINESS_OPERATIONS = Set.of(
            "answer-conversation", "retrieve-knowledge", "retrieve-report-knowledge",
            "generate-text", "generate-structured", "career-agent", "test-model-connection");

    // 共享的键值对
    private static final Set<String> SHARED_KEYS = Set.of(
            "langfuse.user.id",
            "langfuse.session.id",
            "langfuse.trace.name",
            "langfuse.trace.metadata.requestId",
            "langfuse.trace.metadata.feature",
            "langfuse.release",
            "langfuse.environment");

    // 邮箱正则表达式
    private static final Pattern EMAIL = Pattern.compile(
            "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

    // 手机号正则表达式
    private static final Pattern PHONE = Pattern.compile(
            "(?<!\\d)1[3-9]\\d{9}(?!\\d)");

    // 密钥正则表达式
    private static final Pattern SECRET = Pattern.compile(
            "\\b(?:sk|pk)-[A-Za-z0-9_-]{8,}\\b");

    private final ObjectMapper objectMapper;
    private final boolean captureContent;
    private final String environment;
    private final int maxContentChars;

    /**
     * 构造统一的 AI 观测内容处理组件。
     *
     * @param objectMapper 应用统一 JSON 序列化器
     * @param captureContent 是否采集经过处理的模型和业务正文
     * @param environment 当前部署环境
     * @param maxContentChars 单个输入或输出允许保留的最大字符数量
     * @throws IllegalArgumentException 环境为空或内容长度限制不大于零时抛出
     */
    public AiObservations(
            ObjectMapper objectMapper,
            @Value("${app.ai.observability.capture-content:false}")
            boolean captureContent,
            @Value("${app.ai.observability.environment:development}")
            String environment,
            @Value("${app.ai.observability.max-content-chars:20000}")
            int maxContentChars) {
        Assert.hasText(environment, "观测环境不能为空");
        Assert.isTrue(maxContentChars > 0, "观测内容长度限制必须大于零");
        this.objectMapper = objectMapper;
        this.captureContent = captureContent;
        this.environment = environment;
        this.maxContentChars = maxContentChars;
    }

    /**
     * 创建尚未启动的业务观测，由调用方确定父级并管理结束时机。
     *
     * @param registry 应用观测注册器
     * @param name 稳定的业务操作名称
     * @param type Langfuse 观测类型
     * @param actor 已通过业务入口校验的操作者
     * @param input 允许采集的业务输入，不得传入认证信息或客户端配置
     * @return 尚未启动的业务观测
     */
    public Observation create(
            ObservationRegistry registry,
            String name,
            String type,
            CurrentActor actor,
            Object input) {
        Observation observation = Observation.createNotStarted(name, registry)
                .highCardinalityKeyValue("langfuse.observation.type", type)
                .highCardinalityKeyValue(
                        "langfuse.user.id", actor.userId().toString());

        // 1.关联现有业务请求编号，非 HTTP 调用允许没有编号。
        String requestId = MDC.get(TraceIdAccessor.KEY);
        if (requestId != null) {
            observation.highCardinalityKeyValue(
                    "langfuse.trace.metadata.requestId", requestId);
        }

        // 2.根据内容采集配置记录经过处理的输入。
        input(observation.getContext(), input);
        return observation;
    }

    /**
     * 为当前业务观测保存本次模型生成使用的提示词版本，无返回值。
     * @param observation 模型调用所属的业务观测
     * @param name 提示词完整名称
     * @param version 本次实际渲染的版本号
     */
    public void associatePrompt(Observation observation, String name, int version) {
        observation.getContext().put(PROMPT_NAME, name);
        observation.getContext().put(PROMPT_VERSION, Integer.toString(version));
    }

    /**
     * 判断是否允许采集正文，流式调用方据此决定是否累计观测输出，无参数。
     * @return 开启受控正文采集时返回真
     */
    public boolean isCaptureContentEnabled() {
        return captureContent;
    }

    /**
     * 记录流式生成的结束状态和已生成正文，并关闭本次观测，无返回值。
     * @param observation 本次订阅的生成观测
     * @param status Agent 结束状态
     * @param response 已累计的正文，无需记录输出时为空
     */
    public void stopStream(Observation observation, String status, CharSequence response) {
        try {
            observation.highCardinalityKeyValue("langfuse.observation.metadata.status", status);
            if (response != null && !response.isEmpty()) {
                output(observation.getContext(), response.toString());
            }
        } finally {
            observation.stop();
        }
    }

    /**
     * 按内容采集配置记录业务输入。
     *
     * @param context 当前观测上下文
     * @param value 明确允许采集的输入，允许为合法的空值
     */
    public void input(Context context, Object value) {
        writeContent(context, "input", value);
    }

    /**
     * 按内容采集配置记录业务输出。
     *
     * @param context 当前观测上下文
     * @param value 明确允许采集的结果，允许为合法的空值
     */
    public void output(Context context, Object value) {
        writeContent(context, "output", value);
    }

    /**
     * 只创建核心 AI 业务、实际模型调用和实际工具执行的观测。
     *
     * @param name 观测创建时的稳定名称
     * @param context 尚未启动的观测上下文
     * @return 属于核心 AI 步骤时返回 true
     */
    @Override
    public boolean test(String name, Context context) {
        return nativeType(context) != null || (name != null && BUSINESS_OPERATIONS.contains(name));
    }

    /**
     * 将 Spring AI 观测类型映射为 Langfuse 类型，业务观测使用创建时指定的类型。
     * @param context 当前观测上下文
     * @return 框架观测的类型，业务或其他观测返回空值
     */
    private String nativeType(Context context) {
        return switch (context) {
            case ChatModelObservationContext ignored -> "generation";
            case EmbeddingModelObservationContext ignored -> "embedding";
            case ToolCallingObservationContext ignored -> "tool";
            default -> null;
        };
    }

    /**
     * 判断当前上下文是否属于需要维护父级的核心 AI 观测。
     *
     * @param context 即将启动的观测上下文
     * @return 核心 AI 观测返回 true
     */
    @Override
    public boolean supportsContext(Context context) {
        return test(context.getName(), context);
    }

    /**
     * 将父级恢复处理器单独分组，使其在 Spring Boot 的追踪处理器创建调用记录前执行。
     *
     * @return 仅包含 AI 观测处理器的分组
     */
    @Bean
    static ObservationHandlerGroup aiObservationHandlerGroup() {
        return ObservationHandlerGroup.of(AiObservations.class);
    }

    /**
     * 在追踪处理器创建步骤前恢复被框架空操作作用域遮住的业务父级。
     *
     * @param context 即将启动的核心 AI 观测上下文
     */
    @Override
    public void onStart(Context context) {
        if (!(context.getParentObservation() instanceof Observation parent) || !parent.isNoop()) {
            return;
        }
        var scope = ObservationThreadLocalAccessor.getInstance().getObservationRegistry().getCurrentObservationScope();
        while (scope != null && scope.getCurrentObservation().isNoop()) {
            scope = scope.getPreviousObservationScope();
        }
        context.setParentObservation(scope == null ? null : scope.getCurrentObservation());
    }

    /**
     * 工具内的查询向量化与检索共享工具父级，独立检索保留当前观测层级。
     *
     * @param registry 当前检索使用的观测注册器
     * @return 向量化期间使用的作用域，关闭后恢复检索上下文
     */
    public Observation.Scope openEmbeddingScope(ObservationRegistry registry) {
        var retrieval = registry.getCurrentObservation();
        if (retrieval != null && retrieval.getContext().getParentObservation() instanceof Observation tool
                && tool.getContext() instanceof ToolCallingObservationContext) {
            return tool.openScope();
        }
        return Observation.Scope.NOOP;
    }

    /**
     * 在观测结束前补充公共属性及 Spring AI 的模型输入输出。
     *
     * @param context 即将结束的观测上下文
     * @return 已补充 Langfuse 属性的原上下文
     */
    @Override
    public Context map(Context context) {
        // 1.从最近的父级继承公共关联字段，不继承步骤类型和正文。
        var parent = context.getParentObservation();
        while (parent != null) {
            // 2.仅模型生成观测继承最近一次调用的模板，避免在检索和回答间串用版本
            if (context instanceof ChatModelObservationContext
                    && context.getHighCardinalityKeyValue(PROMPT_NAME) == null) {
                String name = parent.getContextView().get(PROMPT_NAME);
                if (name != null) {
                    String version = parent.getContextView().get(PROMPT_VERSION);
                    context.addHighCardinalityKeyValue(KeyValue.of(PROMPT_NAME, name));
                    context.addHighCardinalityKeyValue(KeyValue.of(PROMPT_VERSION, version));
                }
            }
            for (KeyValue value : parent.getContextView().getHighCardinalityKeyValues()) {
                if (SHARED_KEYS.contains(value.getKey())
                        && context.getHighCardinalityKeyValue(value.getKey()) == null) {
                    context.addHighCardinalityKeyValue(value);
                }
            }
            parent = parent.getContextView().getParentObservation();
        }
        context.addHighCardinalityKeyValue(
                KeyValue.of("langfuse.environment", environment));

        // 3.业务观测保持创建时的类型和正文，框架观测只补充 Langfuse 映射。
        String type = nativeType(context);
        if (type == null) {
            return context;
        }
        context.addHighCardinalityKeyValue(KeyValue.of("langfuse.observation.type", type));
        if (context instanceof ChatModelObservationContext model) {
            // 1.供应商缺失用量时框架可能返回全零，不能将它当作已确认的消耗
            var usage = model.getResponse() == null ? null : model.getResponse().getMetadata().getUsage();
            boolean available = usage != null && usage.getTotalTokens() != null && usage.getTotalTokens() > 0;
            context.addHighCardinalityKeyValue(KeyValue.of(
                    "langfuse.observation.metadata.usageAvailable", Boolean.toString(available)));
        }
        if (!captureContent) {
            return context;
        }
        // 4.仅映射框架已产生的输入输出，模型参数和用量保留原生属性。
        if (context instanceof ChatModelObservationContext model) {
            input(context, messages(model.getRequest().getInstructions()));
            // 失败或取消时，框架允许没有最终响应。
            if (model.getResponse() != null) {
                output(context, messages(model.getResponse().getResults()
                        .stream().map(result -> result.getOutput()).toList()));
            }
        } else if (context instanceof EmbeddingModelObservationContext embedding) {
            input(context, embedding.getRequest().getInstructions());
            if (embedding.getResponse() != null) {
                output(context, Map.of(
                        "count", embedding.getResponse().getResults().size(),
                        "dimensions", embedding.getResponse().getResults().stream()
                                .map(result -> result.getOutput().length).toList()));
            }
        } else if (context instanceof ToolCallingObservationContext tool) {
            input(context, tool.getToolCallArguments());
            if (tool.getToolCallResult() != null) {
                output(context, tool.getToolCallResult());
            }
        }
        return context;
    }

    /**
     * 将消息转换为明确的角色、正文及工具调用字段。
     *
     * @param source Spring AI 已构造的有序消息
     * @return 保持原顺序的消息表示，工具结果按调用编号分别展开
     */
    private List<Map<String, Object>> messages(List<? extends Message> source) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Message message : source) {
            // 1.展开工具结果，保留其与模型工具调用的对应关系。
            if (message instanceof ToolResponseMessage tool) {
                for (var response : tool.getResponses()) {
                    result.add(Map.of(
                            "role", "tool",
                            "tool_call_id", response.id(),
                            "content", response.responseData()));
                }
                continue;
            }

            // 2.仅采集消息白名单字段，工具调用没有正文时保持原有 JSON 空值。
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("role", message.getMessageType().getValue());
            String text = message.getText();
            if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
                item.put("content", "".equals(text) ? null : text);
                item.put("tool_calls", assistant.getToolCalls().stream()
                        .map(call -> Map.of(
                                "id", call.id(),
                                "type", call.type(),
                                "function", Map.of(
                                        "name", call.name(),
                                        "arguments", call.arguments())))
                        .toList());
            } else {
                item.put("content", text);
            }
            result.add(item);
        }
        return result;
    }

    /**
     * 序列化允许采集的内容，并执行基础脱敏和显式截断。
     *
     * @param context 当前观测上下文
     * @param field 输入或输出字段名称
     * @param value 允许采集的正文或结果
     */
    private void writeContent(Context context, String field, Object value) {
        if (!captureContent) {
            return;
        }

        // 1.对明确传入的内容执行基础脱敏，序列化错误直接传播。
        String json = objectMapper.writeValueAsString(value);
        json = EMAIL.matcher(json).replaceAll("[邮箱已隐藏]");
        json = PHONE.matcher(json).replaceAll("[手机号已隐藏]");
        json = SECRET.matcher(json).replaceAll("[密钥已隐藏]");

        // 2.超过限制时保留合法 JSON，并明确标记内容已经截断。
        int length = json.codePointCount(0, json.length());
        if (length > maxContentChars) {
            int end = json.offsetByCodePoints(0, maxContentChars);
            json = objectMapper.writeValueAsString(Map.of(
                    "truncated", true,
                    "preview", json.substring(0, end)));
            context.addHighCardinalityKeyValue(KeyValue.of(
                    "langfuse.observation.metadata."
                            + field + "_truncated",
                    "true"));
        }
        context.addHighCardinalityKeyValue(KeyValue.of(
                "langfuse.observation." + field, json));
    }
}

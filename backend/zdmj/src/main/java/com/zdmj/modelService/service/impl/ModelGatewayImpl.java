package com.zdmj.modelService.service.impl;

import org.springframework.ai.template.NoOpTemplateRenderer;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.ChatClient.ChatClientRequestSpec;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiChatModel.ResponseFormat;
import org.springframework.stereotype.Service;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.converter.CompositeResponseTextCleaner;
import org.springframework.ai.converter.WhitespaceCleaner;
import org.springframework.ai.converter.ThinkingTagCleaner;
import org.springframework.ai.converter.MarkdownCodeBlockCleaner;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.util.Assert;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.modelService.api.ModelGateway;
import com.zdmj.modelService.api.ModelRequest;
import com.zdmj.modelService.api.PromptName;
import com.zdmj.modelService.dto.PromptTemplate;
import com.zdmj.modelService.dto.ResolvedModelConfig;
import com.zdmj.modelService.api.PromptService;
import com.zdmj.modelService.service.UserLlmConfigService;
import com.zdmj.modelService.support.ModelClientFactory;
import com.zdmj.common.context.AiObservations;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

/**
 * 按次读取用户模型配置，完成提示词渲染、结构化输出和流式调用。
 */
@Service
public class ModelGatewayImpl implements ModelGateway {

    /**
     * 仅结构化调用附带 JSON Mode。请求 options 与客户端默认项合并。
     * DeepSeek 不支持 json_schema。
     */
    private static final OpenAiChatOptions.Builder JSON_OBJECT_OPTIONS = OpenAiChatOptions.builder()
            .responseFormat(ResponseFormat.builder().type(ResponseFormat.Type.JSON_OBJECT).build());

    private final PromptService promptService;
    private final UserLlmConfigService userLlmConfigService;
    private final ModelClientFactory clients;
    private final ObservationRegistry observationRegistry;
    private final AiObservations aiObservations;
    private final ToolCallingAdvisor toolCallingAdvisor;

    /**
     * 装配模型调用、提示词和业务观测所需组件。
     *
     * @param promptService         提示词加载组件
     * @param userLlmConfigService 用户模型配置服务
     * @param clients              供应商客户端工厂
     * @param observationRegistry  应用观测注册器
     * @param aiObservations       AI 观测内容及公共属性处理组件
     */
    public ModelGatewayImpl(
            PromptService promptService,
            UserLlmConfigService userLlmConfigService,
            ModelClientFactory clients,
            ObservationRegistry observationRegistry,
            AiObservations aiObservations) {
        this.promptService = promptService;
        this.userLlmConfigService = userLlmConfigService;
        this.clients = clients;
        this.observationRegistry = observationRegistry;
        this.aiObservations = aiObservations;
        // 1.复用无请求状态的工具循环，工具异常直接终止回答
        var manager = DefaultToolCallingManager.builder()
                .observationRegistry(observationRegistry)
                .toolExecutionExceptionProcessor(DefaultToolExecutionExceptionProcessor.builder().alwaysThrow(true).build())
                .build();
        this.toolCallingAdvisor = ToolCallingAdvisor.builder().toolCallingManager(manager).build();
    }

    /**
     * 使用当前用户配置生成完整文本。
     *
     * @param actor   当前操作者
     * @param request 包含当前问题、提示词变量和历史消息的模型请求
     * @return 模型返回的完整文本
     * @throws BusinessException 身份缺失或用户模型配置不可用时抛出
     */
    @Override
    public String generate(CurrentActor actor, ModelRequest request) {
        return prepare(actor, request, false, (spec, template) -> {
            Observation observation = generation("generate-text", actor, request, template);
            return observation.observe(() -> {
                String result = spec.call().content();
                aiObservations.output(observation.getContext(), result);
                return result;
            });
        });
    }

    /**
     * 使用当前用户配置生成并解析指定类型的结构化结果。
     *
     * @param actor      当前操作者
     * @param request    模型请求
     * @param outputType 非空的结构化结果类型
     * @param <T>        业务模块要求的结果类型
     * @return 解析后的业务结果对象
     * @throws IllegalArgumentException 结果类型为空时抛出
     * @throws IllegalStateException    解析结果为空时抛出
     */
    @Override
    public <T> T generateStructured(CurrentActor actor, ModelRequest request, Class<T> outputType) {
        if (outputType == null) {
            throw new IllegalArgumentException("结构化结果类型不能为空");
        }
        return prepare(actor, request, true, (spec, template) -> {
            Observation observation = generation("generate-structured", actor, request, template);
            return observation.observe(() -> {
                T result = invokeStructured(spec, outputType);
                aiObservations.output(observation.getContext(), result);
                return result;
            });
        });
    }

    /**
     * 按用户配置流式生成回答，模型可在本轮按需调用指定工具。
     *
     * @param actor   当前操作者
     * @param request 当前问题、提示词变量和历史消息
     * @param tools   本轮可使用的工具回调，无工具时省略
     * @return 支持下游取消的增量文本流
     */
    @Override
    public Flux<String> stream(CurrentActor actor, ModelRequest request, ToolCallback... tools) {
        return prepare(actor, request, false, (spec, template) ->
                streamPreparedResponse(spec, actor, request, template, tools));
    }

    /**
     * 按订阅关联本轮工具和模型观测，并在取消或结束时记录已生成的内容。
     *
     * @param spec 当前模型请求
     * @param actor 当前操作者
     * @param request 当前模型输入
     * @param template 本次实际使用的提示词
     * @param tools 本轮可使用的工具回调
     * @return 支持下游取消的增量文本流
     */
    private Flux<String> streamPreparedResponse(ChatClientRequestSpec spec, CurrentActor actor,
            ModelRequest request, PromptTemplate template, ToolCallback[] tools) {
        return Flux.deferContextual(context -> {
            // 1.每次订阅独立关联当前会话和本次准备的提示词版本
            Observation parent = context.getOrDefault(
                    ObservationThreadLocalAccessor.KEY,
                    observationRegistry.getCurrentObservation());
            Observation observation = generation("generate-stream", actor, request, template)
                    .parentObservation(parent);
            observation.start();

            StringBuilder output = aiObservations.isCaptureContentEnabled() ? new StringBuilder() : null;

            return Flux.defer(() -> {
                        if (tools.length == 0) {
                            return spec.stream().content();
                        }
                        // 2.仅给本次订阅的工具循环绑定生成观测，避免修改共享请求
                        return spec.mutate().defaultTools((Object[]) tools).defaultAdvisors(toolCallingAdvisor)
                                .defaultToolContext(Map.of(AiObservations.TOOL_PARENT, observation))
                                .build().prompt().stream().content();
                    })
                    .doOnNext(chunk -> {
                        if (output != null) {
                            output.append(chunk);
                        }
                    })
                    .doOnError(observation::error)
                    .doFinally(signal -> {
                        try {
                            // 3.记录结束状态，保留完成回复或实际生成的部分内容。
                            observation.highCardinalityKeyValue(
                                    "langfuse.observation.metadata.status",
                                    signal.name());

                            // 4.记录输出结果
                            if (output != null && (signal == SignalType.ON_COMPLETE || !output.isEmpty())) {
                                aiObservations.output(observation.getContext(), output.toString());
                            }
                        } finally {
                            observation.stop();
                        }
                    })
                    .contextWrite(current -> current.put(ObservationThreadLocalAccessor.KEY, observation)
                            .put(AiObservations.TOOL_PARENT, observation));
        });
    }

    /**
     * 根据当前用户的最新配置创建本轮对话模型，复用工厂管理的网络资源。
     *
     * @param actor 当前操作者，配置读取范围由其用户编号限定
     * @return 本轮独立使用的对话模型
     * @throws BusinessException 用户未登录或模型配置不可用
     */
    @Override
    public ChatModel getChatModel(CurrentActor actor) {
        requireActor(actor);
        ResolvedModelConfig resolved = userLlmConfigService.findConfig(actor)
                .orElseThrow(() -> new BusinessException(ErrorCode.USER_LLM_NOT_CONFIGURED));
        return clients.buildUserModel(resolved.model(), resolved.apiKey());
    }

    /**
     * 为当前用户本次调用创建模型客户端。
     *
     * @param actor 当前操作者，配置读取范围由其用户编号限定
     * @return 使用本次读取配置、未装配默认会话记忆的客户端
     * @throws BusinessException 尚未配置模型或已有配置不可用时抛出
     */
    protected ChatClient userChatClient(CurrentActor actor) {
        return ChatClient.builder(getChatModel(actor), observationRegistry, null, null).build();
    }

    /**
     * 创建关联本次提示词版本的业务观测。
     * @param operation 生成操作名称
     * @param actor 当前操作者
     * @param request 当前模型输入
     * @param template 本次实际使用的提示词
     * @return 尚未启动的业务观测
     */
    private Observation generation(String operation, CurrentActor actor, ModelRequest request, PromptTemplate template) {
        Observation observation = aiObservations.create(observationRegistry, operation, "chain", actor, request.message());
        aiObservations.associatePrompt(observation, template.name(), template.version());
        return observation;
    }

    /**
     * 校验身份和模型配置，统一准备请求并把同一份提示词交给对应的调用入口。
     * @param actor 当前操作者
     * @param request 本次输入
     * @param structured 是否要求结构化输出
     * @param action 使用已装配请求与提示词的生成操作
     * @param <T> 调用结果类型
     * @return 完整文本、结构化对象或待订阅的文本流
     */
    private <T> T prepare(CurrentActor actor, ModelRequest request, boolean structured,
            BiFunction<ChatClientRequestSpec, PromptTemplate, T> action) {
        // 1.身份和模型配置校验通过后再读取提示词
        Objects.requireNonNull(request, "模型输入不能为空");
        ChatClient client = userChatClient(actor);
        PromptTemplate template = promptService.render(request);
        ChatClientRequestSpec spec = client.prompt();
        // 2.将模板作为已渲染正文传入，避免再次解析 JSON 或用户输入中的大括号
        spec.templateRenderer(new NoOpTemplateRenderer());
        spec.system(template.system());
        // 3.历史按原顺序传入，Chat 模板已包含本轮输入
        spec.messages(request.history().stream().map(message -> switch (message.role()) {
            case USER -> (Message) new UserMessage(message.content());
            case ASSISTANT -> new AssistantMessage(message.content());
        }).toList());
        spec.user(template.userMessage() == null ? request.message() : template.userMessage());

        // 4.对话和短文本任务单独设置上限，其余业务使用常规生成参数
        var options = structured ? JSON_OBJECT_OPTIONS.clone() : OpenAiChatOptions.builder();
        spec.options(switch (PromptName.fromKey(template.name())) {
            case JOB_DETECT, KNOWLEDGEBASE_QUERY_REWRITE -> options.temperature(0.0).maxTokens(1024);
            case SYSTEM -> options.temperature(0.3).maxTokens(4096);
            default -> options.temperature(0.3).maxTokens(8192);
        });
        return action.apply(spec, template);
    }

    /**
     * 解析要求返回 JSON 对象的结构化结果。
     * @param spec 已准备的模型请求
     * @param outputType 目标类型
     * @param <T> 业务结果类型
     * @return 非空的解析结果
     */
    private <T> T invokeStructured(ChatClientRequestSpec spec, Class<T> outputType) {
        T parsed = spec.call()
                .entity(new BeanOutputConverter<>(
                        outputType,
                        null,
                        new CompositeResponseTextCleaner(
                                ModelGatewayImpl::cleanStructuredText,
                                new WhitespaceCleaner(),
                                new ThinkingTagCleaner(),
                                new MarkdownCodeBlockCleaner(),
                                new WhitespaceCleaner())));
        if (parsed == null) {
            throw new IllegalStateException("结构化输出解析结果为空");
        }
        return parsed;
    }

    /**
     * 校验结构化响应，并提取去除首尾 Markdown 代码围栏后的文本正文。
     *
     * @param text 模型返回的原始文本，不能为空或空白
     * @return 去除首尾空白及代码围栏后的正文
     * @throws IllegalArgumentException 模型响应为空或空白时抛出
     */
    private static String cleanStructuredText(String text) {
        Assert.hasText(text, "模型结构化响应不能为空");
        // 1.去除首尾空白，并移除单行或多行正文前的代码围栏。
        String trimmed = text.trim();
        if (trimmed.startsWith("```json")) {
            trimmed = trimmed.substring(7).trim();
        } else if (trimmed.startsWith("```")) {
            trimmed = trimmed.substring(3).trim();
        }
        // 2.移除正文后的代码围栏，保留 JSON 正文供后续解析。
        if (trimmed.endsWith("```")) {
            trimmed = trimmed.substring(0, trimmed.length() - 3).trim();
        }
        return trimmed;
    }

    /**
     * 校验模型调用具有明确的当前用户身份。
     *
     * @param actor 当前操作者，用户编号由 CurrentActor 构造时保证合法
     * @throws BusinessException 操作者缺失时抛出用户未登录异常
     */
    private static void requireActor(CurrentActor actor) {
        if (actor == null) {
            throw new BusinessException(ErrorCode.USER_NOT_LOGIN);
        }
    }
}

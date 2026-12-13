package com.zdmj.llmService.service.impl;

import java.util.Map;
import java.util.Objects;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.client.ChatClient.ChatClientRequestSpec;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiChatModel.ResponseFormat;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.converter.CompositeResponseTextCleaner;
import org.springframework.ai.converter.WhitespaceCleaner;
import org.springframework.ai.converter.ThinkingTagCleaner;
import org.springframework.ai.converter.MarkdownCodeBlockCleaner;
import org.springframework.util.Assert;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.prompt.PromptLoader;
import com.zdmj.llmService.api.ModelGateway;
import com.zdmj.llmService.api.ModelRequest;
import com.zdmj.llmService.dto.ResolvedModelConfig;
import com.zdmj.llmService.service.UserLlmConfigService;
import com.zdmj.llmService.support.ModelClientFactory;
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

    private final PromptLoader promptLoader;
    private final UserLlmConfigService userLlmConfigService;
    private final ModelClientFactory clients;
    private final ObservationRegistry observationRegistry;
    private final AiObservations aiObservations;

    /**
     * 装配模型调用、提示词和业务观测所需组件。
     *
     * @param promptLoader         提示词加载组件
     * @param userLlmConfigService 用户模型配置服务
     * @param clients              供应商客户端工厂
     * @param observationRegistry  应用观测注册器
     * @param aiObservations       AI 观测内容及公共属性处理组件
     */
    public ModelGatewayImpl(
            PromptLoader promptLoader,
            UserLlmConfigService userLlmConfigService,
            ModelClientFactory clients,
            ObservationRegistry observationRegistry,
            AiObservations aiObservations) {
        this.promptLoader = promptLoader;
        this.userLlmConfigService = userLlmConfigService;
        this.clients = clients;
        this.observationRegistry = observationRegistry;
        this.aiObservations = aiObservations;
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
        // 1.校验本次同步调用的身份并准备模型请求
        requireActor(actor);
        ChatClientRequestSpec spec = prepare(actor, request);
        // 2.创建业务观测
        Observation observation = aiObservations.create(
                observationRegistry,
                "generate-text",
                "chain",
                actor,
                request.message());
        return observation.observe(() -> {
            // 1.调用模型，取得完整回答
            String result = spec.user(request.message()).call().content();
            // 2.将回答写入当前业务观测
            aiObservations.output(observation.getContext(), result);
            // 3.将同一份回答返回给调用方
            return result;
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
        // 1.校验本次同步调用的身份并准备模型请求
        requireActor(actor);
        ChatClientRequestSpec spec = prepare(actor, request);
        // 2.创建业务观测
        Observation observation = aiObservations.create(
                observationRegistry,
                "generate-structured",
                "chain",
                actor,
                request.message());
        return observation.observe(() -> {
            T result = invokeStructured(spec, request.message(), outputType);
            aiObservations.output(observation.getContext(), result);
            return result;
        });
    }

    /**
     * 通过项目级 Agent 执行当前用户的流式对话。
     *
     * @param actor   当前操作者
     * @param request 当前问题、提示词变量、历史消息及历史完成情况
     * @return 支持下游取消的增量文本流
     */
    @Override
    public Flux<String> stream(CurrentActor actor, ModelRequest request) {
        // 1.校验流式调用身份，再读取当前用户的模型配置
        requireActor(actor);
        ChatClientRequestSpec spec = prepare(actor, request).user(request.message());

        return Flux.deferContextual(context -> {
            // 2.关联当前会话观测，建立本次订阅的生成观测。
            Observation parent = context.getOrDefault(
                    ObservationThreadLocalAccessor.KEY,
                    observationRegistry.getCurrentObservation());

            // 3.创建观测
            Observation observation = aiObservations.create(
                    observationRegistry,
                    "generate-stream",
                    "chain",
                    actor,
                    request.message())
                    .parentObservation(parent)
                    .start();

            // 4.订阅后调用模型，独立累计本次实际发出的回复。
            StringBuilder output = new StringBuilder();

            return Flux.defer(() -> spec.stream().content())
                    .doOnNext(output::append)
                    .doOnError(observation::error)
                    .doFinally(signal -> {
                        try {
                            // 4.记录结束状态，保留完成回复或实际生成的部分内容。
                            observation.highCardinalityKeyValue(
                                    "langfuse.observation.metadata.status",
                                    signal.name());

                            // 5.记录输出结果
                            if (signal == SignalType.ON_COMPLETE || !output.isEmpty()) {
                                aiObservations.output(observation.getContext(), output.toString());
                            }
                        } finally {
                            observation.stop();
                        }
                    })
                    .contextWrite(current -> current.put(ObservationThreadLocalAccessor.KEY, observation));
        });
    }

    /**
     * 为当前用户本次调用创建模型客户端。
     *
     * @param actor 当前操作者，配置读取范围由其用户编号限定
     * @return 使用本次读取配置、未装配默认会话记忆的客户端
     * @throws BusinessException 尚未配置模型或已有配置不可用时抛出
     */
    protected ChatClient userChatClient(CurrentActor actor) {
        // 1.每次调用读取并解密用户配置，保证后续独立调用能够读取已提交的新配置。
        ResolvedModelConfig resolved = userLlmConfigService.findConfig(actor)
                .orElseThrow(() -> new BusinessException(ErrorCode.USER_LLM_NOT_CONFIGURED));
        // 2.本次客户端固定使用已解析的模型与密钥，网络资源由工厂共享管理。
        return ChatClient.builder(
                clients.buildUserModel(resolved.model(), resolved.apiKey()),
                observationRegistry,
                null,
                null)
                .build();
    }

    /**
     * 为文本、结构化和流式生成准备统一的消息上下文。
     *
     * @param actor   已由调用入口检查的当前操作者，用于选择用户模型配置
     * @param request 包含提示词、历史消息及完成情况说明的模型输入
     * @return 已设置系统消息和历史消息、尚未追加当前问题的请求
     * @throws NullPointerException 模型输入为空时抛出
     * @throws BusinessException    用户模型配置不可用时抛出
     */
    private ChatClientRequestSpec prepare(CurrentActor actor, ModelRequest request) {
        // 1.校验模型请求，再创建使用本次用户配置的请求。
        Objects.requireNonNull(request, "模型输入不能为空");
        ChatClientRequestSpec spec = userChatClient(actor).prompt();
        // 2.加载业务提示词并替换变量，未指定提示词时允许仅提供历史状态说明。
        String system = StringUtils.hasText(request.promptName())
                ? renderPlaceholders(promptLoader.load(request.promptName()), request.promptVars())
                : "";
        // 3.将未完成历史回复的状态追加到系统消息，帮助模型继续处理已有内容。
        if (StringUtils.hasText(request.historyNotice())) {
            system += "\n\n【历史回复完成情况】\n" + request.historyNotice();
        }
        if (StringUtils.hasText(system)) {
            spec.system(system);
        }
        // 4.按原顺序转换历史角色，当前问题由各生成入口单独追加一次。
        spec.messages(request.history().stream().map(message -> switch (message.role()) {
            case USER -> (Message) new UserMessage(message.content());
            case ASSISTANT -> new AssistantMessage(message.content());
        }).toList());
        return spec;
    }

    /**
     * 执行要求返回 JSON 对象的模型调用，并解析为业务结果。
     *
     * @param spec        已准备系统消息、历史消息和用户模型配置的请求
     * @param userMessage 当前问题，允许为空，此时仅发送结构化输出要求
     * @param outputType  已校验为非空的结果类型
     * @param <T>         结构化结果类型
     * @return 非空的解析结果，转换异常直接向调用方传播
     * @throws IllegalStateException 模型结果解析为空时抛出
     */
    private <T> T invokeStructured(ChatClientRequestSpec spec, String userMessage, Class<T> outputType) {
        // 1.在当前问题中明确 JSON 输出要求，并为本次请求复制结构化选项。
        String payload = (userMessage == null ? "" : userMessage)
                + "\n\n请输出 JSON 对象（无 Markdown、无前后说明）。";
        T parsed = spec.options(JSON_OBJECT_OPTIONS.clone())
                .user(payload)
                .call()
                .entity(new BeanOutputConverter<>(
                        outputType,
                        null,
                        new CompositeResponseTextCleaner(
                                ModelGatewayImpl::cleanStructuredText,
                                new WhitespaceCleaner(),
                                new ThinkingTagCleaner(),
                                new MarkdownCodeBlockCleaner(),
                                new WhitespaceCleaner())));
        // 2.拒绝空解析结果，避免业务模块把缺失输出当作生成成功。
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

    /**
     * 用业务变量渲染提示词，支持 {@code ${key}} 与 {@code {key}} 两种占位符。
     *
     * @param template  提示词原文，允许为空或空白
     * @param variables 待替换的变量，允许为空；空白变量名不参与替换，空值替换为空字符串
     * @return 仅替换已声明变量后的提示词，没有可替换变量时保留原文
     */
    static String renderPlaceholders(String template, Map<String, Object> variables) {
        if (!StringUtils.hasText(template) || variables == null || variables.isEmpty()) {
            return template;
        }
        String rendered = template;
        for (Map.Entry<String, Object> entry : variables.entrySet()) {
            String key = entry.getKey();
            if (!StringUtils.hasText(key)) {
                continue;
            }
            String value = entry.getValue() == null ? "" : String.valueOf(entry.getValue());
            rendered = rendered.replace("${" + key + "}", value);
            rendered = rendered.replace("{" + key + "}", value);
        }
        return rendered;
    }

}

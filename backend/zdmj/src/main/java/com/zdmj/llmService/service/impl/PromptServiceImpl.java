package com.zdmj.llmService.service.impl;

import com.zdmj.llmService.api.ModelRequest;
import com.zdmj.llmService.api.PromptName;
import com.zdmj.llmService.dto.PromptTemplate;
import com.zdmj.llmService.service.PromptService;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.Assert;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/** 从 Langfuse 加载生产模板，校验版本与消息结构，按本次请求渲染系统和用户消息。 */
@Service
public class PromptServiceImpl implements PromptService {

    private static final Duration TTL = Duration.ofSeconds(60);
    private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*([a-zA-Z][a-zA-Z0-9_]*)\\s*}}");
    private final ConcurrentMap<String, Map.Entry<Instant, PromptTemplate>> cache = new ConcurrentHashMap<>();
    private final RestClient client;
    private final Clock clock;

    /**
     * 创建项目提示词客户端，禁止重定向转发认证信息。
     * @param baseUrl Langfuse 服务根地址
     * @param publicKey 项目公钥
     * @param secretKey 项目密钥
     * @param clock 应用时钟
     */
    public PromptServiceImpl(@Value("${app.ai.prompts.base-url}") String baseUrl,
            @Value("${app.ai.prompts.public-key}") String publicKey,
            @Value("${app.ai.prompts.secret-key}") String secretKey, Clock clock) {
        Assert.hasText(publicKey, "缺少 Langfuse 项目公钥");
        Assert.hasText(secretKey, "缺少 Langfuse 项目密钥");
        URI endpoint = URI.create(baseUrl);
        Assert.isTrue(endpoint.getHost() != null && ("https".equals(endpoint.getScheme())
                || "http".equals(endpoint.getScheme()) && "127.0.0.1".equals(endpoint.getHost())),
                "Langfuse 需要 HTTPS 服务地址或本机测试地址");
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(Duration.ofSeconds(10));
        client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory)
                .defaultHeaders(headers -> headers.setBasicAuth(publicKey, secretKey))
                .build();
        this.clock = clock;
    }

    /**
     * 在同名模板到期时合并并发加载，读取失败直接终止调用。
     * @param request 含业务数据和模板名称的请求
     * @return 仅用于当前请求的提示词及其版本
     */
    @Override
    public PromptTemplate render(ModelRequest request) {
        String name = request.promptName();
        // 1.只缓存 production 标签的原始模板，成功加载后开始计时
        PromptTemplate template = cache.compute(name, (key, cached) -> {
            if (cached != null && clock.instant().isBefore(cached.getKey())) {
                return cached;
            }
            PromptTemplate loaded = load(key);
            return Map.entry(clock.instant().plus(TTL), loaded);
        }).getValue();

        // 2.分别渲染角色消息，用户变量不会写回缓存
        return new PromptTemplate(name, template.version(), renderText(template.system(), request),
                template.userMessage() == null ? null : renderText(template.userMessage(), request));
    }

    /**
     * 校验线上版本。Chat 业务模板使用一条系统消息和一条用户消息。
     * @param name 模板名称，包含目录时作为单个路径参数编码
     * @return 未填入业务数据的模板
     */
    private PromptTemplate load(String name) {
        PromptName business = PromptName.fromKey(name);
        JsonNode response = client.get().uri("/api/public/v2/prompts/{name}?label=production", name)
                .retrieve().body(JsonNode.class);
        Assert.state(response != null && name.equals(response.path("name").asString())
                && response.path("version").isIntegralNumber() && response.path("version").canConvertToInt()
                && response.path("version").asInt() > 0, "Langfuse 提示词名称或版本非法");
        JsonNode prompt = response.path("prompt");
        String system;
        String userMessage = null;
        if (business.isText()) {
            Assert.state("text".equals(response.path("type").asString()), "对话需要 Text 模板");
            system = content(prompt);
            if (business == PromptName.KNOWLEDGEBASE_RAG_SYSTEM) {
                Assert.state(VARIABLE.matcher(system).results().anyMatch(match -> "context".equals(match.group(1))),
                        "知识增强模板缺少 context 变量");
            }
        } else {
            Assert.state("chat".equals(response.path("type").asString()) && prompt.isArray() && prompt.size() == 2
                    && "system".equals(prompt.get(0).path("role").asString())
                    && "user".equals(prompt.get(1).path("role").asString()), "Chat 模板必须依次包含 system 和 user 消息");
            system = content(prompt.get(0).path("content"));
            userMessage = content(prompt.get(1).path("content"));
            Assert.state(VARIABLE.matcher(userMessage).results().filter(match -> "message".equals(match.group(1))).count() == 1,
                    "Chat 用户消息必须包含一次 message");
        }
        return new PromptTemplate(name, response.path("version").asInt(), system, userMessage);
    }

    /**
     * 校验模板正文及变量语法，保留 JSON 示例中的单大括号。
     * @param node Langfuse 返回的消息正文
     * @return 非空模板
     */
    private static String content(JsonNode node) {
        Assert.state(node.isString() && !node.asString().isBlank(), "提示词正文不能为空");
        String text = node.asString();
        Assert.state(!VARIABLE.matcher(text).replaceAll("").contains("{{"), "提示词变量语法非法");
        return text;
    }

    /**
     * 单次替换模板中的变量，保留输入包含的占位符和特殊字符。
     * @param text 原始模板
     * @param request 当前用户消息与业务变量
     * @return 本轮模型消息正文
     */
    private static String renderText(String text, ModelRequest request) {
        return VARIABLE.matcher(text).replaceAll(match -> {
            String key = match.group(1);
            Object value = "message".equals(key) ? request.message()
                    : request.promptVars() == null ? null : request.promptVars().get(key);
            Assert.state(value != null, "提示词 " + request.promptName() + " 缺少变量 " + key);
            return Matcher.quoteReplacement(value.toString());
        });
    }
}

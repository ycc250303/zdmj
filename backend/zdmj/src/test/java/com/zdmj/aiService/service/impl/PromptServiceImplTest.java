package com.zdmj.aiService.service.impl;

import com.sun.net.httpserver.HttpServer;
import com.zdmj.modelService.api.ModelRequest;
import com.zdmj.modelService.api.PromptSpec;
import com.zdmj.modelService.service.impl.PromptServiceImpl;
import com.zdmj.testsupport.MutableClock;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 用本机 HTTP 服务验证生产版本读取、缓存更新、用户数据隔离和错误传播。 */
class PromptServiceImplTest {

    private final MutableClock clock = new MutableClock(ZoneOffset.UTC);
    private final AtomicInteger reads = new AtomicInteger();
    private final ObjectMapper json = new ObjectMapper();
    private HttpServer server;
    private PromptServiceImpl service;
    private volatile int status = 200;
    private volatile String path;
    private volatile String auth;
    private volatile Map<String, Object> response;

    @BeforeEach
    void start() throws Exception {
        clock.setInstant(Instant.EPOCH);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/public/v2/prompts/", exchange -> {
            try (exchange) {
                reads.incrementAndGet();
                path = exchange.getRequestURI().toASCIIString();
                auth = exchange.getRequestHeaders().getFirst("Authorization");
                byte[] bytes = json.writeValueAsString(response).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        service = new PromptServiceImpl("http://127.0.0.1:" + server.getAddress().getPort(), "pk", "sk", clock);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void 新旧系统模板按标签独立加载和缓存() {
        response = text(4, "资料 {{context}}");
        var request = new ModelRequest("问", PromptSpec.of("system", Map.of("context", "资料正文")));
        assertThat(service.render(request).system()).isEqualTo("资料 资料正文");
        response = text(5, "按需调用工具");
        assertThat(service.getAgentSystemPrompt().system()).isEqualTo("按需调用工具");
        assertThat(path).isEqualTo("/api/public/v2/prompts/system?label=agent");
        assertThat(service.render(request).version()).isEqualTo(4);
        assertThat(service.getAgentSystemPrompt().version()).isEqualTo(5);
        assertThat(reads.get()).isEqualTo(2);
        clock.setInstant(Instant.EPOCH.plusSeconds(60));
        response = text(6, "{{context}}");
        assertThatThrownBy(service::getAgentSystemPrompt).hasMessageContaining("待填充变量");
    }

    @Test
    void 无配置的模板支持更新和回滚且不缓存渲染后的数据() throws Exception {
        String name = "system";
        response = text(1, "资料 {{context}}");
        String privateData = "$1\\文档 {{message}}";
        var result = service.render(new ModelRequest("问题", PromptSpec.of(name, Map.of("context", privateData))));
        assertThat(result.system()).isEqualTo("资料 " + privateData);
        assertThat(result.userMessage()).isNull();
        assertThat(result.version()).isOne();
        assertThat(auth).isEqualTo("Basic cGs6c2s=");
        assertThat(path).isEqualTo("/api/public/v2/prompts/system?label=production");
        response = text(2, "新资料 {{context}}");
        clock.setInstant(Instant.EPOCH.plusSeconds(59));
        var next = new ModelRequest("问题", PromptSpec.of(name, Map.of("context", "乙")));
        assertThat(service.render(next).system()).isEqualTo("资料 乙");
        assertThat(reads.get()).isOne();
        clock.setInstant(Instant.EPOCH.plusSeconds(60));
        try (var pool = Executors.newFixedThreadPool(8)) {
            var calls = IntStream.range(0, 16).mapToObj(i -> pool.submit(() -> service.render(next))).toList();
            for (var call : calls) {
                var fresh = call.get(5, TimeUnit.SECONDS);
                assertThat(fresh.version()).isEqualTo(2);
                assertThat(fresh.system()).isEqualTo("新资料 乙");
            }
        }
        assertThat(reads.get()).isEqualTo(2);
        clock.setInstant(Instant.EPOCH.plusSeconds(120));
        response = text(1, "资料 {{context}}");
        assertThat(service.render(next).version()).isOne();
    }

    @Test
    void 忽略远端生成参数且目录只编码一次并分别渲染聊天消息() {
        String name = "career-report/generate";
        response = Map.of("name", name, "version", 5, "type", "chat",
                "config", Map.of("temperature", "ignored", "max_tokens", 0),
                "prompt", List.of(Map.of("role", "system", "content", "日期 {{currentDate}}，示例 {\"a\":1}"),
                        Map.of("role", "user", "content", "{{ currentDate }} 报告：{{message}}")));
        assertThatThrownBy(() -> service.render(new ModelRequest("输入", PromptSpec.of(name))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("currentDate");
        var result = service.render(new ModelRequest("原始{{currentDate}}", PromptSpec.of(name, Map.of("currentDate", "今天"))));
        assertThat(result.system()).isEqualTo("日期 今天，示例 {\"a\":1}");
        assertThat(result.userMessage()).isEqualTo("今天 报告：原始{{currentDate}}");
        assertThat(path).isEqualTo("/api/public/v2/prompts/career-report%2Fgenerate?label=production");
    }

    @Test
    void 查询改写从本轮消息取值且只允许一个输入占位符() {
        String name = "knowledgebase-query-rewrite";
        var request = new ModelRequest("Java {{message}}", PromptSpec.of(name));
        for (String user : List.of("{{question}}", "{{message}} {{message}}")) {
            response = rewrite(user);
            assertThatThrownBy(() -> service.render(request)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("message");
        }
        response = rewrite("改写：{{message}}");
        assertThat(service.render(request).userMessage()).isEqualTo("改写：Java {{message}}");
    }

    private Map<String, Object> rewrite(String user) {
        return Map.of("name", "knowledgebase-query-rewrite", "version", 2, "type", "chat", "prompt",
                List.of(Map.of("role", "system", "content", "查询改写"), Map.of("role", "user", "content", user)));
    }

    @Test
    void 到期加载失败立即报错且不返回旧版本() {
        var request = new ModelRequest("问", PromptSpec.of("system", Map.of("context", "内容")));
        response = text(1, "{{context}}");
        service.render(request);
        clock.setInstant(Instant.EPOCH.plusSeconds(60));
        status = 503;
        assertThatThrownBy(() -> service.render(request)).isInstanceOf(RestClientResponseException.class);
        status = 200;
        response = text(2, "{{context}}");
        assertThat(service.render(request).version()).isEqualTo(2);
        assertThat(reads.get()).isEqualTo(3);
    }

    @Test
    void 拒绝无效版本错误类型和无效正文() {
        var request = new ModelRequest("问", PromptSpec.of("system", Map.of("context", "资料")));
        response = text(0, "{{context}}");
        assertThatThrownBy(() -> service.render(request)).isInstanceOf(IllegalStateException.class).hasMessageContaining("版本");
        response = text(1, "遗漏知识变量");
        assertThatThrownBy(() -> service.render(request)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("context");
        response = text(1, "");
        assertThatThrownBy(() -> service.render(request)).isInstanceOf(IllegalStateException.class);
        response = Map.of("name", request.prompt().name(), "version", 1, "type", "chat",
                "prompt", List.of());
        assertThatThrownBy(() -> service.render(request)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 统一模板接受空资料且拒绝缺少资料变量的请求() {
        response = text(1, "知识库内容 <context>{{context}}</context>");
        var empty = new ModelRequest("问", PromptSpec.of("system", Map.of("context", "")));
        assertThat(service.render(empty).system()).isEqualTo("知识库内容 <context></context>");
        assertThatThrownBy(() -> service.render(new ModelRequest("问", PromptSpec.of("system"))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("缺少变量 context");
        var withData = new ModelRequest("问", PromptSpec.of("system", Map.of("context", "项目资料")));
        assertThat(service.render(withData).system()).contains("项目资料");
        assertThat(service.render(empty).system()).doesNotContain("项目资料");
        assertThat(reads.get()).isOne();
    }

    private Map<String, Object> text(int version, String prompt) {
        return Map.of("name", "system", "version", version, "type", "text", "prompt", prompt);
    }
}

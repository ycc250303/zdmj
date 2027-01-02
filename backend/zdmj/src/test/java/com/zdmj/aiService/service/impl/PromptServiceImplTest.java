package com.zdmj.aiService.service.impl;

import com.sun.net.httpserver.HttpServer;
import com.zdmj.modelService.dto.ModelRequest;
import com.zdmj.modelService.dto.PromptSpec;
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
    void Agent模板使用专属标签且禁止未填充变量() {
        response = text(5, "按需调用工具");
        assertThat(service.getAgentSystemPrompt().system()).isEqualTo("按需调用工具");
        assertThat(path).isEqualTo("/api/public/v2/prompts/system?label=agent");
        assertThat(auth).isEqualTo("Basic cGs6c2s=");
        assertThat(service.getAgentSystemPrompt().version()).isEqualTo(5);
        assertThat(reads.get()).isOne();
        clock.setInstant(Instant.EPOCH.plusSeconds(60));
        response = text(6, "{{context}}");
        assertThatThrownBy(service::getAgentSystemPrompt).hasMessageContaining("待填充变量");
    }

    @Test
    void 缓存到期时合并并发加载并允许回滚版本() throws Exception {
        response = text(1, "初始指令");
        assertThat(service.getAgentSystemPrompt().version()).isOne();
        response = text(2, "新指令");
        clock.setInstant(Instant.EPOCH.plusSeconds(59));
        assertThat(service.getAgentSystemPrompt().system()).isEqualTo("初始指令");
        clock.setInstant(Instant.EPOCH.plusSeconds(60));
        try (var pool = Executors.newFixedThreadPool(8)) {
            var calls = IntStream.range(0, 16).mapToObj(i -> pool.submit(service::getAgentSystemPrompt)).toList();
            for (var call : calls) {
                var fresh = call.get(5, TimeUnit.SECONDS);
                assertThat(fresh.version()).isEqualTo(2);
                assertThat(fresh.system()).isEqualTo("新指令");
            }
        }
        assertThat(reads.get()).isEqualTo(2);
        clock.setInstant(Instant.EPOCH.plusSeconds(120));
        response = text(1, "初始指令");
        assertThat(service.getAgentSystemPrompt().version()).isOne();
    }

    @Test
    void 忽略远端生成参数且目录只编码一次并分别渲染聊天消息() {
        String name = "career-report/generate";
        response = Map.of("name", name, "version", 5, "type", "chat",
                "config", Map.of("temperature", "ignored", "max_tokens", 0),
                "prompt", List.of(Map.of("role", "system", "content", "日期 {{currentDate}}，示例 {\"a\":1}"),
                        Map.of("role", "user", "content", "{{ currentDate }} 报告：{{message}}")));
        assertThatThrownBy(() -> service.render(new ModelRequest("输入", new PromptSpec(name))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("currentDate");
        var result = service.render(new ModelRequest("原始{{currentDate}}", new PromptSpec(name, Map.of("currentDate", "今天"))));
        assertThat(result.system()).isEqualTo("日期 今天，示例 {\"a\":1}");
        assertThat(result.userMessage()).isEqualTo("今天 报告：原始{{currentDate}}");
        assertThat(path).isEqualTo("/api/public/v2/prompts/career-report%2Fgenerate?label=production");
    }

    @Test
    void 查询改写从本轮消息取值且只允许一个输入占位符() {
        String name = "knowledgebase-query-rewrite";
        var request = new ModelRequest("Java {{message}}", new PromptSpec(name));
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
        response = text(1, "指令");
        service.getAgentSystemPrompt();
        clock.setInstant(Instant.EPOCH.plusSeconds(60));
        status = 503;
        assertThatThrownBy(service::getAgentSystemPrompt).isInstanceOf(RestClientResponseException.class);
        status = 200;
        response = text(2, "指令");
        assertThat(service.getAgentSystemPrompt().version()).isEqualTo(2);
        assertThat(reads.get()).isEqualTo(3);
    }

    @Test
    void 拒绝无效版本错误类型和无效正文() {
        response = text(0, "指令");
        assertThatThrownBy(service::getAgentSystemPrompt).isInstanceOf(IllegalStateException.class).hasMessageContaining("版本");
        response = text(1, "");
        assertThatThrownBy(service::getAgentSystemPrompt).isInstanceOf(IllegalStateException.class);
        response = Map.of("name", "system", "version", 1, "type", "chat",
                "prompt", List.of());
        assertThatThrownBy(service::getAgentSystemPrompt).isInstanceOf(IllegalStateException.class);
    }

    private Map<String, Object> text(int version, String prompt) {
        return Map.of("name", "system", "version", version, "type", "text", "prompt", prompt);
    }
}

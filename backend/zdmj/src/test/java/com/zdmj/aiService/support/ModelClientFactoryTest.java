package com.zdmj.aiService.support;

import com.zdmj.agentService.dto.ChatStreamRequest;
import com.zdmj.conversationService.dto.ConversationTurn;
import com.zdmj.conversationService.dto.ConversationConfig;
import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientAsync;
import com.openai.core.ClientOptions;
import com.openai.errors.OpenAIException;
import io.micrometer.observation.ObservationRegistry;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.InetSocketAddress;
import com.sun.net.httpserver.HttpServer;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.test.util.ReflectionTestUtils;

import com.zdmj.common.config.OpenAiClientResources;
import com.zdmj.modelService.enums.ModelCode;
import com.zdmj.modelService.support.ModelClient;
import com.zdmj.modelService.support.ModelClientFactory;

import io.netty.buffer.Unpooled;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import static reactor.netty.http.server.HttpServer.create;

class ModelClientFactoryTest {

    private final OpenAiClientResources resources = new OpenAiClientResources(ObservationRegistry.NOOP,
            Optional.of(ModelClientFactory.openAiStreamingInterceptor()));
    private final ModelClientFactory factory = new ModelClientFactory(ObservationRegistry.NOOP, resources);

    @AfterEach
    void releaseResources() {
        resources.close();
    }

    @ParameterizedTest
    @EnumSource(ModelCode.class)
    void buildProbe_shouldUseCatalogAndLimitResponse(ModelCode model) {
        verifyRequest(model, true);
    }

    @ParameterizedTest
    @EnumSource(ModelCode.class)
    void buildUserModel_shouldUseCatalogWithoutProbeLimits(ModelCode model) {
        verifyRequest(model, false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void synchronousRequest_whenProviderFails_shouldStopWithoutRetry(boolean probe) throws Exception {
        var requests = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] response = "{\"error\":{\"message\":\"test failure\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, response.length);
            try (var output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        server.start();
        try {
            var model = (probe ? factory.buildProbe(ModelCode.DEEPSEEK_FLASH, "sk-test")
                    : factory.buildUserModel(ModelCode.DEEPSEEK_FLASH, "sk-test"));
            redirect(model, server.getAddress().getPort());
            assertThrows(OpenAIException.class, () -> model.call(new Prompt("ping")));
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stream_whenCompletedOrCancelled_shouldAllowNextRequest(boolean cancelFirstStream) throws Exception {
        var requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] response = (chunk() + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        server.start();
        try {
            var client = localClient(server.getAddress().getPort(), 1000);
            for (int index = 0; index < 2; index++) {
                var response = client.stream(new Prompt("hi"));
                if (index == 0 && cancelFirstStream) {
                    response = response.take(1);
                }
                assertEquals(List.of("hello"), response
                        .map(chunk -> chunk.getResult().getOutput().getText())
                        .collectList().block(Duration.ofSeconds(5)));
            }
            assertEquals(2, requests.get());
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stream_whenResponseStops_shouldTimeoutAndCloseConnection(boolean sendFirstChunk) throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        AtomicBoolean received = new AtomicBoolean();
        DisposableServer server = create()
                .host("127.0.0.1").port(0)
                .doOnConnection(connection -> connection.channel().closeFuture()
                        .addListener(future -> closed.countDown()))
                .handle((request, response) -> request.receive().then(response.header("Content-Type", "text/event-stream").send(
                            (sendFirstChunk ? Flux.just(chunk(), chunk())
                                    : Flux.<String>empty())
                                    .concatWith(Flux.never())
                                    .map(text -> Unpooled.copiedBuffer(
                                            text, StandardCharsets.UTF_8)), buffer -> true).then())).bindNow();
        try {
            var client = localClient(server.port(), 500);
            assertThatThrownBy(() -> client.stream(new Prompt("hi"))
                    .doOnNext(response -> received.set(true)).blockLast(Duration.ofSeconds(5)))
                    .hasCauseInstanceOf(SocketTimeoutException.class);
            assertEquals(sendFirstChunk, received.get());
            assertTrue(closed.await(5, TimeUnit.SECONDS));
        } finally {
            server.disposeNow();
        }
    }

    @Test
    void agentStream_whenCancelled_shouldCloseProviderConnection() throws Exception {
        CountDownLatch received = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        DisposableServer server = create()
                .host("127.0.0.1").port(0)
                .doOnConnection(connection -> connection.channel().closeFuture()
                        .addListener(future -> closed.countDown()))
                .handle((request, response) -> request.receive().then(response.header("Content-Type", "text/event-stream").send(
                            Flux.interval(Duration.ofMillis(50)).map(index -> chunk())
                                    .map(text -> Unpooled.copiedBuffer(
                                            text, StandardCharsets.UTF_8)), buffer -> true).then())).bindNow();
        Disposable subscription = null;
        try {
            var client = factory.buildUserModel(ModelCode.DEEPSEEK_FLASH, "sk-test");
            redirect(client, server.port());
            var gateway = org.mockito.Mockito.mock(com.zdmj.modelService.service.ModelGateway.class);
            var prompts = org.mockito.Mockito.mock(com.zdmj.modelService.service.PromptService.class);
            var actor = new com.zdmj.common.context.CurrentActor(7L);
            org.mockito.Mockito.when(gateway.getChatModel(actor)).thenReturn(client);
            org.mockito.Mockito.when(prompts.getAgentSystemPrompt()).thenReturn(
                    new com.zdmj.modelService.dto.PromptTemplate("system", 5, "回答用户问题", null));
            var observations = new com.zdmj.common.context.AiObservations(
                    new tools.jackson.databind.ObjectMapper(), false, "test", 1000);
            var context = new com.zdmj.agentService.service.impl.AgentContextServiceImpl(prompts, List.of(), observations);
            var agent = new com.zdmj.agentService.service.impl.AgentServiceImpl(
                    gateway, context, ObservationRegistry.NOOP, observations);
            subscription = agent.streamAnswer(actor,
                    new ChatStreamRequest(42L, "hi"),
                    new ConversationTurn(2L, List.of(), new ConversationConfig(false, List.of())))
                    .subscribe(response -> received.countDown());
            assertTrue(received.await(5, TimeUnit.SECONDS));
            subscription.dispose();
            assertTrue(closed.await(5, TimeUnit.SECONDS));
        } finally {
            if (subscription != null) {
                subscription.dispose();
            }
            server.disposeNow();
        }
    }

    @Test
    void stream_whenCancelledBeforeHeaders_shouldCloseProviderConnection() throws Exception {
        CountDownLatch requested = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        DisposableServer server = create().host("127.0.0.1").port(0)
                .doOnConnection(connection -> connection.channel().closeFuture()
                        .addListener(future -> closed.countDown()))
                .handle((request, response) -> request.receive().then(Mono.defer(() -> {
                    requested.countDown();
                    return Mono.never();
                }))).bindNow();
        Disposable subscription = null;
        try {
            var client = factory.buildUserModel(ModelCode.DEEPSEEK_FLASH, "sk-test");
            redirect(client, server.port());
            subscription = client.stream(new Prompt("hi")).subscribe();
            assertTrue(requested.await(5, TimeUnit.SECONDS));
            subscription.dispose();
            assertTrue(closed.await(5, TimeUnit.SECONDS));
        } finally {
            if (subscription != null) {
                subscription.dispose();
            }
            server.disposeNow();
        }
    }

    private ChatModel localClient(int port, int readTimeoutMs) {
        var options = resources.clientOptions("http://127.0.0.1:" + port, "sk-test", 1000, readTimeoutMs);
        return new ModelClient(resources.transport(), options,
                (OpenAiChatOptions) factory.buildUserModel(ModelCode.DEEPSEEK_FLASH, "sk-test").getOptions(),
                ObservationRegistry.NOOP);
    }

    /** 仅改为隔离 HTTP 地址，保留生产模型的参数、鉴权、超时和重试设置。 */
    private static void redirect(ChatModel clientModel, int port) {
        OpenAiChatModel model = sdkModel(clientModel);
        var options = (ClientOptions) ReflectionTestUtils.getField(clientModel, "clientOptions");
        ReflectionTestUtils.setField(clientModel, "clientOptions",
                options.toBuilder().baseUrl("http://127.0.0.1:" + port + "/v1").build());
        var client = (OpenAIClient) ReflectionTestUtils.getField(model, "openAiClient");
        var async = (OpenAIClientAsync) ReflectionTestUtils.getField(model, "openAiClientAsync");
        ReflectionTestUtils.setField(model, "openAiClient",
                client.withOptions(builder -> builder.baseUrl("http://127.0.0.1:" + port + "/v1")));
        ReflectionTestUtils.setField(model, "openAiClientAsync",
                async.withOptions(builder -> builder.baseUrl("http://127.0.0.1:" + port + "/v1")));
    }

    /** 取得工厂组装的 SDK 模型，仅用于将真实传输重定向到本机替身。 */
    private static OpenAiChatModel sdkModel(ChatModel model) {
        return model instanceof OpenAiChatModel openAiModel ? openAiModel
                : (OpenAiChatModel) ReflectionTestUtils.getField(model, "chatModel");
    }

    private static String chunk() {
        return "data: {\"id\":\"test\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                + "\"model\":\"test-model\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\","
                + "\"content\":\"hello\"},\"finish_reason\":null}]}\n\n";
    }

    private void verifyRequest(ModelCode model, boolean probe) {
        ChatModel client = (probe
                ? factory.buildProbe(model, "sk-test") : factory.buildUserModel(model, "sk-test"));
        OpenAiChatOptions options = (OpenAiChatOptions) client.getOptions();
        assertEquals(model.apiModelName(), options.getModel());
        if (probe) {
            assertEquals(1, options.getMaxTokens());
            assertEquals(0.0, options.getTemperature());
        } else {
            assertNull(options.getMaxTokens());
        }
        var sdk = (OpenAIClient) ReflectionTestUtils.getField(sdkModel(client), "openAiClient");
        var connection = (ClientOptions) ReflectionTestUtils.getField(sdk, "clientOptions");
        assertEquals(model.baseUrl() + "/v1", connection.baseUrl());
        assertEquals(0, connection.maxRetries());
        assertEquals(Duration.ofSeconds(probe ? 5 : 10), connection.timeout().connect());
        assertEquals(Duration.ofSeconds(probe ? 30 : 300), connection.timeout().read());
        assertEquals(Duration.ZERO, connection.timeout().request());
        var request = new AtomicReference<String>();
        var authorization = new AtomicReference<String>();
        HttpServer server;
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
        server.createContext("/v1/chat/completions", exchange -> {
            request.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] response = ("{\"id\":\"test\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"test\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"pong\"},\"finish_reason\":\"stop\"}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        server.start();
        try {
            redirect(client, server.getAddress().getPort());
            assertEquals("pong", client.call(new Prompt("ping")).getResult().getOutput().getText());
            assertEquals("Bearer sk-test", authorization.get());
            var json = new ObjectMapper().readTree(request.get());
            assertEquals(model.apiModelName(), json.path("model").asText());
            switch (model) {
                case QWEN_PLUS, QWEN_MAX -> {
                    assertEquals(false, json.path("enable_thinking").asBoolean());
                    assertTrue(json.path("thinking").isMissingNode());
                }
                case DEEPSEEK_FLASH, DEEPSEEK_PRO -> {
                    assertEquals("disabled", json.path("thinking").path("type").asText());
                    assertTrue(json.path("enable_thinking").isMissingNode());
                }
            }
            if (probe) {
                assertEquals(1, json.path("max_tokens").asInt());
                assertEquals(0.0, json.path("temperature").asDouble());
            } else {
                assertTrue(json.path("max_tokens").isMissingNode());
            }
        } finally {
            server.stop(0);
        }
    }
}

package com.zdmj.common.config;

import com.sun.net.httpserver.HttpServer;
import com.zdmj.common.context.AiObservations;
import com.zdmj.common.context.CurrentActor;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.micrometer.observation.autoconfigure.ObservationAutoConfiguration;
import org.springframework.boot.micrometer.tracing.autoconfigure.MicrometerTracingAutoConfiguration;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.OpenTelemetryTracingAutoConfiguration;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.otlp.OtlpTracingAutoConfiguration;
import org.springframework.boot.opentelemetry.autoconfigure.OpenTelemetrySdkAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证正式配置能向本机 OTLP 接收器导出，测试配置关闭导出且不采集正文。 */
class LangfuseConfigurationTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 正式和测试配置_按配置导出追踪_认证与版本头正确且正文默认关闭(boolean testProfile) throws Exception {
        var calls = new AtomicInteger();
        var authorization = new AtomicReference<String>();
        var ingestionVersion = new AtomicReference<String>();
        var payload = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/public/otel/v1/traces", exchange -> {
            calls.incrementAndGet();
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            ingestionVersion.set(exchange.getRequestHeaders().getFirst("x-langfuse-ingestion-version"));
            payload.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().set("Content-Type", "application/x-protobuf");
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            new ApplicationContextRunner()
                    .withInitializer(new ConfigDataApplicationContextInitializer())
                    .withConfiguration(AutoConfigurations.of(OpenTelemetrySdkAutoConfiguration.class,
                            OpenTelemetryTracingAutoConfiguration.class, OtlpTracingAutoConfiguration.class,
                            ObservationAutoConfiguration.class, MicrometerTracingAutoConfiguration.class))
                    .withBean(AiObservations.class, () -> new AiObservations(new ObjectMapper(), false, "test", 20000))
                    .withPropertyValues("spring.config.location=classpath:/application.yml",
                            "spring.config.import=classpath:/empty.env[.properties]",
                            "spring.profiles.active=" + (testProfile ? "test" : "default"),
                            "LANGFUSE_TRACES_ENDPOINT=http://127.0.0.1:" + server.getAddress().getPort()
                                    + "/api/public/otel/v1/traces",
                            "LANGFUSE_AUTH_HEADER=Basic dGVzdDp0ZXN0")
                    .run(context -> {
                        assertThat(context).hasNotFailed().hasSingleBean(ObservationRegistry.class);
                        var environment = context.getEnvironment();
                        assertThat(environment.getProperty("app.ai.observability.capture-content", Boolean.class)).isFalse();
                        assertThat(environment.getProperty("management.logging.export.otlp.enabled", Boolean.class)).isFalse();
                        assertThat(environment.getProperty("management.otlp.metrics.export.enabled", Boolean.class)).isFalse();
                        if (testProfile) assertThat(context).doesNotHaveBean(OtlpHttpSpanExporter.class);
                        else assertThat(context).hasSingleBean(OtlpHttpSpanExporter.class);

                        var helper = context.getBean(AiObservations.class);
                        io.micrometer.observation.Observation.start("http.server.requests", context.getBean(ObservationRegistry.class)).stop();
                        io.micrometer.observation.Observation.start("spring.security.http.secured.requests", context.getBean(ObservationRegistry.class)).stop();
                        var observation = helper.create(context.getBean(ObservationRegistry.class), "generate-text",
                                "chain", new CurrentActor(7L), "private-body");
                        observation.observe(() -> helper.output(observation.getContext(), "private-reply"));
                        var flush = context.getBean(SdkTracerProvider.class).forceFlush().join(5, TimeUnit.SECONDS);
                        assertThat(flush.isSuccess()).isTrue();
                        if (testProfile) {
                            assertThat(calls.get()).isZero();
                        } else {
                            assertThat(calls.get()).isEqualTo(1);
                            assertThat(authorization.get()).isEqualTo("Basic dGVzdDp0ZXN0");
                            assertThat(ingestionVersion.get()).isEqualTo("4");
                            assertThat(payload.get()).contains("generate-text", "langfuse.environment")
                                    .doesNotContain("private-body", "private-reply");
                        }
                    });
        } finally {
            server.stop(0);
        }
    }
}

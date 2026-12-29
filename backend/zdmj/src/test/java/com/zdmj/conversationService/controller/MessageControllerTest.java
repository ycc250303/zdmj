package com.zdmj.conversationService.controller;

import com.zdmj.common.context.RequestTraceFilter;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.context.TraceIdAccessor;
import com.zdmj.conversationService.dto.ChatStreamRequest;
import com.zdmj.conversationService.service.MessageService;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import reactor.core.publisher.Flux;
import reactor.util.context.ContextView;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 验证流式入口仅传递请求编号和框架当前观测，保持业务委托不变。 */
@ExtendWith(MockitoExtension.class)
class MessageControllerTest {

    @Mock private MessageService messageService;
    @Mock private ObservationRegistry observationRegistry;
    @Mock private Observation httpObservation;

    private final CurrentActor actor = new CurrentActor(1L);
    private final ChatStreamRequest request = new ChatStreamRequest(1L, "问题");
    private final AtomicReference<ContextView> receivedContext = new AtomicReference<>();
    private MessageController controller;

    @BeforeEach
    void setUp() {
        controller = new MessageController(messageService, observationRegistry);
    }

    @Test
    void chatStream_httpObservation_shouldPropagateParentAndRequestId() throws Exception {
        when(observationRegistry.getCurrentObservation()).thenReturn(httpObservation);
        stubStream();
        var response = new MockHttpServletResponse();

        invokeThroughTraceFilter(response).collectList().block(Duration.ofSeconds(5));

        assertThat(receivedContext.get().<Observation>get(ObservationThreadLocalAccessor.KEY)).isSameAs(httpObservation);
        assertThat(receivedContext.get().<String>get(TraceIdAccessor.KEY))
                .isEqualTo(response.getHeader(RequestTraceFilter.TRACE_ID_HEADER));
    }

    @Test
    void chatStream_noHttpObservation_shouldKeepRequestIdAndStream() throws Exception {
        stubStream();
        var response = new MockHttpServletResponse();

        var events = invokeThroughTraceFilter(response).collectList().block(Duration.ofSeconds(5));

        assertThat(events).hasSize(1);
        assertThat(events.getFirst().data()).isEqualTo("回复");
        assertThat(receivedContext.get().hasKey(ObservationThreadLocalAccessor.KEY)).isFalse();
        assertThat(receivedContext.get().<String>get(TraceIdAccessor.KEY))
                .isEqualTo(response.getHeader(RequestTraceFilter.TRACE_ID_HEADER));
    }

    @Test
    void chatStream_missingRequestId_shouldFailBeforeCallingService() {
        assertThatThrownBy(() -> controller.chatStream(actor, request, new MockHttpServletRequest(),
                new MockHttpServletResponse()))
                .isInstanceOf(IllegalStateException.class).hasMessage("HTTP 请求缺少日志关联编号");
        verifyNoInteractions(messageService, observationRegistry);
    }

    /** 记录服务实际订阅时收到的上下文；无输入参数，无返回值。 */
    private void stubStream() {
        when(messageService.createStream(actor, request)).thenReturn(Flux.deferContextual(context -> {
            receivedContext.set(context);
            return Flux.just(ServerSentEvent.<String>builder().event("delta").data("回复").build());
        }));
    }

    /**
     * 经过真实请求编号过滤器调用流式入口。
     *
     * @param response 用于读取过滤器生成的响应编号
     * @return 尚未订阅的流式响应
     * @throws Exception 过滤器或控制器调用失败时抛出
     */
    private Flux<ServerSentEvent<String>> invokeThroughTraceFilter(MockHttpServletResponse response) throws Exception {
        var result = new AtomicReference<Flux<ServerSentEvent<String>>>();
        new RequestTraceFilter().doFilter(new MockHttpServletRequest("POST", "/messages/chat"), response,
                (httpRequest, httpResponse) -> result.set(controller.chatStream(actor, request,
                        (HttpServletRequest) httpRequest, response)));
        return result.get();
    }
}

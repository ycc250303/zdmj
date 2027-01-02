package com.zdmj.agentService.controller;

import com.zdmj.agentService.dto.ChatStreamRequest;
import com.zdmj.agentService.service.AgentChatService;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.context.RequestTraceFilter;
import com.zdmj.common.context.TraceIdAccessor;
import com.zdmj.common.ratelimit.RateLimit;
import com.zdmj.common.ratelimit.RateLimitDimension;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * 提供 Agent 流式回复入口，负责参数校验和请求上下文传递。
 */
@RequiredArgsConstructor
@RestController
@RequestMapping("/messages")
@Validated
@Tag(name = "对话消息", description = "消息发送、流式回复与历史查询")
public class AgentController {

    private final AgentChatService agentChatService;
    private final ObservationRegistry observationRegistry;

    /**
     * 发送工具进度和回答正文，首个事件前的错误交由全局异常处理器返回。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param request 流式对话请求
     * @param httpRequest 已经过请求追踪过滤器的 HTTP 请求
     * @param httpResponse 用于关闭本次流式响应的代理缓冲
     * @return 工具和正文事件流，流内失败以 error 事件结束
     */
    @RateLimit(dimension = RateLimitDimension.USER, count = 30, interval = 1, timeUnit = TimeUnit.MINUTES)
    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> chatStream(@Parameter(hidden = true) CurrentActor actor,
            @Valid @RequestBody ChatStreamRequest request, HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        String requestId = RequestTraceFilter.requireTraceId(httpRequest);
        httpResponse.setHeader("X-Accel-Buffering", "no");
        Observation httpObservation = observationRegistry.getCurrentObservation();
        return agentChatService.createStream(actor, request)
                .contextWrite(context -> context
                        .put(TraceIdAccessor.KEY, requestId)
                        .putNonNull(ObservationThreadLocalAccessor.KEY, httpObservation));
    }

}

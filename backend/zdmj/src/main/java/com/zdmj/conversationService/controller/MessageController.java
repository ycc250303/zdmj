package com.zdmj.conversationService.controller;

import io.swagger.v3.oas.annotations.Parameter;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.context.TraceIdAccessor;
import com.zdmj.common.config.RequestTraceFilter;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.RequestBody;

import com.zdmj.common.annotation.RateLimit;
import com.zdmj.common.annotation.RateLimitDimension;
import com.zdmj.common.model.PageDTO;
import com.zdmj.common.model.Result;
import jakarta.validation.Valid;

import java.util.concurrent.TimeUnit;
import com.zdmj.conversationService.dto.ChatStreamRequest;
import com.zdmj.conversationService.dto.MessageResponse;
import com.zdmj.conversationService.service.MessageService;

import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Flux;

/**
 * 提供会话消息查询与流式回复入口，负责参数校验和请求上下文传递。
 */
@RequiredArgsConstructor
@RestController
@RequestMapping("/messages")
@Validated
@Tag(name = "对话消息", description = "消息发送、流式回复与历史查询")
public class MessageController {

    private final MessageService messageService;
    private final ObservationRegistry observationRegistry;

    /**
     * 分页查询会话消息列表（须为当前用户所属会话）
     *
     * @param actor 已认证操作者，包含用户编号
     * @param conversationId 会话ID（必填）
     * @param page           页码，默认 1
     * @param limit          每页条数，默认 20，最大 100
     * @return 当前用户所属会话的消息分页结果
     */
    @GetMapping
    public Result<PageDTO<MessageResponse>> getMessagesByConversationId(@Parameter(hidden = true) CurrentActor actor,
            @RequestParam Long conversationId,
            @RequestParam(required = false, defaultValue = "1") Integer page,
            @RequestParam(required = false, defaultValue = "20") Integer limit) {
        return Result.success("查询消息列表成功",
                messageService.getMessagesByConversationId(actor, conversationId, page, limit));
    }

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
        Flux<ServerSentEvent<String>> result = messageService.createStream(actor, request)
                .contextWrite(context -> context.put(TraceIdAccessor.KEY, requestId));

        // 1.测试或显式关闭观测时，框架允许没有当前 HTTP 观测。
        if (httpObservation == null) {
            return result;
        }
        return result.contextWrite(context -> context.put(
                ObservationThreadLocalAccessor.KEY, httpObservation));
    }

}

package com.zdmj.agentService.service.impl;

import com.zdmj.agentService.dto.AgentEvent;
import com.zdmj.agentService.dto.ChatStreamRequest;
import com.zdmj.agentService.dto.ConversationGeneration;
import com.zdmj.agentService.service.AgentChatService;
import com.zdmj.agentService.service.AgentContextService;
import com.zdmj.agentService.service.AgentService;
import com.zdmj.common.context.AiObservations;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.context.TraceIdAccessor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.exception.ProblemDetailSupport;
import com.zdmj.conversationService.dto.ConversationDeletedEvent;
import com.zdmj.conversationService.dto.ConversationTurn;
import com.zdmj.conversationService.dto.ToolCallRecord;
import com.zdmj.conversationService.enums.MessageGenerationStatusEnum;
import com.zdmj.conversationService.enums.ToolCallStatus;
import com.zdmj.conversationService.service.ConversationService;
import com.zdmj.conversationService.service.MessageService;
import com.zdmj.modelService.service.UserLlmConfigChecker;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.ObjectMapper;

/** 管理对话生成、流式事件、取消及结果保存。 */
@Slf4j
@RequiredArgsConstructor
@Service
public class AgentChatServiceImpl implements AgentChatService {

    private final ConversationService conversationService;
    private final MessageService messageService;
    private final AgentContextService contextService;
    private final AgentService agentService;
    private final ObservationRegistry observationRegistry;
    private final AiObservations aiObservations;
    private final UserLlmConfigChecker configChecker;
    private final ConcurrentMap<Long, ConversationGeneration> generations = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;

    /**
     * 创建本轮会话回复，在完成、失败或取消后的结束保存完成时关闭观测。
     *
     * @param actor   已认证操作者
     * @param request 会话编号和当前问题，当前问题仅由 Agent 追加一次
     * @return 工具状态和正文增量，已发送事件后的异常在结束保存后转换为 error 事件
     * @throws BusinessException 会话不存在、无权访问、模型配置不可用、正在生成或写入失败
     */
    @Override
    public Flux<ServerSentEvent<String>> createStream(CurrentActor actor, ChatStreamRequest request) {
        return Flux.deferContextual(context -> {
            // 1.以整轮对话创建业务根观测。
            Observation observation = aiObservations.create(
                    observationRegistry,
                    "answer-conversation",
                    "chain",
                    actor,
                    request.message())
                    .highCardinalityKeyValue("langfuse.trace.name", "answer-conversation")
                    .highCardinalityKeyValue("langfuse.trace.metadata.feature", "conversation")
                    .start();
            // 2.创建会话生成实例
            ConversationGeneration generation = new ConversationGeneration(actor, request.conversationId(),
                    context.getOrDefault(TraceIdAccessor.KEY, null));
            AtomicBoolean emitted = new AtomicBoolean();
            log.info("会话生成开始 conversationId={}", generation.getConversationId());
            // 3.返回流式消息
            return Flux.usingWhen(
                    Mono.just(generation),
                    current -> Flux.defer(() -> prepareAnswer(current, request, observation)),
                    current -> finishAssistant(
                            current,
                            MessageGenerationStatusEnum.COMPLETED,
                            null,
                            observation),
                    (current, failure) -> finishAssistant(
                            current,
                            MessageGenerationStatusEnum.FAILED,
                            failure,
                            observation),
                    current -> {
                        current.setCancelled(true);
                        return finishAssistant(
                                current,
                                MessageGenerationStatusEnum.CANCELLED,
                                null,
                                observation);
                    })
                    .onErrorMap(failure -> generation.getPersistenceFailure() != null
                            && failure.getCause() == generation.getPersistenceFailure()
                                    ? generation.getPersistenceFailure()
                                    : failure)
                    .doOnNext(event -> emitted.set(true))
                    // 4.结束保存已完成或已报错，首个事件前保留原 HTTP 异常契约
                    .onErrorResume(failure -> emitted.get()
                            ? Mono.just(streamError(failure, generation.getTraceId()))
                            : Mono.error(failure))
                    .contextWrite(current -> current.put(
                            ObservationThreadLocalAccessor.KEY,
                            observation));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 为已经开始的事件流生成终止错误，内部异常使用统一错误描述。
     *
     * @param failure 执行或结束保存产生的异常
     * @param requestId 原请求日志编号，非 HTTP 调用可为空
     * @return 携带 Problem Details 的错误事件
     */
    private ServerSentEvent<String> streamError(Throwable failure, String requestId) {
        var problem = failure instanceof BusinessException business
                ? ProblemDetailSupport.of(business.getErrorCode(), business.getMessage())
                : ProblemDetailSupport.of(ErrorCode.SYSTEM_EXCEPTION);
        if (requestId != null) {
            problem.setProperty("traceId", requestId);
        }
        return ServerSentEvent.<String>builder().event("error").data(objectMapper.writeValueAsString(problem)).build();
    }

    /**
     * 校验会话归属及模型配置，在消息事务提交后调用 Agent 并发送流式回复。
     *
     * @param generation      本轮生成状态
     * @param request         会话编号和当前问题
     * @param observation     本轮业务观测
     * @return 按本轮发送顺序编号的工具状态和正文增量
     */
    private Flux<ServerSentEvent<String>> prepareAnswer(
            ConversationGeneration generation,
            ChatStreamRequest request,
            Observation observation) {
        ConversationTurn snapshot;
        // 1.锁住本轮会话生成
        synchronized (generation) {
            // 2.如果本轮生成已取消，则返回空
            if (generation.isCancelled()) {
                return Flux.empty();
            }
            // 3.检查会话归属
            conversationService.requireOwned(generation.getActor(), request.conversationId());
            // 4.在写入消息前检查本人的模型配置
            configChecker.requireConfig(generation.getActor());
            // 5.将已校验的会话关联到本轮观测
            String sessionId = "conversation:" + generation.getConversationId();
            observation.highCardinalityKeyValue("langfuse.session.id", sessionId);
            // 6.同一会话只允许一轮生成
            if (generations.putIfAbsent(generation.getConversationId(), generation) != null) {
                throw new BusinessException(ErrorCode.CONVERSATION_GENERATING);
            }
            // 7.事务提交成功后才登记助手消息，避免回滚后执行结束保存
            snapshot = messageService.beginGeneration(generation.getActor(), request.conversationId(),
                    request.message(), contextService.historyTurnLimit());
            generation.setAssistantMessageId(snapshot.assistantMessageId());
            log.info("会话消息准备完成 conversationId={} messageId={}",
                    generation.getConversationId(), snapshot.assistantMessageId());
        }
        // 8.提交后组装上下文，准备失败时仍能保存助手消息终态
        return Flux.defer(() -> agentService.streamAnswer(generation.getActor(), request, snapshot))
                .takeUntilOther(Mono.fromFuture(generation.getDeletion(), true))
                .<AgentEvent>handle((event, sink) -> {
                    // 9.同一调用只保留最新快照，开始和结束事件都实时发送
                    synchronized (generation) {
                        if (generation.isCancelled() || generation.getDeletion().isDone()) {
                            return;
                        }
                        ToolCallRecord call = event.toolCall();
                        if (call != null) {
                            generation.getToolCalls().put(call.id(), call);
                        } else if (event.text().isEmpty()) {
                            return;
                        } else {
                            generation.getFull().append(event.text());
                        }
                        sink.next(event);
                    }
                })
                .index(this::toStreamEvent);
    }

    /**
     * 执行本轮回复的结束保存，并在保存结束后关闭业务观测。
     * 保存失败保留活动登记和原始异常，取消后的清理继续执行。
     *
     * @param generation      本轮生成及已接收内容
     * @param state           目标终态
     * @param sourceFailure   检索或模型异常，正常完成及取消时允许为空
     * @param observation     本轮业务观测
     * @return 独立线程执行的结束保存
     */
    private Mono<Void> finishAssistant(
            ConversationGeneration generation,
            MessageGenerationStatusEnum state,
            Throwable sourceFailure,
            Observation observation) {
        if (sourceFailure != null) {
            observation.error(sourceFailure);
        }

        return Mono.<Void>fromRunnable(() -> {
            synchronized (generation) {
                // 1.尚未准备或已被删除时，记录实际结束原因。
                Long assistantMessageId = generation.getAssistantMessageId();
                if (assistantMessageId == null || generation.getDeletion().isDone()) {
                    observation.highCardinalityKeyValue(
                            "langfuse.observation.metadata.status",
                            generation.getDeletion().isDone() ? "DELETED" : "UNPREPARED");
                    generations.remove(generation.getConversationId(), generation);
                    log.info("会话生成结束 conversationId={} reason={} elapsedMs={}",
                            generation.getConversationId(),
                            generation.getDeletion().isDone() ? "DELETED" : "UNPREPARED",
                            (System.nanoTime() - generation.getStartedNanos()) / 1_000_000);
                    return;
                }
                // 2.结束保存提交后释放本轮登记
                try {
                    boolean saved = messageService.finishGeneration(generation.getActor(),
                            generation.getConversationId(), assistantMessageId, generation.getFull().toString(),
                            state, List.copyOf(generation.getToolCalls().values()));
                    generations.remove(generation.getConversationId(), generation);
                    observation.highCardinalityKeyValue(
                            "langfuse.observation.metadata.status",
                            saved ? state.name() : "DELETED");
                    if (saved) {
                        log.info("会话生成保存完成 conversationId={} messageId={} status={} elapsedMs={}",
                                generation.getConversationId(), assistantMessageId, state.name(),
                                (System.nanoTime() - generation.getStartedNanos()) / 1_000_000);
                    } else {
                        log.info("会话生成结束 conversationId={} reason=DELETED elapsedMs={}",
                                generation.getConversationId(),
                                (System.nanoTime() - generation.getStartedNanos()) / 1_000_000);
                    }
                } catch (RuntimeException failure) {
                    generation.setPersistenceFailure(failure);
                    if (sourceFailure != null && sourceFailure != failure) {
                        failure.addSuppressed(sourceFailure);
                    }
                    log.error("会话结束保存失败 conversationId={} messageId={} targetStatus={}",
                            generation.getConversationId(), assistantMessageId, state.getCode(),
                            failure);
                    throw failure;
                }
            }
        }).subscribeOn(Schedulers.boundedElastic())
                .doOnError(failure -> {
                    observation.highCardinalityKeyValue(
                            "langfuse.observation.metadata.status",
                            "PERSISTENCE_FAILED");
                    observation.error(failure);
                })
                .doOnTerminate(() -> {
                    // 3.复用已有回复累计结果，在观测结束前记录实际输出。
                    String output;
                    synchronized (generation) {
                        output = generation.getFull().toString();
                    }
                    aiObservations.output(observation.getContext(), output);
                })
                .doFinally(signal -> observation.stop())
                .contextWrite(context -> {
                    var current = context.put(
                            ObservationThreadLocalAccessor.KEY,
                            observation);
                    return generation.getTraceId() == null
                            ? current.delete(TraceIdAccessor.KEY)
                            : current.put(
                                    TraceIdAccessor.KEY,
                                    generation.getTraceId());
                });
    }

    /**
     * 在删除事务提交后取消对应生成，无返回值。
     *
     * @param event 已删除的会话
     */
    @TransactionalEventListener
    public void cancelDeletedConversation(ConversationDeletedEvent event) {
        ConversationGeneration generation = generations.remove(event.conversationId());
        if (generation != null) {
            generation.getDeletion().complete(null);
        }
    }

    /**
     * 将工具快照或回答正文转换为 SSE，正文沿用 OpenAI 增量格式。
     *
     * @param index 本轮事件下标，从零开始，与工具调用序号独立
     * @param event 已计入本轮回复的 Agent 事件
     * @return 从一开始编号的 SSE 事件
     */
    private ServerSentEvent<String> toStreamEvent(long index, AgentEvent event) {
        var builder = ServerSentEvent.<String>builder().id(String.valueOf(index + 1));
        ToolCallRecord call = event.toolCall();
        if (call != null) {
            String type = call.status() == ToolCallStatus.RUNNING ? "tool_start" : "tool_end";
            return builder.event(type).data(objectMapper.writeValueAsString(call)).build();
        }
        var delta = Map.of("choices", List.of(Map.of("delta", Map.of("content", event.text()))));
        return builder.event("delta").data(objectMapper.writeValueAsString(delta)).build();
    }
}

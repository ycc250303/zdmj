package com.zdmj.contract;

import com.zdmj.conversationService.dto.ConversationConfig;
import com.zdmj.conversationService.dto.ConversationTurn;
import com.zdmj.conversationService.dto.MessageHistory;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.zdmj.agentService.dto.AgentEvent;
import com.zdmj.agentService.dto.ChatStreamRequest;
import com.zdmj.agentService.service.AgentService;
import com.zdmj.agentService.service.impl.AgentChatServiceImpl;
import com.zdmj.agentService.service.impl.AgentContextServiceImpl;
import com.zdmj.common.context.AiObservations;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.context.TraceIdAccessor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.conversationService.dto.ConversationDeletedEvent;
import com.zdmj.conversationService.dto.ToolCallRecord;
import com.zdmj.conversationService.entity.Conversation;
import com.zdmj.conversationService.entity.Message;
import com.zdmj.conversationService.enums.MessageGenerationStatusEnum;
import com.zdmj.conversationService.enums.MessageRoleEnum;
import com.zdmj.conversationService.enums.ToolCallStatus;
import com.zdmj.conversationService.mapper.ConversationMapper;
import com.zdmj.conversationService.mapper.MessageMapper;
import com.zdmj.conversationService.service.ConversationService;
import com.zdmj.conversationService.service.impl.MessageServiceImpl;
import com.zdmj.modelService.service.PromptService;
import com.zdmj.modelService.service.UserLlmConfigChecker;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.slf4j.LoggerFactory;
import org.springframework.http.ProblemDetail;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.converter.json.ProblemDetailJacksonMixin;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** 用真实对话服务与消息服务验证跨模块的事务时序、生成状态和流式事件。 */
@ExtendWith(MockitoExtension.class)
class AgentChatContractTest {

    private final CurrentActor actor = new CurrentActor(1L);

    @Mock
    private MessageMapper messageMapper;
    @Mock
    private ConversationService conversationService;
    @Mock
    private ConversationMapper conversationMapper;
    @Mock
    private AgentService agentService;
    @Mock
    private UserLlmConfigChecker configChecker;
    @Mock
    private TransactionTemplate transactionTemplate;

    private AgentChatServiceImpl agentChatService;
    private final ObservationRegistry observationRegistry = ObservationRegistry.create();
    private final AiObservations aiObservations = new AiObservations(new ObjectMapper(), true, "test", 20000);

    @BeforeEach
    void setUp() {
        lenient().when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(new SimpleTransactionStatus());
        });
        lenient().when(conversationMapper.selectOwnedForUpdate(anyLong(), anyLong()))
                .thenReturn(new Conversation());
        var messages = new MessageServiceImpl(messageMapper, conversationService, conversationMapper,
                transactionTemplate, Clock.system(ZoneId.of("Asia/Shanghai")));
        var contextService = new AgentContextServiceImpl(Mockito.mock(PromptService.class), List.of(), aiObservations);
        agentChatService = new AgentChatServiceImpl(conversationService, messages, contextService, agentService,
                observationRegistry, aiObservations, configChecker,
                JsonMapper.builder().addMixIn(ProblemDetail.class, ProblemDetailJacksonMixin.class).build());
        lenient().doReturn(2).when(conversationMapper).incrementMessageCountAndGet(anyLong(), anyLong(), anyInt(), any(LocalDateTime.class));
        lenient().doReturn(1).when(conversationMapper).updateTitleByIdAndUserId(anyLong(), anyLong(), anyString(), any(LocalDateTime.class));
    }

    @Test
    void createStream_saveFailedOnUserMessage_shouldThrow9005() {
        ChatStreamRequest dto = new ChatStreamRequest(301L, "hello");

        doReturn(0).when(messageMapper).insert(any(Message.class));

        BusinessException ex = assertThrows(BusinessException.class, () -> agentChatService.createStream(actor, dto).collectList().block(Duration.ofSeconds(5)));

        assertEquals(ErrorCode.MESSAGE_CREATE_FAILED.getCode(), ex.getCode());
        assertEquals(ErrorCode.MESSAGE_CREATE_FAILED.getMessage(), ex.getMessage());
        verify(messageMapper).insert(any(Message.class));
        Mockito.verifyNoInteractions(agentService);
    }

    @Test
    void createStream_httpParent_shouldPropagateObservationAndCaptureTurnInputOutput() {
        var request = prepareStream(505L);
        var stopped = recordObservations();
        Observation httpObservation = Observation.start("http.server.requests", observationRegistry);
        Observation securityObservation = Observation.createNotStarted("spring.security.http.secured.requests",
                observationRegistry).parentObservation(httpObservation).start();
        var active = new AtomicReference<Observation>();
        doReturn(Flux.deferContextual(context -> {
            Observation current = context.get(ObservationThreadLocalAccessor.KEY);
            active.set(current);
            Assertions.assertThat(current.getContextView().getParentObservation()).isNull();
            return Flux.just(new AgentEvent("回复", null)).delayElements(Duration.ofMillis(10));
        })).when(agentService).streamAnswer(actor, request, emptySnapshot(2L));
        try {
            var events = agentChatService.createStream(actor, request)
                    .contextWrite(context -> context.put(ObservationThreadLocalAccessor.KEY, securityObservation))
                    .collectList().block(Duration.ofSeconds(5));

            Assertions.assertThat(events).hasSize(1);
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> Assertions.assertThat(stopped).hasSize(1));
            assertEquals("answer-conversation", stopped.getFirst().getName());
            assertEquals("\"任务\"", stopped.getFirst().getHighCardinalityKeyValue("langfuse.observation.input").getValue());
            assertEquals("\"回复\"", stopped.getFirst().getHighCardinalityKeyValue("langfuse.observation.output").getValue());
            assertEquals("conversation:505", stopped.getFirst().getHighCardinalityKeyValue("langfuse.session.id").getValue());
            Assertions.assertThat(httpObservation.isNoop()).isTrue();
            Assertions.assertThat(securityObservation.isNoop()).isTrue();
            Assertions.assertThat(active.get().getContext()).isSameAs(stopped.getFirst());
            verify(messageMapper).finishAssistant(anyLong(), eq(1L), eq(505L), eq("回复"), eq(2), eq(List.of()));
        } finally {
            securityObservation.stop();
            httpObservation.stop();
        }
    }

    @ParameterizedTest
    @EnumSource(value = MessageGenerationStatusEnum.class, names = {"COMPLETED", "FAILED", "CANCELLED"})
    void createStream_terminalObservation_shouldRemainOpenUntilSaveCommits(MessageGenerationStatusEnum state)
            throws Exception {
        var request = prepareStream(506L);
        var stopped = recordObservations();
        var saving = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var firstDelta = new CountDownLatch(1);
        var transactions = new AtomicInteger();
        var sourceFailure = new IllegalStateException("模型异常");
        var receivedFailure = new AtomicReference<Throwable>();
        var lastEvent = new AtomicReference<ServerSentEvent<String>>();
        Mockito.doAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            Object result = callback.doInTransaction(new SimpleTransactionStatus());
            if (transactions.incrementAndGet() == 2) {
                saving.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("等待保存释放超时");
            }
            return result;
        }).when(transactionTemplate).execute(any());
        Flux<AgentEvent> tail = switch (state) {
            case COMPLETED -> Flux.empty();
            case FAILED -> Flux.error(sourceFailure);
            case CANCELLED -> Flux.never();
            default -> throw new IllegalArgumentException("不支持的终态");
        };
        doReturn(Flux.just(new AgentEvent("部分内容", null)).concatWith(tail)).when(agentService)
                .streamAnswer(actor, request, emptySnapshot(2L));
        var subscription = agentChatService.createStream(actor, request)
                .subscribe(event -> {
                    lastEvent.set(event);
                    firstDelta.countDown();
                }, receivedFailure::set);
        try {
            assertTrue(firstDelta.await(5, TimeUnit.SECONDS));
            if (state == MessageGenerationStatusEnum.CANCELLED) subscription.dispose();
            assertTrue(saving.await(5, TimeUnit.SECONDS));
            assertTrue(stopped.isEmpty());
            release.countDown();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> Assertions.assertThat(stopped).hasSize(1));
            var context = stopped.getFirst();
            assertEquals(state.name(), context.getHighCardinalityKeyValue("langfuse.observation.metadata.status").getValue());
            assertEquals("\"部分内容\"", context.getHighCardinalityKeyValue("langfuse.observation.output").getValue());
            Assertions.assertThat(context.getParentObservation()).isNull();
            if (state == MessageGenerationStatusEnum.FAILED) {
                Assertions.assertThat(context.getError()).isSameAs(sourceFailure);
                await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertEquals("error", lastEvent.get().event()));
                Assertions.assertThat(receivedFailure.get()).isNull();
            } else {
                Assertions.assertThat(context.getError()).isNull();
            }
            verify(messageMapper).finishAssistant(anyLong(), eq(1L), eq(506L), eq("部分内容"), eq(state.getCode()), eq(List.of()));
        } finally {
            release.countDown();
            subscription.dispose();
        }
    }

    @Test
    void createStream_preparationFailure_shouldCloseObservationAndPreserveFailure() {
        var stopped = recordObservations();
        Observation http = Observation.start("http.server.requests", observationRegistry);
        var failure = new BusinessException(ErrorCode.CONVERSATION_NOT_FOUND);
        doThrow(failure).when(conversationService).requireOwned(actor, 507L);

        var actual = assertThrows(BusinessException.class, () -> agentChatService
                .createStream(actor, new ChatStreamRequest(507L, "问题"))
                .contextWrite(context -> context.put(ObservationThreadLocalAccessor.KEY, http))
                .collectList().block(Duration.ofSeconds(5)));

        Assertions.assertThat(actual).isSameAs(failure);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> Assertions.assertThat(stopped).hasSize(1));
        Assertions.assertThat(stopped.getFirst().getError()).isSameAs(failure);
        assertEquals("UNPREPARED", stopped.getFirst().getHighCardinalityKeyValue("langfuse.observation.metadata.status").getValue());
        Assertions.assertThat(http.getContext().getHighCardinalityKeyValue("langfuse.session.id")).isNull();
        Assertions.assertThat(http.getContext().getHighCardinalityKeyValue("langfuse.user.id")).isNull();
        verify(messageMapper, never()).insert(any(Message.class));
        http.stop();
    }

    @Test
    void createStream_preparationCommitFailure_shouldSkipAgentAndTerminalSaveAndAllowRetry() {
        var request = prepareStream(508L);
        var failure = new IllegalStateException("消息准备事务提交失败");
        var firstCommit = new AtomicBoolean(true);
        Mockito.doAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            Object result = callback.doInTransaction(new SimpleTransactionStatus());
            if (firstCommit.getAndSet(false)) {
                throw failure;
            }
            return result;
        }).when(transactionTemplate).execute(any());

        var actual = assertThrows(IllegalStateException.class, () -> agentChatService
                .createStream(actor, request).collectList().block(Duration.ofSeconds(5)));

        Assertions.assertThat(actual).isSameAs(failure);
        verify(messageMapper, times(2)).insert(any(Message.class));
        Mockito.verifyNoInteractions(agentService);
        verify(messageMapper, never()).finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyList());

        doReturn(Flux.just(new AgentEvent("重试成功", null))).when(agentService).streamAnswer(actor, request, emptySnapshot(4L));
        agentChatService.createStream(actor, request).collectList().block(Duration.ofSeconds(5));
        verify(messageMapper).finishAssistant(4L, actor.userId(), request.conversationId(), "重试成功",
                MessageGenerationStatusEnum.COMPLETED.getCode(), List.of());
    }

    @Test
    void createStream_cancellation_shouldKeepPartialOutputOnTurnWithoutUpdatingEndedHttpObservation() throws Exception {
        var request = prepareStream(509L);
        var stopped = recordObservations();
        var http = Observation.start("http.server.requests", observationRegistry);
        var firstDelta = new CountDownLatch(1);
        var running = new ToolCallRecord(1, "search_knowledge", Map.of("query", "Java 岗位"), ToolCallStatus.RUNNING, null);
        doReturn(Flux.just(new AgentEvent(null, running), new AgentEvent("部分回复", null))
                .concatWith(Flux.never())).when(agentService)
                .streamAnswer(actor, request, emptySnapshot(2L));
        var subscription = agentChatService.createStream(actor, request)
                .contextWrite(context -> context.put(ObservationThreadLocalAccessor.KEY, http))
                .filter(event -> "delta".equals(event.event()))
                .subscribe(event -> firstDelta.countDown());
        try {
            assertTrue(firstDelta.await(5, TimeUnit.SECONDS));
            http.stop();
            subscription.dispose();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> Assertions.assertThat(stopped)
                    .anyMatch(context -> "answer-conversation".equals(context.getName())));
            var turn = stopped.stream().filter(context -> "answer-conversation".equals(context.getName()))
                    .findFirst().orElseThrow();
            assertEquals("CANCELLED", turn.getHighCardinalityKeyValue("langfuse.observation.metadata.status").getValue());
            assertEquals("\"部分回复\"", turn.getHighCardinalityKeyValue("langfuse.observation.output").getValue());
            Assertions.assertThat(http.getContext().getHighCardinalityKeyValue("langfuse.observation.output")).isNull();
            verify(messageMapper).finishAssistant(anyLong(), eq(1L), eq(509L), eq("部分回复"), eq(4),
                    eq(List.of(running)));
        } finally {
            subscription.dispose();
        }
    }

    @Test
    void 工具状态与正文交替发送_事件连续编号且每次调用只保存最新状态() {
        var request = prepareStream(510L);
        var params = Map.<String, Object>of("query", "Java 岗位");
        var running = new ToolCallRecord(1, "search_knowledge", params, ToolCallStatus.RUNNING, null);
        var success = new ToolCallRecord(1, "search_knowledge", params, ToolCallStatus.SUCCESS, 1250L);
        doReturn(Flux.just(new AgentEvent("开始", null), new AgentEvent(null, running),
                new AgentEvent(null, success), new AgentEvent("完成", null))).when(agentService)
                .streamAnswer(actor, request, emptySnapshot(2L));

        var events = agentChatService.createStream(actor, request).collectList().block(Duration.ofSeconds(5));
        Assertions.assertThat(events).extracting(ServerSentEvent::event)
                .containsExactly("delta", "tool_start", "tool_end", "delta");
        Assertions.assertThat(events).extracting(ServerSentEvent::id).containsExactly("1", "2", "3", "4");
        var json = new ObjectMapper();
        assertEquals(running, json.readValue(events.get(1).data(), ToolCallRecord.class));
        assertEquals(success, json.readValue(events.get(2).data(), ToolCallRecord.class));
        assertEquals("完成", json.readTree(events.getLast().data()).at("/choices/0/delta/content").asString());
        verify(messageMapper).finishAssistant(anyLong(), eq(1L), eq(510L), eq("开始完成"), eq(2),
                eq(List.of(success)));
    }

    @Test
    void 工具事件后业务失败_保存失败终态后发送原业务码和请求编号() {
        var request = prepareStream(511L);
        var call = new ToolCallRecord(1, "read_resume", Map.of(), ToolCallStatus.FAILED, 20L);
        doReturn(Flux.just(new AgentEvent(null, call)).concatWith(
                Flux.error(new BusinessException(ErrorCode.NO_PERMISSION)))).when(agentService)
                .streamAnswer(actor, request, emptySnapshot(2L));
        var events = agentChatService.createStream(actor, request)
                .contextWrite(context -> context.put(TraceIdAccessor.KEY, "sse-business-failure"))
                .collectList().block(Duration.ofSeconds(5));
        Assertions.assertThat(events).extracting(ServerSentEvent::event).containsExactly("tool_end", "error");
        var error = new ObjectMapper().readTree(events.getLast().data());
        assertEquals(ErrorCode.NO_PERMISSION.getCode().intValue(), error.path("code").asInt());
        assertEquals("sse-business-failure", error.path("traceId").asString());
        verify(messageMapper).finishAssistant(anyLong(), eq(1L), eq(511L), eq(""), eq(3),
                eq(List.of(call)));
    }

    @Test
    void createStream_saveFailure_shouldCloseObservationAndPreserveFailure() {
        var request = prepareStream(508L);
        var stopped = recordObservations();
        var failure = new IllegalStateException("保存失败");
        doReturn(Flux.just(new AgentEvent("回复", null))).when(agentService)
                .streamAnswer(actor, request, emptySnapshot(2L));
        doThrow(failure).when(messageMapper).finishAssistant(anyLong(), eq(1L), eq(508L), eq("回复"), eq(2), eq(List.of()));

        var events = agentChatService.createStream(actor, request).collectList().block(Duration.ofSeconds(5));

        Assertions.assertThat(events).extracting(ServerSentEvent::event).containsExactly("delta", "error");
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> Assertions.assertThat(stopped).hasSize(1));
        Assertions.assertThat(stopped.getFirst().getError()).isSameAs(failure);
        assertEquals("PERSISTENCE_FAILED", stopped.getFirst().getHighCardinalityKeyValue("langfuse.observation.metadata.status").getValue());
    }

    @Test
    void createStream_downstreamDemand_shouldControlModelConsumption() throws Exception {
        var request = prepareStream(501L);
        var produced = new AtomicInteger();
        var requested = new AtomicLong();
        var started = new CountDownLatch(1);
        var received = new CountDownLatch(1);
        doReturn(Flux.range(1, 3).map(Object::toString).map(text -> new AgentEvent(text, null)).doOnNext(value -> produced.incrementAndGet())
                .doOnSubscribe(ignored -> started.countDown()).doOnRequest(requested::addAndGet))
                .when(agentService).streamAnswer(actor, request, emptySnapshot(2L));
        @SuppressWarnings("unchecked")
        Subscriber<ServerSentEvent<String>> subscriber = Mockito.mock(Subscriber.class);
        var subscription = new AtomicReference<Subscription>();
        Mockito.doAnswer(invocation -> {
            subscription.set(invocation.getArgument(0));
            return null;
        }).when(subscriber).onSubscribe(any());
        Mockito.doAnswer(invocation -> {
            received.countDown();
            return null;
        }).when(subscriber).onNext(any());
        agentChatService.createStream(actor, request).subscribe(subscriber);
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertEquals(0, produced.get());
            assertEquals(0, requested.get());
            subscription.get().request(1);
            assertTrue(received.await(5, TimeUnit.SECONDS));
            assertEquals(1, produced.get());
            assertEquals(1, requested.get());
        } finally {
            subscription.get().cancel();
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                verify(messageMapper).finishAssistant(anyLong(), eq(1L), eq(501L), eq("1"), eq(4), eq(List.of())));
    }

    @ParameterizedTest
    @MethodSource("titleCases")
    void login_createStream_successCompleted_shouldPersistTitleAndEmitDelta(String message, String title) {
        ChatStreamRequest dto = new ChatStreamRequest(302L, message);

        Thread caller = Thread.currentThread();
        doReturn(Flux.defer(() -> {
            assertFalse(Thread.currentThread() == caller);
            return Flux.just("he", "llo").map(text -> new AgentEvent(text, null));
        }).subscribeOn(Schedulers.boundedElastic())).when(agentService)
                .streamAnswer(same(actor), eq(dto), eq(emptySnapshot(2L)));
        AtomicInteger insertTimes = new AtomicInteger(0);
        Mockito.doAnswer(invocation -> {
            Message m = invocation.getArgument(0);
            m.setId((long) insertTimes.incrementAndGet());
            return 1;
        }).when(messageMapper).insert(any(Message.class));
        doReturn(1).when(messageMapper).finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyList());

        List<ServerSentEvent<String>> events = agentChatService.createStream(actor, dto).collectList().block();

        assertEquals(2, events.size());
        assertEquals("delta", events.get(0).event());
        assertTrue(events.get(0).data().contains("\"he\""));
        assertEquals("delta", events.get(1).event());
        assertTrue(events.get(1).data().contains("\"llo\""));
        verify(messageMapper).finishAssistant(anyLong(), eq(actor.userId()), eq(302L), eq("hello"), eq(2), eq(List.of()));
        verify(conversationMapper).updateTitleByIdAndUserId(eq(302L), eq(1L), eq(title), any(LocalDateTime.class));
    }

    private static Stream<Arguments> titleCases() {
        return Stream.of(
                Arguments.of("hello", "hello"),
                Arguments.of("  hello\n\tworld  ", "hello world"),
                Arguments.of("😀".repeat(30), "😀".repeat(30)),
                Arguments.of("😀".repeat(31), "😀".repeat(30) + "…"));
    }

    @Test
    void login_createStream_secondInsertSaveFailed_shouldThrow9005() {
        ChatStreamRequest dto = new ChatStreamRequest(303L, "q");

        AtomicInteger insertTimes = new AtomicInteger(0);
        Mockito.doAnswer(invocation -> {
            Message m = invocation.getArgument(0);
            m.setId(1L);
            return insertTimes.incrementAndGet() == 1 ? 1 : 0;
        })
                .when(messageMapper).insert(any(Message.class));

        BusinessException ex = assertThrows(BusinessException.class, () -> agentChatService.createStream(actor, dto).collectList().block(Duration.ofSeconds(5)));

        assertEquals(ErrorCode.MESSAGE_CREATE_FAILED.getCode(), ex.getCode());
        assertEquals(ErrorCode.MESSAGE_CREATE_FAILED.getMessage(), ex.getMessage());
        verify(messageMapper, times(2)).insert(any(Message.class));
    }

    @Test
    void createStream_sameConversationProcessing_shouldRejectBeforeInserting() {
        doReturn(true).when(messageMapper).hasProcessing(1L, 400L);
        ChatStreamRequest dto = new ChatStreamRequest(400L, "hello");

        assertEquals(ErrorCode.CONVERSATION_GENERATING, assertThrows(BusinessException.class,
                () -> agentChatService.createStream(actor, dto).collectList().block(Duration.ofSeconds(5))).getErrorCode());
        verify(messageMapper, never()).insert(any(Message.class));
        Mockito.verifyNoInteractions(agentService);
    }

    @ParameterizedTest
    @EnumSource(value = MessageGenerationStatusEnum.class, names = {"COMPLETED", "CANCELLED", "FAILED", "LEGACY_UNKNOWN"})
    void createStream_shouldPassHistoryAndKnowledgeScopeToAgent(MessageGenerationStatusEnum status) {
        ChatStreamRequest dto = new ChatStreamRequest(306L, "ask");

        Conversation conversation = new Conversation();
        conversation.setId(306L);
        conversation.setUseSystemKnowledge(true);
        conversation.setRagDocumentIds(new Long[]{9L});
        doReturn(conversation).when(conversationMapper).selectOwnedForUpdate(306L, 1L);
        Message question = new Message();
        question.setRole(MessageRoleEnum.USER.getCode());
        question.setContent("介绍项目");
        Message partial = new Message();
        partial.setRole(MessageRoleEnum.ASSISTANT.getCode());
        partial.setGenerationStatus(status.getCode());
        partial.setContent("项目使用了");
        doReturn(List.of(question, partial)).when(messageMapper).selectContextHistory(1L, 306L, 20);
        doReturn(4).when(conversationMapper).incrementMessageCountAndGet(eq(306L), anyLong(), eq(2), any(LocalDateTime.class));
        Mockito.doAnswer(invocation -> {
            Message m = invocation.getArgument(0);
            m.setId(m.getRole() == 2 ? 903L : 1L);
            return 1;
        }).when(messageMapper).insert(any(Message.class));
        doReturn(1).when(messageMapper).finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyList());
        var expected = new ConversationTurn(903L, List.of(
                new MessageHistory(MessageRoleEnum.USER, "介绍项目"),
                new MessageHistory(MessageRoleEnum.ASSISTANT, "项目使用了")),
                new ConversationConfig(true, List.of(9L)));
        doReturn(Flux.just(new AgentEvent("ok", null))).when(agentService).streamAnswer(actor, dto, expected);

        agentChatService.createStream(actor, dto).collectList().block(Duration.ofSeconds(5));

        verify(agentService).streamAnswer(same(actor), eq(dto), eq(expected));
    }

    @Test
    void createStream_whenClientCancels_shouldPersistPartialAndStopUpstream() throws Exception {
        ChatStreamRequest dto = new ChatStreamRequest(307L, "wait");

        Mockito.doAnswer(invocation -> {
            Message message = invocation.getArgument(0);
            message.setId(message.getRole() == 2 ? 904L : 1L);
            return 1;
        }).when(messageMapper).insert(any(Message.class));
        doReturn(1).when(messageMapper).finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyList());
        AtomicBoolean upstreamCancelled = new AtomicBoolean(false);
        doReturn(Flux.concat(Flux.just(new AgentEvent("部分", null)), Flux.never()).doOnCancel(() -> upstreamCancelled.set(true)))
                .when(agentService)
                .streamAnswer(actor, dto, emptySnapshot(904L));

        var firstDelta = new CountDownLatch(1);
        Disposable subscription = agentChatService.createStream(actor, dto).subscribe(event -> firstDelta.countDown());
        assertTrue(firstDelta.await(5, TimeUnit.SECONDS));
        subscription.dispose();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                verify(messageMapper).finishAssistant(eq(904L), eq(1L), eq(307L), eq("部分"), eq(4), eq(List.of())));
        assertTrue(upstreamCancelled.get());
        verify(transactionTemplate, times(2)).execute(any());
    }

    @Test
    void createStream_synchronousRetrievalFailure_shouldSaveFailedStateAndPropagate() {
        var request = prepareStream(401L);
        doThrow(new IllegalStateException("检索服务不可用")).when(agentService)
                .streamAnswer(actor, request, emptySnapshot(2L));
        assertThrows(IllegalStateException.class, () -> agentChatService.createStream(actor, request).collectList().block());
        verify(messageMapper).finishAssistant(anyLong(), eq(1L), eq(401L), eq(""), eq(3), eq(List.of()));
    }

    @Test
    void createStream_modelAndPersistenceFail_shouldPropagateDatabaseCauseWithModelFailure() {
        var request = prepareStream(402L);
        doReturn(Flux.error(new IllegalArgumentException("模型异常"))).when(agentService)
                .streamAnswer(actor, request, emptySnapshot(2L));
        doThrow(new IllegalStateException("数据库异常")).when(messageMapper)
                .finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyList());
        var error = assertThrows(IllegalStateException.class,
                () -> agentChatService.createStream(actor, request).collectList().block());
        assertEquals("数据库异常", error.getMessage());
        assertTrue(Arrays.stream(error.getSuppressed()).anyMatch(e -> "模型异常".equals(e.getMessage())));
    }

    @Test
    void createStream_insertDoesNotFillId_shouldStopBeforeAnswer() {
        var request = prepareStream(403L);
        doReturn(1).when(messageMapper).insert(any(Message.class));
        assertThrows(IllegalStateException.class, () -> agentChatService.createStream(actor, request).collectList().block(Duration.ofSeconds(5)));
        verify(agentService, never()).streamAnswer(any(), any(), any());
    }

    @ParameterizedTest
    @MethodSource("terminalSaveFailureCases")
    void createStream_terminalSaveFailure_shouldRetainProcessingAndRejectNextGeneration(
            MessageGenerationStatusEnum state, String failureStage) throws Exception {
        var request = prepareStream(404L);
        var answer = new AtomicReference<Message>();
        Mockito.doAnswer(invocation -> {
            Message message = invocation.getArgument(0);
            message.setId(message.getRole() == 2 ? 905L : 1L);
            if (message.getRole() == 2) answer.set(message);
            return 1;
        }).when(messageMapper).insert(any(Message.class));
        IllegalStateException failure = new IllegalStateException("保存失败");
        String expectedMessage = switch (failureStage) {
            case "zeroRows" -> "生成中的助手回复必须更新一条记录";
            default -> "保存失败";
        };
        if (failureStage.equals("write")) {
            doThrow(failure).when(messageMapper)
                    .finishAssistant(905L, 1L, 404L, "部分内容", state.getCode(), List.of());
        } else if (failureStage.equals("zeroRows")) {
            doReturn(0).when(messageMapper)
                    .finishAssistant(905L, 1L, 404L, "部分内容", state.getCode(), List.of());
        }
        AtomicInteger transactions = new AtomicInteger();
        Mockito.doAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            if (transactions.incrementAndGet() == 1) {
                return callback.doInTransaction(new SimpleTransactionStatus());
            }
            Object result = callback.doInTransaction(new SimpleTransactionStatus());
            assertEquals(1, answer.get().getGenerationStatus());
            if (failureStage.equals("commit")) throw failure;
            return result;
        }).when(transactionTemplate).execute(any());
        Flux<AgentEvent> tail = switch (state) {
            case COMPLETED -> Flux.empty();
            case FAILED -> Flux.error(new IllegalArgumentException("模型异常"));
            case CANCELLED -> Flux.never();
            default -> throw new IllegalArgumentException("不支持的终态");
        };
        doReturn(Flux.just(new AgentEvent("部分内容", null)).concatWith(tail)).when(agentService)
                .streamAnswer(actor, request, emptySnapshot(905L));
        var logger = (Logger) LoggerFactory.getLogger(AgentChatServiceImpl.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.list = new CopyOnWriteArrayList<>();
        appender.start();
        logger.addAppender(appender);
        try {
            var firstDelta = new CountDownLatch(1);
            var stream = agentChatService.createStream(actor, request).doOnNext(event -> firstDelta.countDown());
            if (state == MessageGenerationStatusEnum.CANCELLED) {
                var subscription = stream.subscribe();
                assertTrue(firstDelta.await(5, TimeUnit.SECONDS));
                subscription.dispose();
            } else {
                var events = stream.collectList().block(Duration.ofSeconds(5));
                Assertions.assertThat(events).extracting(ServerSentEvent::event).containsExactly("delta", "error");
                Assertions.assertThat(events.getLast().data()).contains(ErrorCode.SYSTEM_EXCEPTION.getMessage());
            }
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertTrue(appender.list.stream().anyMatch(event -> event.getFormattedMessage()
                            .contains("会话结束保存失败 conversationId=404 messageId=905 targetStatus=" + state.getCode())
                            && event.getThrowableProxy().getMessage().equals(expectedMessage))));
            assertEquals(1, answer.get().getGenerationStatus());
            assertEquals(ErrorCode.CONVERSATION_GENERATING, assertThrows(BusinessException.class,
                    () -> agentChatService.createStream(actor, request).collectList().block(Duration.ofSeconds(5)))
                    .getErrorCode());
            verify(messageMapper, times(2)).insert(any(Message.class));
            verify(messageMapper).finishAssistant(905L, 1L, 404L, "部分内容", state.getCode(), List.of());
            assertEquals(2, transactions.get());
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @ParameterizedTest
    @EnumSource(value = MessageGenerationStatusEnum.class,
            names = {"COMPLETED", "FAILED", "CANCELLED"})
    void createStream_terminalSave_shouldPublishFinalStatusOnlyAfterCommit(MessageGenerationStatusEnum state) throws Exception {
        var stopped = recordObservations();
        var request = prepareStream(405L);
        var answer = new AtomicReference<Message>();
        Mockito.doAnswer(invocation -> {
            Message message = invocation.getArgument(0);
            message.setId(message.getRole() == 2 ? 906L : 1L);
            if (message.getRole() == 2) answer.set(message);
            return 1;
        }).when(messageMapper).insert(any(Message.class));
        Mockito.doAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            Object result = callback.doInTransaction(new SimpleTransactionStatus());
            assertEquals(1, answer.get().getGenerationStatus());
            return result;
        }).when(transactionTemplate).execute(any());
        Flux<AgentEvent> tail = state == MessageGenerationStatusEnum.COMPLETED ? Flux.empty()
                : state == MessageGenerationStatusEnum.FAILED ? Flux.error(new IllegalStateException("模型异常")) : Flux.never();
        doReturn(Flux.just(new AgentEvent("部分内容", null)).concatWith(tail)).when(agentService)
                .streamAnswer(actor, request, emptySnapshot(906L));
        var firstDelta = new CountDownLatch(1);
        var stream = agentChatService.createStream(actor, request).doOnNext(event -> firstDelta.countDown());
        if (state == MessageGenerationStatusEnum.CANCELLED) {
            var subscription = stream.subscribe();
            assertTrue(firstDelta.await(5, TimeUnit.SECONDS));
            subscription.dispose();
        } else if (state == MessageGenerationStatusEnum.FAILED) {
            assertEquals("error", stream.blockLast(Duration.ofSeconds(5)).event());
        } else {
            stream.collectList().block(Duration.ofSeconds(5));
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> Assertions.assertThat(stopped).hasSize(1));
        assertEquals(state.name(), stopped.getFirst().getHighCardinalityKeyValue("langfuse.observation.metadata.status").getValue());
        verify(messageMapper).finishAssistant(906L, 1L, 405L, "部分内容", state.getCode(), List.of());
    }

    @ParameterizedTest
    @EnumSource(value = MessageGenerationStatusEnum.class,
            names = {"COMPLETED", "FAILED"})
    void createStream_cancelDuringTerminalSave_shouldFinishChosenStateWithoutInterruptingTransaction(
            MessageGenerationStatusEnum state) throws Exception {
        var stopped = recordObservations();
        var request = prepareStream(406L);
        var saving = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Mockito.doAnswer(invocation -> {
            Message message = invocation.getArgument(0);
            message.setId(message.getRole() == 2 ? 907L : 1L);
            return 1;
        }).when(messageMapper).insert(any(Message.class));
        var transactions = new AtomicInteger();
        Mockito.doAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            Object result = callback.doInTransaction(new SimpleTransactionStatus());
            if (transactions.incrementAndGet() == 2) {
                saving.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("等待结束事务释放超时");
            }
            return result;
        }).when(transactionTemplate).execute(any());
        Flux<AgentEvent> tail = state == MessageGenerationStatusEnum.COMPLETED ? Flux.empty()
                : Flux.error(new IllegalArgumentException("模型异常"));
        doReturn(Flux.just(new AgentEvent("部分内容", null)).concatWith(tail)).when(agentService)
                .streamAnswer(actor, request, emptySnapshot(907L));
        var subscription = agentChatService.createStream(actor, request).subscribe(ignored -> { }, ignored -> { });
        try {
            assertTrue(saving.await(5, TimeUnit.SECONDS));
            subscription.dispose();
            assertTrue(stopped.isEmpty());
            release.countDown();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> Assertions.assertThat(stopped).hasSize(1));
            assertEquals(state.name(), stopped.getFirst().getHighCardinalityKeyValue("langfuse.observation.metadata.status").getValue());
            verify(messageMapper).finishAssistant(907L, 1L, 406L, "部分内容", state.getCode(), List.of());
            assertEquals(2, transactions.get());
        } finally {
            release.countDown();
            subscription.dispose();
        }
    }

    @Test
    void deletionNotice_shouldOnlyCancelMatchingConversationAndRejectUnauthorizedGeneration() throws Exception {
        var request = prepareStream(502L);
        var otherActor = new CurrentActor(2L);
        Mockito.doNothing().when(conversationService).requireOwned(actor, 502L);
        doThrow(new BusinessException(ErrorCode.NO_PERMISSION))
                .when(conversationService).requireOwned(otherActor, 502L);
        var received = new CountDownLatch(1);
        var cancelled = new AtomicBoolean();
        doReturn(Flux.just(new AgentEvent("内容", null)).concatWith(Flux.never()).doOnCancel(() -> cancelled.set(true)))
                .when(agentService).streamAnswer(actor, request, emptySnapshot(2L));
        var completed = agentChatService.createStream(actor, request).doOnNext(event -> received.countDown())
                .collectList().toFuture();
        try {
            assertTrue(received.await(5, TimeUnit.SECONDS));
            assertEquals(ErrorCode.NO_PERMISSION, assertThrows(BusinessException.class,
                    () -> agentChatService.createStream(otherActor, request).collectList()
                            .block(Duration.ofSeconds(5))).getErrorCode());
            verify(agentService, never()).streamAnswer(eq(otherActor), any(), any());
            agentChatService.cancelDeletedConversation(new ConversationDeletedEvent(999L));
            assertFalse(cancelled.get());
            assertFalse(completed.isDone());
            assertEquals(ErrorCode.CONVERSATION_GENERATING, assertThrows(BusinessException.class,
                    () -> agentChatService.createStream(actor, request).collectList().block(Duration.ofSeconds(5))).getErrorCode());
            agentChatService.cancelDeletedConversation(new ConversationDeletedEvent(502L));
            assertEquals(1, completed.get(5, TimeUnit.SECONDS).size());
            assertTrue(cancelled.get());
            verify(messageMapper, never()).finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyList());
        } finally {
            completed.cancel(true);
        }
    }

    @Test
    void earlierCompletion_shouldNotReleaseLaterGeneration() throws Exception {
        var request = prepareStream(503L);
        var saving = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var received = new CountDownLatch(1);
        var transactions = new AtomicInteger();
        Mockito.doAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            Object result = callback.doInTransaction(new SimpleTransactionStatus());
            if (transactions.incrementAndGet() == 2) {
                saving.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("等待结束事务释放超时");
            }
            return result;
        }).when(transactionTemplate).execute(any());
        doReturn(Flux.just(new AgentEvent("第一轮", null)))
                .when(agentService).streamAnswer(actor, request, emptySnapshot(2L));
        doReturn(Flux.just(new AgentEvent("第二轮", null)).concatWith(Flux.never()))
                .when(agentService).streamAnswer(actor, request, emptySnapshot(4L));
        var first = agentChatService.createStream(actor, request).collectList().toFuture();
        Disposable second = null;
        try {
            assertTrue(saving.await(5, TimeUnit.SECONDS));
            agentChatService.cancelDeletedConversation(new ConversationDeletedEvent(503L));
            second = agentChatService.createStream(actor, request).subscribe(event -> received.countDown());
            assertTrue(received.await(5, TimeUnit.SECONDS));
            release.countDown();
            first.get(5, TimeUnit.SECONDS);
            assertEquals(ErrorCode.CONVERSATION_GENERATING, assertThrows(BusinessException.class,
                    () -> agentChatService.createStream(actor, request).collectList().block(Duration.ofSeconds(5))).getErrorCode());
        } finally {
            release.countDown();
            first.cancel(true);
            if (second != null) second.dispose();
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                verify(messageMapper).finishAssistant(4L, 1L, 503L, "第二轮", 4, List.of()));
    }

    @Test
    void 结束保存前会话已删除_仅记录删除结束且不记录保存成功() {
        var request = prepareStream(504L);
        doReturn(new Conversation(), (Object) null).when(conversationMapper).selectOwnedForUpdate(504L, 1L);
        doReturn(Flux.just(new AgentEvent("回复", null))).when(agentService)
                .streamAnswer(actor, request, emptySnapshot(2L));
        var logger = (Logger) LoggerFactory.getLogger(AgentChatServiceImpl.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.list = new CopyOnWriteArrayList<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertEquals(1, agentChatService.createStream(actor, request).collectList().block(Duration.ofSeconds(5)).size());
            verify(messageMapper, never()).finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyList());
            Assertions.assertThat(appender.list)
                    .anyMatch(event -> event.getFormattedMessage().contains("conversationId=504 reason=DELETED"))
                    .noneMatch(event -> event.getFormattedMessage().contains("会话生成保存完成"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static Stream<Arguments> terminalSaveFailureCases() {
        return Stream.of(MessageGenerationStatusEnum.COMPLETED, MessageGenerationStatusEnum.FAILED,
                        MessageGenerationStatusEnum.CANCELLED)
                .flatMap(state -> Stream.of("write", "zeroRows", "commit")
                        .map(stage -> Arguments.of(state, stage)));
    }

    /**
     * 构造无历史且使用默认检索范围的快照。
     *
     * @param assistantMessageId 本轮助手消息编号
     * @return 对应的会话快照
     */
    private ConversationTurn emptySnapshot(Long assistantMessageId) {
        return new ConversationTurn(assistantMessageId, List.of(), new ConversationConfig(false, null));
    }

    private ChatStreamRequest prepareStream(long id) {
        AtomicInteger ids = new AtomicInteger();
        lenient().doAnswer(inv -> {
            Message message = inv.getArgument(0);
            message.setId((long) ids.incrementAndGet());
            return 1;
        }).when(messageMapper).insert(any(Message.class));
        lenient().doReturn(1).when(messageMapper).finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyList());
        return new ChatStreamRequest(id, "任务");
    }

    /**
     * 注册内存观测处理器，记录结束结果并保持测试不访问外部平台。
     *
     * @return 按结束顺序记录的观测上下文；无输入参数
     */
    @SuppressWarnings("unchecked")
    private List<Observation.Context> recordObservations() {
        List<Observation.Context> stopped = new CopyOnWriteArrayList<>();
        ObservationHandler<Observation.Context> handler = Mockito.mock(ObservationHandler.class);
        Mockito.when(handler.supportsContext(any())).thenReturn(true);
        Mockito.doAnswer(invocation -> {
            stopped.add(invocation.getArgument(0));
            return null;
        }).when(handler).onStop(any());
        observationRegistry.observationConfig().observationPredicate(aiObservations).observationFilter(aiObservations).observationHandler(handler);
        return stopped;
    }
}

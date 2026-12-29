package com.zdmj.conversationService.service.impl;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import reactor.core.publisher.BaseSubscriber;
import reactor.core.scheduler.Schedulers;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zdmj.agentService.dto.AgentEvent;
import com.zdmj.agentService.dto.AgentRequest;
import com.zdmj.agentService.dto.ToolCallRecord;
import com.zdmj.agentService.enums.ToolCallStatus;
import com.zdmj.agentService.service.AgentService;
import com.zdmj.common.context.AiObservations;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.context.TraceIdAccessor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.model.PageDTO;
import com.zdmj.conversationService.dto.ChatStreamRequest;
import com.zdmj.conversationService.dto.ConversationDeletedEvent;
import com.zdmj.conversationService.dto.MessageResponse;
import com.zdmj.conversationService.entity.Conversation;
import com.zdmj.conversationService.entity.Message;
import com.zdmj.conversationService.enums.MessageGenerationStatusEnum;
import com.zdmj.conversationService.enums.MessageRoleEnum;
import com.zdmj.conversationService.mapper.ConversationMapper;
import com.zdmj.conversationService.mapper.MessageMapper;
import com.zdmj.modelService.dto.ModelHistoryMessage;
import com.zdmj.modelService.enums.ModelMessageRole;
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
import org.reactivestreams.Subscription;
import org.slf4j.LoggerFactory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.json.ProblemDetailJacksonMixin;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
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

@ExtendWith(MockitoExtension.class)
class MessageServiceImplTest {

    private final CurrentActor actor = new CurrentActor(1L);

    @Mock
    private MessageMapper messageMapper;
    @Mock
    private ConversationServiceImpl conversationService;
    @Mock
    private ConversationMapper conversationMapper;
    @Mock
    private AgentService agentService;
    @Mock
    private UserLlmConfigChecker configChecker;
    @Mock
    private TransactionTemplate transactionTemplate;

    private MessageServiceImpl messageService;
    private final ObservationRegistry observationRegistry = ObservationRegistry.create();
    private final AiObservations aiObservations = new AiObservations(new ObjectMapper(), true, "test", 20000);

    @BeforeEach
    void setUp() {
        lenient().doCallRealMethod().when(transactionTemplate).executeWithoutResult(any());
        lenient().when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(new SimpleTransactionStatus());
        });
        lenient().when(conversationMapper.selectOwnedForUpdate(anyLong(), anyLong())).thenAnswer(inv -> {
            Conversation c = new Conversation();
            c.setId(inv.getArgument(0));
            c.setUserId(inv.getArgument(1));
            c.setMessageCount(0);
            return c;
        });
        messageService = new MessageServiceImpl(
                messageMapper,
                conversationService,
                conversationMapper,
                agentService,
                transactionTemplate, Clock.system(ZoneId.of("Asia/Shanghai")), observationRegistry, aiObservations, configChecker,
                JsonMapper.builder().addMixIn(ProblemDetail.class, ProblemDetailJacksonMixin.class).build());
        lenient().doReturn(2).when(conversationMapper).incrementMessageCountAndGet(anyLong(), anyLong(), anyInt(), any(LocalDateTime.class));
        lenient().doReturn(1).when(conversationMapper).updateTitleByIdAndUserId(anyLong(), anyLong(), anyString(), any(LocalDateTime.class));
    }

    @Test
    void createStream_missingModelConfig_shouldRejectBeforeWritingMessagesOrRetrieving() {
        var conversation = new Conversation();
        conversation.setId(510L);
        doReturn(conversation).when(conversationService).requireOwned(actor, 510L);
        var failure = new BusinessException(ErrorCode.USER_LLM_NOT_CONFIGURED);
        doThrow(failure).when(configChecker).requireConfig(actor);

        Assertions.assertThat(assertThrows(BusinessException.class, () -> messageService
                .createStream(actor, new ChatStreamRequest(510L, "问题"))
                .collectList().block(Duration.ofSeconds(5)))).isSameAs(failure);

        var order = Mockito.inOrder(conversationService, configChecker);
        order.verify(conversationService).requireOwned(actor, 510L);
        order.verify(configChecker).requireConfig(actor);
        Mockito.verifyNoInteractions(messageMapper, agentService, transactionTemplate);
    }

    @Test
    void getMessages_limitCapped100_shouldReturnCappedPage() {
        Conversation conversation = new Conversation();
        conversation.setId(201L);
        doReturn(conversation).when(conversationService).requireOwned(actor, 201L);
        Page<Message> mpPage = new Page<>(1, 100);
        mpPage.setRecords(List.of(new Message()));
        mpPage.setTotal(5);
        doReturn(mpPage).when(messageMapper).selectPageByConversationId(any(Page.class), eq(201L));

        PageDTO<MessageResponse> page = messageService.getMessagesByConversationId(actor, 201L, 1, 500);

        assertEquals(100, page.getLimit());
        assertEquals(1, page.getPage());
        assertEquals(5L, page.getTotal());
        assertEquals(1, page.getList().size());
        verify(messageMapper).selectPageByConversationId(any(Page.class), eq(201L));
    }

    @Test
    void getMessages_conversationAccessFailed_shouldPropagate() {
        doThrow(new BusinessException(ErrorCode.CONVERSATION_NOT_FOUND))
                .when(conversationService).requireOwned(actor, 202L);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> messageService.getMessagesByConversationId(actor, 202L, 1, 10));

        assertEquals(ErrorCode.CONVERSATION_NOT_FOUND.getCode(), ex.getCode());
        assertEquals(ErrorCode.CONVERSATION_NOT_FOUND.getMessage(), ex.getMessage());
        verify(messageMapper, never()).selectPageByConversationId(any(), anyLong());
    }

    @Test
    void createStream_saveFailedOnUserMessage_shouldThrow9005() {
        ChatStreamRequest dto = new ChatStreamRequest(301L, "hello");

        Conversation conversation = new Conversation();
        conversation.setId(301L);
        conversation.setMessageCount(0);
        doReturn(conversation).when(conversationService).requireOwned(actor, 301L);
        doReturn(0).when(messageMapper).insert(any(Message.class));

        BusinessException ex = assertThrows(BusinessException.class, () -> messageService.createStream(actor, dto).collectList().block(Duration.ofSeconds(5)));

        assertEquals(ErrorCode.MESSAGE_CREATE_FAILED.getCode(), ex.getCode());
        assertEquals(ErrorCode.MESSAGE_CREATE_FAILED.getMessage(), ex.getMessage());
        verify(messageMapper).insert(any(Message.class));
        Mockito.verifyNoInteractions(agentService);
    }

    @Test
    void createStream_withoutSubscription_shouldNotReadWriteOrStartAnswer() {
        messageService.createStream(actor, new ChatStreamRequest(500L, "问题"));
        Mockito.verifyNoInteractions(conversationService, conversationMapper, messageMapper,
                agentService, transactionTemplate);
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
            return Flux.just("回复").map(AgentEvent::delta).delayElements(Duration.ofMillis(10));
        })).when(agentService).streamAnswer(actor, expectedAgentRequest(request));
        try {
            var events = messageService.createStream(actor, request)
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
            verify(messageMapper).finishAssistant(anyLong(), eq(1L), eq(505L), eq("回复"), eq(2), eq("[]"));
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
        doReturn(Flux.just("部分内容").map(AgentEvent::delta).concatWith(tail)).when(agentService)
                .streamAnswer(actor, expectedAgentRequest(request));
        var subscription = messageService.createStream(actor, request)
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
            verify(messageMapper).finishAssistant(anyLong(), eq(1L), eq(506L), eq("部分内容"), eq(state.getCode()), eq("[]"));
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

        var actual = assertThrows(BusinessException.class, () -> messageService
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

        var actual = assertThrows(IllegalStateException.class, () -> messageService
                .createStream(actor, request).collectList().block(Duration.ofSeconds(5)));

        Assertions.assertThat(actual).isSameAs(failure);
        verify(messageMapper, times(2)).insert(any(Message.class));
        Mockito.verifyNoInteractions(agentService);
        verify(messageMapper, never()).finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyString());

        doReturn(Flux.just("重试成功").map(AgentEvent::delta)).when(agentService).streamAnswer(actor, expectedAgentRequest(request));
        messageService.createStream(actor, request).collectList().block(Duration.ofSeconds(5));
        verify(messageMapper).finishAssistant(4L, actor.userId(), request.conversationId(), "重试成功",
                MessageGenerationStatusEnum.COMPLETED.getCode(), "[]");
    }

    @Test
    void createStream_cancellation_shouldKeepPartialOutputOnTurnWithoutUpdatingEndedHttpObservation() throws Exception {
        var request = prepareStream(509L);
        var stopped = recordObservations();
        var http = Observation.start("http.server.requests", observationRegistry);
        var firstDelta = new CountDownLatch(1);
        var running = new ToolCallRecord(1, "search_knowledge", Map.of("query", "Java 岗位"), ToolCallStatus.RUNNING, null);
        doReturn(Flux.just(new AgentEvent(null, running), AgentEvent.delta("部分回复"))
                .concatWith(Flux.never())).when(agentService)
                .streamAnswer(actor, expectedAgentRequest(request));
        var subscription = messageService.createStream(actor, request)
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
                    eq(new ObjectMapper().writeValueAsString(List.of(running))));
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
        doReturn(Flux.just(AgentEvent.delta("开始"), new AgentEvent(null, running),
                new AgentEvent(null, success), AgentEvent.delta("完成"))).when(agentService)
                .streamAnswer(actor, expectedAgentRequest(request));

        var events = messageService.createStream(actor, request).collectList().block(Duration.ofSeconds(5));
        Assertions.assertThat(events).extracting(ServerSentEvent::event)
                .containsExactly("delta", "tool_start", "tool_end", "delta");
        Assertions.assertThat(events).extracting(ServerSentEvent::id).containsExactly("1", "2", "3", "4");
        var json = new ObjectMapper();
        assertEquals(running, json.readValue(events.get(1).data(), ToolCallRecord.class));
        assertEquals(success, json.readValue(events.get(2).data(), ToolCallRecord.class));
        assertEquals("完成", json.readTree(events.getLast().data()).at("/choices/0/delta/content").asString());
        verify(messageMapper).finishAssistant(anyLong(), eq(1L), eq(510L), eq("开始完成"), eq(2),
                eq(json.writeValueAsString(List.of(success))));
    }

    @Test
    void 工具事件后业务失败_保存失败终态后发送原业务码和请求编号() {
        var request = prepareStream(511L);
        var call = new ToolCallRecord(1, "read_resume", Map.of(), ToolCallStatus.FAILED, 20L);
        doReturn(Flux.just(new AgentEvent(null, call)).concatWith(
                Flux.error(new BusinessException(ErrorCode.NO_PERMISSION)))).when(agentService)
                .streamAnswer(actor, expectedAgentRequest(request));
        var events = messageService.createStream(actor, request)
                .contextWrite(context -> context.put(TraceIdAccessor.KEY, "sse-business-failure"))
                .collectList().block(Duration.ofSeconds(5));
        Assertions.assertThat(events).extracting(ServerSentEvent::event).containsExactly("tool_end", "error");
        var error = new ObjectMapper().readTree(events.getLast().data());
        assertEquals(ErrorCode.NO_PERMISSION.getCode().intValue(), error.path("code").asInt());
        assertEquals("sse-business-failure", error.path("traceId").asString());
        verify(messageMapper).finishAssistant(anyLong(), eq(1L), eq(511L), eq(""), eq(3),
                eq(new ObjectMapper().writeValueAsString(List.of(call))));
    }

    @Test
    void createStream_saveFailure_shouldCloseObservationAndPreserveFailure() {
        var request = prepareStream(508L);
        var stopped = recordObservations();
        var failure = new IllegalStateException("保存失败");
        doReturn(Flux.just("回复").map(AgentEvent::delta)).when(agentService)
                .streamAnswer(actor, expectedAgentRequest(request));
        doThrow(failure).when(messageMapper).finishAssistant(anyLong(), eq(1L), eq(508L), eq("回复"), eq(2), eq("[]"));

        var events = messageService.createStream(actor, request).collectList().block(Duration.ofSeconds(5));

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
        doReturn(Flux.range(1, 3).map(Object::toString).map(AgentEvent::delta).doOnNext(value -> produced.incrementAndGet())
                .doOnSubscribe(ignored -> started.countDown()).doOnRequest(requested::addAndGet))
                .when(agentService).streamAnswer(actor, expectedAgentRequest(request));
        var subscriber = new BaseSubscriber<ServerSentEvent<String>>() {
            @Override
            protected void hookOnSubscribe(Subscription subscription) { }
            @Override
            protected void hookOnNext(ServerSentEvent<String> event) { received.countDown(); }
        };
        messageService.createStream(actor, request).subscribe(subscriber);
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertEquals(0, produced.get());
            assertEquals(0, requested.get());
            subscriber.request(1);
            assertTrue(received.await(5, TimeUnit.SECONDS));
            assertEquals(1, produced.get());
            assertEquals(1, requested.get());
        } finally {
            subscriber.cancel();
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                verify(messageMapper).finishAssistant(anyLong(), eq(1L), eq(501L), eq("1"), eq(4), eq("[]")));
    }

    @ParameterizedTest
    @MethodSource("titleCases")
    void login_createStream_successCompleted_shouldPersistTitleAndEmitDelta(String message, String title) {
        ChatStreamRequest dto = new ChatStreamRequest(302L, message);

        Conversation conversation = new Conversation();
        conversation.setId(302L);
        conversation.setMessageCount(0);
        doReturn(conversation).when(conversationService).requireOwned(actor, 302L);
        Thread caller = Thread.currentThread();
        doReturn(Flux.defer(() -> {
            assertFalse(Thread.currentThread() == caller);
            return Flux.just("he", "llo").map(AgentEvent::delta);
        }).subscribeOn(Schedulers.boundedElastic())).when(agentService)
                .streamAnswer(same(actor), eq(expectedAgentRequest(dto)));
        AtomicInteger insertTimes = new AtomicInteger(0);
        Mockito.doAnswer(invocation -> {
            Message m = invocation.getArgument(0);
            m.setId((long) insertTimes.incrementAndGet());
            return 1;
        }).when(messageMapper).insert(any(Message.class));
        doReturn(1).when(messageMapper).finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyString());

        List<ServerSentEvent<String>> events = messageService.createStream(actor, dto).collectList().block();

        assertEquals(2, events.size());
        assertEquals("delta", events.get(0).event());
        assertTrue(events.get(0).data().contains("\"he\""));
        assertEquals("delta", events.get(1).event());
        assertTrue(events.get(1).data().contains("\"llo\""));
        verify(messageMapper).finishAssistant(anyLong(), eq(actor.userId()), eq(302L), eq("hello"), eq(2), eq("[]"));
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

        Conversation conversation = new Conversation();
        conversation.setId(303L);
        conversation.setMessageCount(2);
        doReturn(conversation).when(conversationService).requireOwned(actor, 303L);
        AtomicInteger insertTimes = new AtomicInteger(0);
        Mockito.doAnswer(invocation -> {
            Message m = invocation.getArgument(0);
            m.setId(1L);
            return insertTimes.incrementAndGet() == 1 ? 1 : 0;
        })
                .when(messageMapper).insert(any(Message.class));

        BusinessException ex = assertThrows(BusinessException.class, () -> messageService.createStream(actor, dto).collectList().block(Duration.ofSeconds(5)));

        assertEquals(ErrorCode.MESSAGE_CREATE_FAILED.getCode(), ex.getCode());
        assertEquals(ErrorCode.MESSAGE_CREATE_FAILED.getMessage(), ex.getMessage());
        verify(messageMapper, times(2)).insert(any(Message.class));
    }

    @Test
    void createStream_sameConversationProcessing_shouldRejectBeforeInserting() {
        Conversation conversation = new Conversation();
        conversation.setId(400L);
        doReturn(conversation).when(conversationService).requireOwned(actor, 400L);
        doReturn(true).when(messageMapper).hasProcessing(1L, 400L);
        ChatStreamRequest dto = new ChatStreamRequest(400L, "hello");

        assertEquals(ErrorCode.CONVERSATION_GENERATING, assertThrows(BusinessException.class,
                () -> messageService.createStream(actor, dto).collectList().block(Duration.ofSeconds(5))).getErrorCode());
        verify(messageMapper, never()).insert(any(Message.class));
        Mockito.verifyNoInteractions(agentService);
    }

    @Test
    void createStream_shouldPassHistoryAndKnowledgeScopeToAgent() {
        ChatStreamRequest dto = new ChatStreamRequest(306L, "ask");

        Conversation conversation = new Conversation();
        conversation.setId(306L);
        conversation.setConfig(Map.of(
                "useSystemKnowledge", true,
                "ragDocumentIds", List.of(9L)));
        doReturn(conversation).when(conversationService).requireOwned(actor, 306L);
        doReturn(conversation).when(conversationMapper).selectOwnedForUpdate(306L, 1L);
        Message question = new Message();
        question.setRoleEnum(MessageRoleEnum.USER);
        question.setContent("介绍项目");
        Message partial = new Message();
        partial.setRoleEnum(MessageRoleEnum.ASSISTANT);
        partial.setGenerationStatus(MessageGenerationStatusEnum.CANCELLED.getCode());
        partial.setContent("项目使用了");
        doReturn(List.of(question, partial)).when(messageMapper).selectContextHistory(1L, 306L, 20);
        doReturn(4).when(conversationMapper).incrementMessageCountAndGet(eq(306L), anyLong(), eq(2), any(LocalDateTime.class));
        Mockito.doAnswer(invocation -> {
            Message m = invocation.getArgument(0);
            m.setId(m.getRole() == 2 ? 903L : 1L);
            return 1;
        }).when(messageMapper).insert(any(Message.class));
        doReturn(1).when(messageMapper).finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyString());
        var expected = new AgentRequest(306L, "ask", List.of(
                new ModelHistoryMessage(ModelMessageRole.USER, "介绍项目"),
                new ModelHistoryMessage(ModelMessageRole.ASSISTANT, "项目使用了")),
                List.of(9L), true);
        doReturn(Flux.just("ok").map(AgentEvent::delta)).when(agentService).streamAnswer(actor, expected);

        messageService.createStream(actor, dto).collectList().block(Duration.ofSeconds(5));

        verify(agentService).streamAnswer(same(actor), eq(expected));
    }

    @Test
    void createStream_whenClientCancels_shouldPersistPartialAndStopUpstream() throws Exception {
        ChatStreamRequest dto = new ChatStreamRequest(307L, "wait");

        Conversation conversation = new Conversation();
        conversation.setId(307L);
        conversation.setMessageCount(1);
        doReturn(conversation).when(conversationService).requireOwned(actor, 307L);
        Mockito.doAnswer(invocation -> {
            Message message = invocation.getArgument(0);
            message.setId(message.getRole() == 2 ? 904L : 1L);
            return 1;
        }).when(messageMapper).insert(any(Message.class));
        doReturn(1).when(messageMapper).finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyString());
        AtomicBoolean upstreamCancelled = new AtomicBoolean(false);
        doReturn(Flux.concat(Flux.just("部分").map(AgentEvent::delta), Flux.never()).doOnCancel(() -> upstreamCancelled.set(true)))
                .when(agentService)
                .streamAnswer(actor, expectedAgentRequest(dto));

        var firstDelta = new CountDownLatch(1);
        Disposable subscription = messageService.createStream(actor, dto).subscribe(event -> firstDelta.countDown());
        assertTrue(firstDelta.await(5, TimeUnit.SECONDS));
        subscription.dispose();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                verify(messageMapper).finishAssistant(eq(904L), eq(1L), eq(307L), eq("部分"), eq(4), eq("[]")));
        assertTrue(upstreamCancelled.get());
        verify(transactionTemplate, times(2)).execute(any());
    }

    @Test
    void createStream_synchronousRetrievalFailure_shouldSaveFailedStateAndPropagate() {
        var request = prepareStream(401L);
        doThrow(new IllegalStateException("检索服务不可用")).when(agentService)
                .streamAnswer(actor, expectedAgentRequest(request));
        assertThrows(IllegalStateException.class, () -> messageService.createStream(actor, request).collectList().block());
        verify(messageMapper).finishAssistant(anyLong(), eq(1L), eq(401L), eq(""), eq(3), eq("[]"));
    }

    @Test
    void createStream_modelAndPersistenceFail_shouldPropagateDatabaseCauseWithModelFailure() {
        var request = prepareStream(402L);
        doReturn(Flux.error(new IllegalArgumentException("模型异常"))).when(agentService)
                .streamAnswer(actor, expectedAgentRequest(request));
        doThrow(new IllegalStateException("数据库异常")).when(messageMapper)
                .finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyString());
        var error = assertThrows(IllegalStateException.class,
                () -> messageService.createStream(actor, request).collectList().block());
        assertEquals("数据库异常", error.getMessage());
        assertTrue(Arrays.stream(error.getSuppressed()).anyMatch(e -> "模型异常".equals(e.getMessage())));
    }

    @Test
    void createStream_insertDoesNotFillId_shouldStopBeforeAnswer() {
        var request = prepareStream(403L);
        doReturn(1).when(messageMapper).insert(any(Message.class));
        assertThrows(IllegalStateException.class, () -> messageService.createStream(actor, request).collectList().block(Duration.ofSeconds(5)));
        verify(agentService, never()).streamAnswer(any(), any());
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
                    .finishAssistant(905L, 1L, 404L, "部分内容", state.getCode(), "[]");
        } else if (failureStage.equals("zeroRows")) {
            doReturn(0).when(messageMapper)
                    .finishAssistant(905L, 1L, 404L, "部分内容", state.getCode(), "[]");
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
        doReturn(Flux.just("部分内容").map(AgentEvent::delta).concatWith(tail)).when(agentService)
                .streamAnswer(actor, expectedAgentRequest(request));
        var logger = (Logger) LoggerFactory.getLogger(MessageServiceImpl.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.list = new CopyOnWriteArrayList<>();
        appender.start();
        logger.addAppender(appender);
        try {
            var firstDelta = new CountDownLatch(1);
            var stream = messageService.createStream(actor, request).doOnNext(event -> firstDelta.countDown());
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
                    () -> messageService.createStream(actor, request).collectList().block(Duration.ofSeconds(5)))
                    .getErrorCode());
            verify(messageMapper, times(2)).insert(any(Message.class));
            verify(messageMapper).finishAssistant(905L, 1L, 404L, "部分内容", state.getCode(), "[]");
            assertEquals(2, transactions.get());
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @ParameterizedTest
    @EnumSource(value = MessageGenerationStatusEnum.class,
            names = {"COMPLETED", "FAILED", "CANCELLED"})
    void createStream_terminalSave_shouldUpdateMemoryOnlyAfterCommit(MessageGenerationStatusEnum state) throws Exception {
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
        doReturn(Flux.just("部分内容").map(AgentEvent::delta).concatWith(tail)).when(agentService)
                .streamAnswer(actor, expectedAgentRequest(request));
        var firstDelta = new CountDownLatch(1);
        var stream = messageService.createStream(actor, request).doOnNext(event -> firstDelta.countDown());
        if (state == MessageGenerationStatusEnum.CANCELLED) {
            var subscription = stream.subscribe();
            assertTrue(firstDelta.await(5, TimeUnit.SECONDS));
            subscription.dispose();
        } else if (state == MessageGenerationStatusEnum.FAILED) {
            assertEquals("error", stream.blockLast(Duration.ofSeconds(5)).event());
        } else {
            stream.collectList().block(Duration.ofSeconds(5));
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertEquals(state.getCode(), answer.get().getGenerationStatus()));
        verify(messageMapper).finishAssistant(906L, 1L, 405L, "部分内容", state.getCode(), "[]");
    }

    @ParameterizedTest
    @EnumSource(value = MessageGenerationStatusEnum.class,
            names = {"COMPLETED", "FAILED"})
    void createStream_cancelDuringTerminalSave_shouldFinishChosenStateWithoutInterruptingTransaction(
            MessageGenerationStatusEnum state) throws Exception {
        var request = prepareStream(406L);
        var saving = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var saved = new AtomicReference<Message>();
        Mockito.doAnswer(invocation -> {
            Message message = invocation.getArgument(0);
            message.setId(message.getRole() == 2 ? 907L : 1L);
            if (message.getRole() == 2) saved.set(message);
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
        doReturn(Flux.just("部分内容").map(AgentEvent::delta).concatWith(tail)).when(agentService)
                .streamAnswer(actor, expectedAgentRequest(request));
        var subscription = messageService.createStream(actor, request).subscribe(ignored -> { }, ignored -> { });
        try {
            assertTrue(saving.await(5, TimeUnit.SECONDS));
            subscription.dispose();
            release.countDown();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertEquals(state.getCode(), saved.get().getGenerationStatus()));
            verify(messageMapper).finishAssistant(907L, 1L, 406L, "部分内容", state.getCode(), "[]");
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
        doThrow(new BusinessException(ErrorCode.NO_PERMISSION))
                .when(conversationService).requireOwned(otherActor, 502L);
        var received = new CountDownLatch(1);
        var cancelled = new AtomicBoolean();
        doReturn(Flux.just("内容").map(AgentEvent::delta).concatWith(Flux.never()).doOnCancel(() -> cancelled.set(true)))
                .when(agentService).streamAnswer(actor, expectedAgentRequest(request));
        var completed = messageService.createStream(actor, request).doOnNext(event -> received.countDown())
                .collectList().toFuture();
        try {
            assertTrue(received.await(5, TimeUnit.SECONDS));
            assertEquals(ErrorCode.NO_PERMISSION, assertThrows(BusinessException.class,
                    () -> messageService.createStream(otherActor, request).collectList()
                            .block(Duration.ofSeconds(5))).getErrorCode());
            verify(agentService, never()).streamAnswer(eq(otherActor), any());
            messageService.cancelDeletedConversation(new ConversationDeletedEvent(actor, 999L));
            assertFalse(cancelled.get());
            assertFalse(completed.isDone());
            assertEquals(ErrorCode.CONVERSATION_GENERATING, assertThrows(BusinessException.class,
                    () -> messageService.createStream(actor, request).collectList().block(Duration.ofSeconds(5))).getErrorCode());
            messageService.cancelDeletedConversation(new ConversationDeletedEvent(actor, 502L));
            assertEquals(1, completed.get(5, TimeUnit.SECONDS).size());
            assertTrue(cancelled.get());
            verify(messageMapper, never()).finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyString());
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
        doReturn(Flux.just("第一轮").map(AgentEvent::delta), Flux.just("第二轮").map(AgentEvent::delta).concatWith(Flux.never()))
                .when(agentService).streamAnswer(actor, expectedAgentRequest(request));
        var first = messageService.createStream(actor, request).collectList().toFuture();
        Disposable second = null;
        try {
            assertTrue(saving.await(5, TimeUnit.SECONDS));
            messageService.cancelDeletedConversation(new ConversationDeletedEvent(actor, 503L));
            second = messageService.createStream(actor, request).subscribe(event -> received.countDown());
            assertTrue(received.await(5, TimeUnit.SECONDS));
            release.countDown();
            first.get(5, TimeUnit.SECONDS);
            assertEquals(ErrorCode.CONVERSATION_GENERATING, assertThrows(BusinessException.class,
                    () -> messageService.createStream(actor, request).collectList().block(Duration.ofSeconds(5))).getErrorCode());
        } finally {
            release.countDown();
            first.cancel(true);
            if (second != null) second.dispose();
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                verify(messageMapper).finishAssistant(4L, 1L, 503L, "第二轮", 4, "[]"));
    }

    @Test
    void 结束保存前会话已删除_仅记录删除结束且不记录保存成功() {
        var request = prepareStream(504L);
        var conversation = new Conversation();
        conversation.setId(504L);
        doReturn(conversation, (Object) null).when(conversationMapper).selectOwnedForUpdate(504L, 1L);
        doReturn(Flux.just("回复").map(AgentEvent::delta)).when(agentService)
                .streamAnswer(actor, expectedAgentRequest(request));
        var logger = (Logger) LoggerFactory.getLogger(MessageServiceImpl.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.list = new CopyOnWriteArrayList<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertEquals(1, messageService.createStream(actor, request).collectList().block(Duration.ofSeconds(5)).size());
            verify(messageMapper, never()).finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyString());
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
     * 构造无历史、使用默认检索范围时预期交给 Agent 的输入。
     *
     * @param request 本次发送的会话及问题
     * @return 对应的 Agent 请求
     */
    private AgentRequest expectedAgentRequest(ChatStreamRequest request) {
        return new AgentRequest(request.conversationId(), request.message(), List.of(), null, false);
    }

    private ChatStreamRequest prepareStream(long id) {
        var conversation = new Conversation();
        conversation.setId(id);
        doReturn(conversation).when(conversationService).requireOwned(actor, id);
        AtomicInteger ids = new AtomicInteger();
        lenient().doAnswer(inv -> {
            Message message = inv.getArgument(0);
            message.setId((long) ids.incrementAndGet());
            return 1;
        }).when(messageMapper).insert(any(Message.class));
        lenient().doReturn(1).when(messageMapper).finishAssistant(anyLong(), anyLong(), anyLong(), anyString(), anyInt(), anyString());
        var request = new ChatStreamRequest(id, "任务");

        return request;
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

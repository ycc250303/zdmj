package com.zdmj.integration.conversation;

import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import com.jayway.jsonpath.JsonPath;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.conversationService.dto.ChatStreamRequest;
import com.zdmj.conversationService.entity.Message;
import com.zdmj.conversationService.mapper.MessageMapper;
import com.zdmj.conversationService.service.ConversationService;
import com.zdmj.conversationService.service.MessageService;
import com.zdmj.conversationService.service.impl.MessageServiceImpl;
import com.zdmj.resumeService.dto.ResumeSkill;
import com.zdmj.resumeService.service.ResumeService;
import com.zdmj.testsupport.ApiClient;
import com.zdmj.testsupport.DatabaseCleaner;
import com.zdmj.testsupport.ExternalAiStubConfig;
import com.zdmj.testsupport.IntegrationTestBase;
import com.zdmj.testsupport.TestJwt;
import com.zdmj.testsupport.TestUsers;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@AutoConfigureMockMvc
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConversationFlowIT extends IntegrationTestBase {

    private final ApiClient api;
    private final MockMvc mockMvc;
    private final TestUsers testUsers;
    private final TestJwt testJwt;

    @Autowired
    ConversationFlowIT(DatabaseCleaner databaseCleaner, MockMvc mockMvc, TestUsers testUsers,
            TestJwt testJwt) {
        super(databaseCleaner);
        this.api = new ApiClient(mockMvc);
        this.mockMvc = mockMvc;
        this.testUsers = testUsers;
        this.testJwt = testJwt;
    }

    @Test
    void 会话消息_发送后接收固定事件流_消息按序号排列且角色为用户与助手() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long conversationId = ApiClient.dataId(api.post(token, "/conversations", """
                {"config":{"useSystemKnowledge":false,"ragDocumentIds":[]}}
                """));

        ExternalAiStubConfig.clearModelTransactionObservations();
        String stream = send(token, conversationId, "你好");
        assertThat(stream).contains("event:delta").doesNotContain("event:tool_", "event:error");
        assertThat(stream).contains("测试");
        assertThat(stream).contains("模型");
        assertThat(stream).contains("固定回复");

        String messages = ApiClient.requireOk(api.get(token,
                "/messages?conversationId=" + conversationId + "&page=1&limit=20"));
        assertThat(JsonPath.<Integer>read(messages, "$.data.list.length()")).isEqualTo(2);
        assertThat(JsonPath.<List<?>>read(messages, "$.data.list[0].toolCalls")).isEmpty();
        assertThat(JsonPath.<List<?>>read(messages, "$.data.list[1].toolCalls")).isEmpty();
        assertThat(jdbc.queryForList("SELECT tool_calls::text FROM messages WHERE conversation_id=? ORDER BY sequence",
                String.class, conversationId)).containsExactly(null, "[]");
        assertThat(JsonPath.<Integer>read(messages, "$.data.list[0].sequence")).isEqualTo(1);
        assertThat(JsonPath.<Integer>read(messages, "$.data.list[0].role")).isEqualTo(1);
        assertThat(JsonPath.<String>read(messages, "$.data.list[0].roleEnum")).isEqualTo("USER");
        assertThat(JsonPath.<String>read(messages, "$.data.list[0].content")).isEqualTo("你好");
        assertThat(JsonPath.<Integer>read(messages, "$.data.list[1].sequence")).isEqualTo(2);
        assertThat(JsonPath.<Integer>read(messages, "$.data.list[1].role")).isEqualTo(2);
        assertThat(JsonPath.<String>read(messages, "$.data.list[1].roleEnum")).isEqualTo("ASSISTANT");
        assertThat(JsonPath.<String>read(messages, "$.data.list[1].content"))
                .isEqualTo(ExternalAiStubConfig.FIXED_REPLY);

        assertThat(ExternalAiStubConfig.modelTransactionObservations()).hasSize(1);

        String conversation = ApiClient.requireOk(api.get(token, "/conversations/" + conversationId));
        assertThat(JsonPath.<String>read(conversation, "$.data.title")).isEqualTo("你好");
        send(token, conversationId, "第二个问题");
        assertThat(jdbc.queryForList("SELECT sequence FROM messages WHERE conversation_id=? ORDER BY sequence",
                Integer.class, conversationId)).containsExactly(1, 2, 3, 4);
        assertThat(jdbc.queryForObject("SELECT message_count FROM conversations WHERE id=?", Integer.class, conversationId)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT title FROM conversations WHERE id=?", String.class, conversationId)).isEqualTo("你好");
        assertThat(jdbc.queryForList("SELECT generation_status FROM messages WHERE role=2 AND conversation_id=? ORDER BY sequence",
                Integer.class, conversationId)).containsExactly(2, 2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM messages a JOIN messages q ON q.id=a.reply_to_message_id WHERE a.conversation_id=? AND a.user_id=q.user_id AND a.conversation_id=q.conversation_id AND q.role=1", Integer.class, conversationId)).isEqualTo(2);
        Assertions.assertThatThrownBy(() -> jdbc.update(
                "UPDATE messages SET generation_status=NULL,reply_to_message_id=NULL WHERE conversation_id=? AND role=2", conversationId))
                .hasMessageContaining("ck_messages_generation");
        Assertions.assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO messages(conversation_id,user_id,role,content,sequence,reply_to_message_id,generation_status)
                SELECT conversation_id,user_id,role,content,5,reply_to_message_id,generation_status
                FROM messages WHERE conversation_id=? AND sequence=2
                """, conversationId)).hasMessageContaining("uk_messages_reply_to");
    }

    @MockitoSpyBean
    private ResumeService resumes;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void 个人目录仅向系统提示词提供本人授权且可检索的标题_历史与消息事件不包含目录(boolean selected) throws Exception {
        var pair = testUsers.createPair();
        var user = pair.userA();
        String token = testJwt.authorize(user);
        jdbc.update("""
                INSERT INTO knowledge_documents(id,scope,user_id,content,title,file_status,embedding_status,metadata)
                VALUES (11,1,?,'private-a.md','项目复盘',1,3,'{"docCategory":"内部分类"}'),
                       (12,1,?,'private-b.md','面试笔记',1,3,'{}'),
                       (13,1,?,'private-c.md','范围外资料',1,3,'{}'),
                       (14,1,?,'pending.md','等待向量化',1,1,'{}'),
                       (15,1,?,'deleted.md','正在删除',3,3,'{}'),
                       (16,1,?,'other.md','他人文档',1,3,'{}'),
                       (17,2,NULL,'system.md','系统文档标题',1,3,'{}')
                """, user.getId(), user.getId(), user.getId(), user.getId(), user.getId(), pair.userB().getId());
        String ids = selected ? "[16,15,14,12,11,11]" : "null";
        long id = ApiClient.dataId(api.post(token, "/conversations", """
                {"config":{"useSystemKnowledge":true,"ragDocumentIds":%s}}
                """.formatted(ids)));
        String stream = send(token, id, "给我学习建议");
        assertThat(stream).contains("固定回复").doesNotContain("event:tool_", "项目复盘");
        var calls = ArgumentCaptor.forClass(Prompt.class);
        Mockito.verify(model).stream(calls.capture());
        var prompt = calls.getValue();
        String expected = selected ? "[\"项目复盘\",\"面试笔记\"]" : "[\"项目复盘\",\"面试笔记\",\"范围外资料\"]";
        assertThat(prompt.getSystemMessage().getText()).startsWith("求职助手\n\n【本轮知识库范围】")
                .contains("系统知识库覆盖").endsWith(expected)
                .doesNotContain("private-a.md", "内部分类", "他人文档", "等待向量化", "正在删除", "系统文档标题");
        assertThat(prompt.getInstructions().getLast().getText()).isEqualTo("给我学习建议");
        assertThat(jdbc.queryForList("SELECT content FROM messages WHERE conversation_id=? ORDER BY sequence",
                String.class, id)).containsExactly("给我学习建议", ExternalAiStubConfig.FIXED_REPLY);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void 简历提问只读取本人技能并保存回答_后续普通问题不重复调用(CapturedOutput output) throws Exception {
        var pair = testUsers.createPair();
        var actor = new CurrentActor(pair.userA().getId());
        resumes.saveSkills(actor, List.of(new ResumeSkill(null, "Java", "后端开发")));
        resumes.saveSkills(new CurrentActor(pair.userB().getId()), List.of(new ResumeSkill(null, "Python", "数据分析")));
        String token = testJwt.authorize(pair.userA());
        long id = createConversation(token);

        // 1.模拟模型请求简历和收到结果后的回答，下一轮恢复普通对话
        String reply = "你的简历中有 Java 技能";
        Mockito.doReturn(resumeCall("call-1"))
                .doReturn(Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(reply))))))
                .doCallRealMethod().when(model).stream(ArgumentMatchers.any(Prompt.class));

        // 2.核对模型收到的真实工具结果、流式回答和持久化内容
        String stream = send(token, id, "请读取我的简历并说明我的技能");
        assertThat(stream.lines().filter(line -> line.startsWith("event:")))
                .containsExactly("event:tool_start", "event:tool_end", "event:delta");
        assertThat(stream).containsSubsequence("read_resume", "RUNNING", "read_resume", "SUCCESS", reply)
                .doesNotContain("后端开发", "Python");
        String messages = ApiClient.requireOk(api.get(token, "/messages?conversationId=" + id + "&page=1&limit=20"));
        assertThat(JsonPath.<String>read(messages, "$.data.list[1].content")).isEqualTo(reply);
        assertThat(JsonPath.<List<Map<String, Object>>>read(messages, "$.data.list[1].toolCalls"))
                .singleElement().satisfies(call -> {
                    assertThat(call).containsOnlyKeys("id", "name", "params", "status", "durationMs")
                            .containsEntry("id", 1).containsEntry("name", "read_resume")
                            .containsEntry("params", Map.of()).containsEntry("status", "SUCCESS");
                    assertThat(((Number) call.get("durationMs")).longValue()).isNotNegative();
                });
        // 3.核对实际 Spring Boot 装配后工具与会话共享追踪编号
        var traceIds = output.getAll().lines()
                .filter(line -> line.contains("会话消息准备完成") || line.contains("Agent工具调用 tool=read_resume"))
                .map(line -> line.split("traceId=")[1].split(" ")[0]).toList();
        assertThat(traceIds).hasSize(2).doesNotContain("").containsOnly(traceIds.getFirst());
        assertThat(send(token, id, "你好")).contains("固定回复");
        var prompts = ArgumentCaptor.forClass(Prompt.class);
        Mockito.verify(model, Mockito.times(3)).stream(prompts.capture());
        assertThat(prompts.getValue().getInstructions()).filteredOn(m -> m.getMessageType() != MessageType.SYSTEM)
                .extracting(m -> m.getText()).containsExactly("请读取我的简历并说明我的技能", reply, "你好");
        var result = (ToolResponseMessage) prompts.getAllValues().get(1).getInstructions().getLast();
        assertThat(result.getResponses()).singleElement().satisfies(response -> {
            assertThat(response.name()).isEqualTo("read_resume");
            assertThat(response.responseData()).contains("Java").doesNotContain("Python");
        });
    }

    @Test
    void 简历读取完成前收到开始事件_再次调用超限时发送结束事件和错误() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long id = createConversation(token);
        var release = new CountDownLatch(1);
        Mockito.doAnswer(invocation -> {
            if (!release.await(4, TimeUnit.SECONDS)) throw new IllegalStateException("读取简历前未收到工具事件");
            return invocation.callRealMethod();
        }).when(resumes).getMyResumeContent(ArgumentMatchers.any());
        Mockito.doReturn(resumeCall("call-1"), resumeCall("call-2"))
                .when(model).stream(ArgumentMatchers.any(Prompt.class));

        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(streamRequest(token, id, "我的简历"), HttpResponse.BodyHandlers.ofLines());
            try (var lines = response.body()) {
                var events = lines.filter(line -> line.startsWith("event:") || line.startsWith("data:")).iterator();
                assertThat(events.next()).isEqualTo("event:tool_start");
                assertThat(events.next()).contains("read_resume", "RUNNING");
                release.countDown();
                assertThat(events.next()).isEqualTo("event:tool_end");
                assertThat(events.next()).contains("SUCCESS", "\"id\":1");
                assertThat(events.next()).isEqualTo("event:tool_end");
                assertThat(events.next()).contains("LIMIT_EXCEEDED", "\"id\":2");
                assertThat(events.next()).isEqualTo("event:error");
                assertThat(events.next()).contains(ErrorCode.SYSTEM_EXCEPTION.getMessage());
                assertThat(events.hasNext()).isFalse();
            }
        } finally {
            release.countDown();
        }
        assertThat(jdbc.queryForObject("SELECT generation_status FROM messages WHERE conversation_id=? AND role=2",
                Integer.class, id)).isEqualTo(3);
    }

    @Test
    void 同轮重复请求简历时停止生成并保存失败状态() throws Exception {
        var user = testUsers.createPair().userA();
        long id = createConversation(testJwt.authorize(user));
        Mockito.doReturn(resumeCall("call-1"), resumeCall("call-2"))
                .when(model).stream(ArgumentMatchers.any(Prompt.class));
        var flow = messageService.createStream(new CurrentActor(user.getId()), chatRequest(id, "我的简历"));
        assertThat(flow.blockLast(Duration.ofSeconds(5)).event()).isEqualTo("error");
        Mockito.verify(model, Mockito.times(2)).stream(ArgumentMatchers.any(Prompt.class));
        assertThat(jdbc.queryForObject("SELECT generation_status FROM messages WHERE conversation_id=? AND role=2",
                Integer.class, id)).isEqualTo(3);
        String calls = jdbc.queryForObject("SELECT tool_calls::text FROM messages WHERE conversation_id=? AND role=2",
                String.class, id);
        assertThat(JsonPath.<List<Integer>>read(calls, "$[*].id")).containsExactly(1, 2);
        assertThat(JsonPath.<List<String>>read(calls, "$[*].status")).containsExactly("SUCCESS", "LIMIT_EXCEEDED");
    }

    /**
     * 模拟模型发出一次无参数的简历读取请求。
     *
     * @param id 本次工具调用编号
     * @return 仅包含该工具调用的模型响应
     */
    private Flux<ChatResponse> resumeCall(String id) {
        var call = new AssistantMessage.ToolCall(id, "function", "read_resume", "{}");
        var request = AssistantMessage.builder().content("").toolCalls(List.of(call)).build();
        return Flux.just(new ChatResponse(List.of(new Generation(request))));
    }

    @MockitoSpyBean(name = "testChatModel")
    private ChatModel model;

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ObservationRegistry observationRegistry;
    @Autowired
    private SqlSessionTemplate sqlSession;

    @Test
    @SuppressWarnings("unchecked")
    void 真实HTTP回复_核心观测以会话为根且保存后结束() throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        long id = ApiClient.dataId(api.post(token, "/conversations",
                "{\"config\":{\"useSystemKnowledge\":true,\"ragDocumentIds\":[]}}"));
        List<Observation.Context> stopped = new CopyOnWriteArrayList<>();
        var recording = new AtomicBoolean(true);
        ObservationHandler<Observation.Context> handler = Mockito.mock(ObservationHandler.class);
        Mockito.when(handler.supportsContext(Mockito.any())).thenAnswer(invocation -> recording.get());
        Mockito.doAnswer(invocation -> {
            stopped.add(invocation.getArgument(0));
            return null;
        }).when(handler).onStop(Mockito.any());
        observationRegistry.observationConfig().observationHandler(handler);
        try {
            assertThat(send(token, id, "观测测试")).contains("event:delta", "固定回复");
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(stopped)
                    .anyMatch(context -> "answer-conversation".equals(context.getName())));
            var turn = stopped.stream().filter(context -> "answer-conversation".equals(context.getName()))
                    .findFirst().orElseThrow();
            assertThat(turn.getParentObservation()).isNull();
            assertThat(stopped).allSatisfy(context -> assertThat(context.getName()).isIn(
                    "answer-conversation", "retrieve-knowledge", "generate-text", "career-agent"));
            assertThat(turn.getHighCardinalityKeyValue("langfuse.session.id").getValue())
                    .isEqualTo("conversation:" + id);
            assertThat(turn.getHighCardinalityKeyValue("langfuse.user.id").getValue())
                    .isEqualTo(user.getId().toString());
            assertThat(turn.getHighCardinalityKeyValue("langfuse.observation.metadata.status").getValue())
                    .isEqualTo("COMPLETED");
            assertThat(turn.getHighCardinalityKeyValue("langfuse.observation.input")).isNull();
            assertThat(turn.getHighCardinalityKeyValue("langfuse.observation.output")).isNull();
            assertThat(stopped).noneMatch(context -> "retrieve-knowledge".equals(context.getName()));
            var generation = stopped.stream().filter(context -> "career-agent".equals(context.getName()))
                    .findFirst().orElseThrow();
            assertThat(generation.getParentObservation().getContextView()).isSameAs(turn);
            assertThat(generation.getHighCardinalityKeyValue("langfuse.observation.type").getValue())
                    .isEqualTo("agent");
            assertThat(generation.getHighCardinalityKeyValue("langfuse.session.id").getValue())
                    .isEqualTo("conversation:" + id);
            assertThat(generation.getHighCardinalityKeyValue("langfuse.user.id").getValue())
                    .isEqualTo(user.getId().toString());
            assertThat(jdbc.queryForObject("SELECT generation_status FROM messages WHERE conversation_id=? AND role=2",
                    Integer.class, id)).isEqualTo(2);
        } finally {
            recording.set(false);
        }
    }

    @Test
    void 已保存的失败问答_下一轮继续任务时进入真实模型输入() throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        long id = ApiClient.dataId(api.post(token, "/conversations", """
                {"config":{"useSystemKnowledge":false,"ragDocumentIds":[]}}
                """));
        jdbc.update("INSERT INTO messages (conversation_id,user_id,role,content,sequence) VALUES (?,?,1,?,1)",
                id, user.getId(), "请分析三个项目");
        jdbc.update("""
                INSERT INTO messages (conversation_id,user_id,role,content,sequence,reply_to_message_id,generation_status)
                SELECT ?,?,2,?,2,id,3 FROM messages WHERE conversation_id=? AND sequence=1
                """, id, user.getId(), "第一个项目建议补充指标", id);
        jdbc.update("UPDATE conversations SET message_count=2 WHERE id=?", id);

        String history = ApiClient.requireOk(api.get(token, "/messages?conversationId=" + id + "&page=1&limit=20"));
        assertThat(JsonPath.<List<?>>read(history, "$.data.list[1].toolCalls")).isEmpty();
        send(token, id, "继续未完成的任务");
        var captor = ArgumentCaptor.forClass(Prompt.class);
        Mockito.verify(model).stream(captor.capture());
        assertThat(captor.getValue().getInstructions()).extracting(message -> message.getText())
                .containsSubsequence("请分析三个项目", "第一个项目建议补充指标", "继续未完成的任务");
    }

    @Autowired
    private MessageService messageService;
    @Autowired
    private ConversationService conversationService;
    @MockitoSpyBean
    private MessageMapper messages;

    @ParameterizedTest
    @ValueSource(ints = {3, 4, 5})
    void 历史窗口保留最近20轮_空回复保留问题_用户与会话相互隔离(int state) throws Exception {
        var pair = testUsers.createPair();
        String token = testJwt.authorize(pair.userA());
        long id = createConversation(token);
        long other = createConversation(token);
        for (int turn = 1; turn <= 21; turn++) {
            seedTurn(id, pair.userA().getId(), turn, "问题" + turn, turn == 21 ? "" : "回复" + turn, state);
        }
        seedTurn(other, pair.userA().getId(), 1, "其他会话的隐私", "其他回复", 2);
        long foreign = createConversation(testJwt.authorize(pair.userB()));
        seedTurn(foreign, pair.userB().getId(), 1, "其他用户的隐私", "他人回复", 2);
        jdbc.update("UPDATE conversations SET message_count=42 WHERE id=?", id);
        send(token, id, "继续未完成的任务");
        var captured = ArgumentCaptor.forClass(Prompt.class);
        Mockito.verify(model).stream(captured.capture());
        var prompt = captured.getValue();
        var text = prompt.getInstructions().stream()
                .filter(m -> m.getMessageType() != MessageType.SYSTEM)
                .map(message -> message.getText()).toList();
        assertThat(text).hasSize(40).startsWith("问题2", "回复2").endsWith("问题21", "继续未完成的任务");
        assertThat(text).doesNotContain("问题1", "回复1", "其他会话的隐私", "其他用户的隐私", "");
        assertThat(prompt.getSystemMessage().getText()).isEqualTo("求职助手");
        assertThat(jdbc.queryForObject("SELECT to_regclass('spring_ai_chat_memory')", String.class)).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void 生成失败或取消_保存部分回复和状态_下一次请求仍能继续(boolean failed) throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        long id = createConversation(token);
        var part = new ChatResponse(List.of(
                new Generation(
                        new AssistantMessage("部分结果"))));
        Flux<ChatResponse> tail = failed
                ? Flux.error(new IllegalStateException("模拟模型中断"))
                : Flux.never();
        Mockito.doReturn(resumeCall("call-1"), Flux.just(part).concatWith(tail))
                .when(model).stream(ArgumentMatchers.any(Prompt.class));
        var flow = messageService.createStream(new CurrentActor(user.getId()), chatRequest(id, "原始任务"));
        if (failed) {
            assertThat(flow.blockLast(Duration.ofSeconds(5)).event()).isEqualTo("error");
        } else {
            var firstDelta = new CountDownLatch(1);
            var subscription = flow.filter(event -> "delta".equals(event.event())).subscribe(event -> firstDelta.countDown());
            assertThat(firstDelta.await(5, TimeUnit.SECONDS)).isTrue();
            subscription.dispose();
        }
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(jdbc.queryForMap("""
                        SELECT content, generation_status, tool_calls->0->>'status' AS tool_status
                        FROM messages WHERE conversation_id=? AND role=2
                        """, id)).containsEntry("content", "部分结果").containsEntry("generation_status", failed ? 3 : 4)
                        .containsEntry("tool_status", "SUCCESS"));
        Mockito.reset(model);
        send(token, id, "继续");
        var captured = ArgumentCaptor.forClass(Prompt.class);
        Mockito.verify(model).stream(captured.capture());
        assertThat(captured.getValue().getInstructions()).extracting(message -> message.getText())
                .containsSubsequence("原始任务", "部分结果", "继续");
    }

    @Test
    void 正在生成时并发发送_仅建立一轮问答_删除后回调不会重建消息() throws Exception {
        var users = testUsers.createPair();
        var user = users.userA();
        var actor = new CurrentActor(user.getId());
        long id = createConversation(testJwt.authorize(user));
        var upstream = Sinks.many().unicast()
                .<ChatResponse>onBackpressureBuffer();
        var upstreamCancelled = new AtomicBoolean();
        var barrier = new CyclicBarrier(2);
        var rejected = new CompletableFuture<Throwable>();
        var started = new CountDownLatch(1);
        var completed = new CountDownLatch(1);
        Mockito.doReturn(upstream.asFlux().doOnSubscribe(ignored -> started.countDown())
                .doOnCancel(() -> upstreamCancelled.set(true))).when(model)
                .stream(ArgumentMatchers.any(Prompt.class));
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Disposable> start = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return messageService.createStream(actor, chatRequest(id, "任务"))
                        .doOnComplete(completed::countDown).subscribe(ignored -> { }, rejected::complete);
            };
            var a = pool.submit(start);
            var b = pool.submit(start);
            var subscriptions = List.of(a.get(10, TimeUnit.SECONDS),
                    b.get(10, TimeUnit.SECONDS));
            try {
                assertThat(rejected.get(5, TimeUnit.SECONDS))
                        .isInstanceOf(BusinessException.class)
                        .extracting(error -> ((BusinessException) error).getErrorCode())
                        .isEqualTo(ErrorCode.CONVERSATION_GENERATING);
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(jdbc.queryForList("SELECT sequence FROM messages WHERE conversation_id=? ORDER BY sequence", Integer.class, id))
                        .containsExactly(1, 2);
                assertThat(jdbc.queryForObject("SELECT message_count FROM conversations WHERE id=?", Integer.class, id)).isEqualTo(2);
                String otherToken = testJwt.authorize(users.userB());
                assertChatProblem(otherToken, id, 403, 1003);
                ApiClient.assertProblem(api.delete(otherToken, "/conversations/" + id), 403, 1003);
                assertThat(upstreamCancelled.get()).isFalse();
                assertChatProblem(testJwt.authorize(user), id, 409, 9007);
                conversationService.delete(actor, id);
                assertThat(upstreamCancelled.get()).isTrue();
                assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(jdbc.queryForObject("SELECT count(*) FROM messages WHERE conversation_id=?", Integer.class, id)).isZero();
                assertThat(jdbc.queryForObject("SELECT count(*) FROM conversations WHERE id=?", Integer.class, id)).isZero();
            } finally {
                subscriptions.forEach(Disposable::dispose);
            }
        }
    }

    @Autowired
    private TransactionTemplate transactions;

    @Test
    void 未订阅不建立问答_不存在和他人会话返回原有错误契约() throws Exception {
        var users = testUsers.createPair();
        String token = testJwt.authorize(users.userA());
        long id = createConversation(token);
        messageService.createStream(new CurrentActor(users.userA().getId()), chatRequest(id, "问题"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM messages WHERE conversation_id=?", Integer.class, id)).isZero();
        Mockito.verifyNoInteractions(model);
        assertChatProblem(token, Long.MAX_VALUE, 404, 9003);
        assertChatProblem(testJwt.authorize(users.userB()), id, 403, 1003);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM messages WHERE conversation_id=?", Integer.class, id)).isZero();
    }

    @Test
    void 删除事务回滚_生成继续且完整回复可以保存() throws Exception {
        var user = testUsers.createPair().userA();
        var actor = new CurrentActor(user.getId());
        long id = createConversation(testJwt.authorize(user));
        var started = new CountDownLatch(1);
        var cancelled = new AtomicBoolean();
        var upstream = Sinks.many().unicast()
                .<ChatResponse>onBackpressureBuffer();
        Mockito.doReturn(upstream.asFlux().doOnSubscribe(ignored -> started.countDown())
                .doOnCancel(() -> cancelled.set(true))).when(model)
                .stream(ArgumentMatchers.any(Prompt.class));
        var completed = messageService.createStream(actor, chatRequest(id, "问题")).collectList().toFuture();
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            transactions.executeWithoutResult(status -> {
                conversationService.delete(actor, id);
                assertThat(cancelled.get()).isFalse();
                status.setRollbackOnly();
            });
            assertThat(cancelled.get()).isFalse();
            upstream.tryEmitNext(new ChatResponse(List.of(
                    new Generation(new AssistantMessage("回滚后继续")))))
                    .orThrow();
            upstream.tryEmitComplete().orThrow();
            assertThat(completed.get(5, TimeUnit.SECONDS)).hasSize(1);
            assertThat(jdbc.queryForMap("SELECT content,generation_status FROM messages WHERE conversation_id=? AND role=2", id))
                    .containsEntry("content", "回滚后继续").containsEntry("generation_status", 2);
            assertThat(jdbc.queryForObject("SELECT message_count FROM conversations WHERE id=?", Integer.class, id)).isEqualTo(2);
        } finally {
            completed.cancel(true);
        }
    }

    @Test
    void 准备事务提交前取消_已提交问答保存取消状态且不启动模型() throws Exception {
        var user = testUsers.createPair().userA();
        long id = createConversation(testJwt.authorize(user));
        var inserted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var realMapper = sqlSession.getMapper(MessageMapper.class);
        Mockito.doAnswer(invocation -> {
            Message message = invocation.getArgument(0);
            int rows = realMapper.insert(message);
            inserted.countDown();
            // 控制准备事务窗口，保证取消与数据库提交重叠；中断由取消清理处理。
            boolean released = false;
            while (!released) {
                try {
                    released = release.await(5, TimeUnit.SECONDS);
                    if (!released) throw new IllegalStateException("等待准备事务释放超时");
                } catch (InterruptedException expected) {
                    // 取消会中断准备线程，继续完成已开始的短事务以检验提交后的清理。
                }
            }
            return rows;
        }).when(messages).insert(ArgumentMatchers.argThat(
                (Message message) -> message.getRole() == 2));
        var subscription = messageService.createStream(new CurrentActor(user.getId()),
                chatRequest(id, "问题")).subscribe();
        try {
            assertThat(inserted.await(5, TimeUnit.SECONDS)).isTrue();
            subscription.dispose();
            release.countDown();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertThat(jdbc.queryForObject("SELECT generation_status FROM messages WHERE conversation_id=? AND role=2",
                            Integer.class, id)).isEqualTo(4));
            assertThat(jdbc.queryForObject("SELECT message_count FROM conversations WHERE id=?", Integer.class, id)).isEqualTo(2);
            Mockito.verifyNoInteractions(model);
        } finally {
            release.countDown();
            subscription.dispose();
        }
    }

    @Test
    void 取消后终态保存失败_保留生成中状态且拒绝下一次生成() throws Exception {
        var user = testUsers.createPair().userA();
        var actor = new CurrentActor(user.getId());
        long id = createConversation(testJwt.authorize(user));
        var delta = new CountDownLatch(1);
        var failed = new CountDownLatch(1);
        Mockito.doReturn(Flux.just(new ChatResponse(
                List.of(new Generation(
                        new AssistantMessage("部分内容")))))
                .concatWith(Flux.never())).when(model)
                .stream(ArgumentMatchers.any(Prompt.class));
        Mockito.doAnswer(invocation -> {
            failed.countDown();
            throw new IllegalStateException("模拟取消保存失败");
        }).when(messages).finishAssistant(ArgumentMatchers.anyLong(), ArgumentMatchers.eq(user.getId()),
                ArgumentMatchers.eq(id), ArgumentMatchers.eq("部分内容"), ArgumentMatchers.eq(4), ArgumentMatchers.eq("[]"));
        var subscription = messageService.createStream(actor, chatRequest(id, "问题")).subscribe(event -> delta.countDown());
        try {
            assertThat(delta.await(5, TimeUnit.SECONDS)).isTrue();
            subscription.dispose();
            assertThat(failed.await(5, TimeUnit.SECONDS)).isTrue();
            Assertions.assertThatThrownBy(() -> messageService.createStream(actor, chatRequest(id, "继续"))
                            .collectList().block(Duration.ofSeconds(5)))
                    .isInstanceOf(BusinessException.class)
                    .extracting(error -> ((BusinessException) error).getErrorCode())
                    .isEqualTo(ErrorCode.CONVERSATION_GENERATING);
            assertThat(jdbc.queryForMap("SELECT content,generation_status FROM messages WHERE conversation_id=? AND role=2", id))
                    .containsEntry("content", "").containsEntry("generation_status", 1);
        } finally {
            subscription.dispose();
            conversationService.delete(actor, id);
        }
    }

    @Test
    void HTTP客户端断开_取消上游并保存已经接收的内容() throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        long id = createConversation(token);
        var cancelled = new AtomicBoolean();
        Mockito.doReturn(Flux.interval(Duration.ofMillis(30))
                .map(sequence -> new ChatResponse(List.of(
                        new Generation(new AssistantMessage("增量")))))
                .doOnCancel(() -> cancelled.set(true))).when(model)
                .stream(ArgumentMatchers.any(Prompt.class));
        var request = HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + port + ApiClient.PREFIX + "/messages/chat"))
                .timeout(Duration.ofSeconds(10))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"conversationId\":" + id + ",\"message\":\"问题\"}"))
                .build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            assertThat(response.statusCode()).isEqualTo(200);
            try (var body = response.body()) {
                assertThat(body.readNBytes(16)).isNotEmpty();
            }
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                assertThat(cancelled.get()).isTrue();
                var answer = jdbc.queryForMap("SELECT content,generation_status FROM messages WHERE conversation_id=? AND role=2", id);
                assertThat(answer).containsEntry("generation_status", 4);
                assertThat((String) answer.get("content")).contains("增量");
            });
        }
    }

    @Test
    void 终态保存持有行锁时删除_两项事务完成且没有遗留消息() throws Exception {
        var user = testUsers.createPair().userA();
        var actor = new CurrentActor(user.getId());
        long id = createConversation(testJwt.authorize(user));
        var saving = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var deleting = new CountDownLatch(1);
        var realMapper = sqlSession.getMapper(MessageMapper.class);
        Mockito.doAnswer(invocation -> {
            int rows = realMapper.finishAssistant(invocation.getArgument(0), invocation.getArgument(1),
                    invocation.getArgument(2), invocation.getArgument(3), invocation.getArgument(4), invocation.getArgument(5));
            saving.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("等待终态事务释放超时");
            return rows;
        }).when(messages).finishAssistant(ArgumentMatchers.anyLong(), ArgumentMatchers.eq(user.getId()),
                ArgumentMatchers.eq(id), ArgumentMatchers.anyString(), ArgumentMatchers.eq(2), ArgumentMatchers.eq("[]"));
        var completed = messageService.createStream(actor, chatRequest(id, "问题")).collectList().toFuture();
        try (var pool = Executors.newSingleThreadExecutor()) {
            assertThat(saving.await(5, TimeUnit.SECONDS)).isTrue();
            var deleted = pool.submit(() -> {
                deleting.countDown();
                conversationService.delete(actor, id);
            });
            try {
                assertThat(deleting.await(5, TimeUnit.SECONDS)).isTrue();
                Assertions.assertThatThrownBy(() -> deleted.get(100, TimeUnit.MILLISECONDS))
                        .isInstanceOf(TimeoutException.class);
            } finally {
                release.countDown();
            }
            completed.get(5, TimeUnit.SECONDS);
            deleted.get(5, TimeUnit.SECONDS);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM messages WHERE conversation_id=?", Integer.class, id)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM conversations WHERE id=?", Integer.class, id)).isZero();
        } finally {
            release.countDown();
            completed.cancel(true);
        }
    }

    @Test
    void 助手占位写入失败_整轮消息与计数和标题共同回滚() throws Exception {
        var user = testUsers.createPair().userA();
        long id = createConversation(testJwt.authorize(user));
        var before = jdbc.queryForMap("SELECT message_count,title FROM conversations WHERE id=?", id);
        Mockito.doThrow(new IllegalStateException("模拟助手写入失败")).when(messages)
                .insert(ArgumentMatchers.argThat((Message m) -> m.getRole() == 2));
        Assertions.assertThatThrownBy(() -> messageService.createStream(
                new CurrentActor(user.getId()), chatRequest(id, "问题")).collectList().block(Duration.ofSeconds(5)))
                .hasMessage("模拟助手写入失败");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM messages WHERE conversation_id=?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForMap("SELECT message_count,title FROM conversations WHERE id=?", id)).isEqualTo(before);
        Mockito.verify(model, Mockito.never())
                .stream(ArgumentMatchers.any(Prompt.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 终态写入或提交失败_数据库回滚且内存保持生成中(boolean commitFailure) throws Exception {
        var user = testUsers.createPair().userA();
        long id = createConversation(testJwt.authorize(user));
        var realMapper = sqlSession.getMapper(MessageMapper.class);
        var failure = new IllegalStateException("模拟终态保存失败");
        Mockito.doAnswer(invocation -> {
            int rows = realMapper.finishAssistant(invocation.getArgument(0), invocation.getArgument(1),
                    invocation.getArgument(2), invocation.getArgument(3), invocation.getArgument(4), invocation.getArgument(5));
            if (commitFailure) {
                TransactionSynchronizationManager.registerSynchronization(
                        new TransactionSynchronization() {
                            @Override
                            public void beforeCommit(boolean readOnly) {
                                throw failure;
                            }
                        });
                return rows;
            }
            throw failure;
        }).when(messages).finishAssistant(ArgumentMatchers.anyLong(), ArgumentMatchers.anyLong(),
                ArgumentMatchers.anyLong(), ArgumentMatchers.anyString(), ArgumentMatchers.anyInt(), ArgumentMatchers.anyString());

        var flow = messageService.createStream(new CurrentActor(user.getId()), chatRequest(id, "问题"));
        assertThat(flow.blockLast(Duration.ofSeconds(5)).event()).isEqualTo("error");
        assertThat(jdbc.queryForMap("SELECT content,generation_status FROM messages WHERE conversation_id=? AND role=2", id))
                .containsEntry("content", "").containsEntry("generation_status", 1);
        var inserted = ArgumentCaptor.forClass(Message.class);
        Mockito.verify(messages, Mockito.times(2)).insert(inserted.capture());
        var answer = inserted.getAllValues().stream().filter(message -> message.getRole() == 2).findFirst().orElseThrow();
        assertThat(answer.getGenerationStatus()).isEqualTo(1);
        assertThat(answer.getToolCalls()).isNull();
        assertThat(jdbc.queryForObject("SELECT message_count FROM conversations WHERE id=?", Integer.class, id)).isEqualTo(2);
        Mockito.verify(messages).finishAssistant(answer.getId(), user.getId(), id,
                ExternalAiStubConfig.FIXED_REPLY, 2, "[]");
        conversationService.delete(new CurrentActor(user.getId()), id);
    }

    @Test
    void 启动恢复_中断回复标记失败_保留已存内容并允许继续() throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        long id = createConversation(token);
        seedTurn(id, user.getId(), 1, "未完成的任务", "已保存的进度", 1);
        jdbc.update("UPDATE conversations SET message_count=2 WHERE id=?", id);
        ((MessageServiceImpl) messageService).recoverInterruptedGenerations();
        assertThat(jdbc.queryForMap("SELECT content,generation_status FROM messages WHERE role=2"))
                .containsEntry("content", "已保存的进度").containsEntry("generation_status", 3);
        send(token, id, "继续");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"ragDocumentIds\":\"10\"}", "{\"ragDocumentIds\":10}", "{\"ragDocumentIds\":true}",
            "{\"ragDocumentIds\":{}}", "{\"ragDocumentIds\":[\"10\"]}", "{\"ragDocumentIds\":[10.0]}",
            "{\"ragDocumentIds\":[true]}", "{\"ragDocumentIds\":[1,null]}", "{\"ragDocumentIds\":[0]}",
            "{\"ragDocumentIds\":[-1]}", "{\"ragDocumentIds\":[9223372036854775808]}",
            "{\"ragDocumentIds\":[-9223372036854775809]}", "{\"useSystemKnowledge\":\"true\"}",
            "{\"useSystemKnowledge\":0}", "{\"useSystemKnowledge\":1}", "{\"useSystemKnowledge\":[]}"
    })
    void 非法检索配置_创建和更新返回参数错误且数据库保持原值(String config) throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long id = createConversation(token);
        String original = jdbc.queryForObject("SELECT config::text FROM conversations WHERE id=?", String.class, id);
        var created = api.post(token, "/conversations", "{\"config\":" + config + "}");
        ApiClient.assertProblem(created, 400, 1001);
        String key = config.contains("ragDocumentIds") ? "ragDocumentIds" : "useSystemKnowledge";
        assertThat(JsonPath.<String>read(created.getResponse().getContentAsString(), "$.detail")).contains(key);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM conversations", Integer.class)).isEqualTo(1);

        var updated = api.put(token, "/conversations/" + id + "/config", config);
        ApiClient.assertProblem(updated, 400, 1001);
        assertThat(JsonPath.<String>read(updated.getResponse().getContentAsString(), "$.detail")).contains(key);
        assertThat(jdbc.queryForObject("SELECT config::text FROM conversations WHERE id=?", String.class, id)).isEqualTo(original);
        Mockito.verifyNoInteractions(model);
    }

    @Test
    void 合法检索配置_局部更新保留省略字段_明确空值恢复缺省_空数组保留() throws Exception {
        String token = testJwt.authorize(testUsers.createPair().userA());
        long id = ApiClient.dataId(api.post(token, "/conversations", """
                {"config":{"useSystemKnowledge":true,"ragDocumentIds":[1,9223372036854775807,1],"model":"ignored"}}
                """));
        String path = "/conversations/" + id + "/config";
        String initial = ApiClient.requireOk(api.get(token, "/conversations/" + id));
        assertThat(JsonPath.<Map<String, Object>>read(initial, "$.data.config")).doesNotContainKey("model");
        ApiClient.requireOk(api.put(token, path, "{\"useSystemKnowledge\":false}"));
        String stored = jdbc.queryForObject("SELECT config::text FROM conversations WHERE id=?", String.class, id);
        assertThat(JsonPath.<List<Number>>read(stored, "$.ragDocumentIds"))
                .extracting(Number::longValue).containsExactly(1L, Long.MAX_VALUE, 1L);
        assertThat(JsonPath.<Boolean>read(stored, "$.useSystemKnowledge")).isFalse();

        ApiClient.requireOk(api.put(token, path, "{\"ragDocumentIds\":[]}"));
        stored = jdbc.queryForObject("SELECT config::text FROM conversations WHERE id=?", String.class, id);
        assertThat(JsonPath.<List<?>>read(stored, "$.ragDocumentIds")).isEmpty();
        assertThat(JsonPath.<Boolean>read(stored, "$.useSystemKnowledge")).isFalse();
        ApiClient.requireOk(api.put(token, path, "{\"useSystemKnowledge\":true}"));
        ApiClient.requireOk(api.put(token, path, "{\"ragDocumentIds\":null,\"useSystemKnowledge\":null}"));
        assertThat(jdbc.queryForMap("SELECT config->'ragDocumentIds' AS ids, config->>'useSystemKnowledge' AS flag FROM conversations WHERE id=?", id))
                .containsEntry("ids", null).containsEntry("flag", "false");

        long defaultId = ApiClient.dataId(api.post(token, "/conversations", "{\"config\":{}}"));
        long nullId = ApiClient.dataId(api.post(token, "/conversations", "{\"config\":{\"ragDocumentIds\":null,\"useSystemKnowledge\":null}}"));
        assertThat(jdbc.queryForObject("SELECT config = (SELECT config FROM conversations WHERE id=?) FROM conversations WHERE id=?",
                Boolean.class, defaultId, nullId)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"ragDocumentIds\":\"invalid\"}", "{\"useSystemKnowledge\":1}"})
    void 已存非法配置_更新返回系统错误_生成立即失败且不调用模型(String config) throws Exception {
        var user = testUsers.createPair().userA();
        String token = testJwt.authorize(user);
        long id = createConversation(token);
        jdbc.update("UPDATE conversations SET config=CAST(? AS jsonb) WHERE id=?", config, id);
        String original = jdbc.queryForObject("SELECT config::text FROM conversations WHERE id=?", String.class, id);
        ApiClient.assertProblem(api.put(token, "/conversations/" + id + "/config",
                "{\"useSystemKnowledge\":false,\"ragDocumentIds\":[]}"), 500, 1008);
        assertThat(jdbc.queryForObject("SELECT config::text FROM conversations WHERE id=?", String.class, id)).isEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM messages WHERE conversation_id=?", Integer.class, id)).isZero();

        Assertions.assertThatThrownBy(() -> messageService.createStream(
                new CurrentActor(user.getId()), chatRequest(id, "测试问题")).collectList().block())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("conversationId=" + id)
                .hasCauseInstanceOf(IllegalArgumentException.class);
        Mockito.verifyNoInteractions(model);
        assertThat(jdbc.queryForObject("SELECT generation_status FROM messages WHERE conversation_id=? AND role=2",
                Integer.class, id)).isEqualTo(3);
    }

    private void assertChatProblem(String token, long id, int status, int code) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + port + ApiClient.PREFIX + "/messages/chat"))
                .timeout(Duration.ofSeconds(10))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE + "," + MediaType.APPLICATION_PROBLEM_JSON_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"conversationId\":" + id + ",\"message\":\"问题\"}"))
                .build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
            assertThat(response.headers().firstValue("content-type").orElseThrow()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            assertThat(JsonPath.<Integer>read(response.body(), "$.code")).isEqualTo(code);
        }
    }

    private long createConversation(String token) throws Exception {
        return ApiClient.dataId(api.post(token, "/conversations", "{\"config\":{\"useSystemKnowledge\":false,\"ragDocumentIds\":[]}}"));
    }

    @LocalServerPort
    private int port;

    /**
     * 构建携带登录凭据的流式消息请求。
     * @param token 登录令牌
     * @param id 会话编号
     * @param question 用户问题
     * @return 发送至本机测试服务的请求
     */
    private HttpRequest streamRequest(String token, long id, String question) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + ApiClient.PREFIX + "/messages/chat"))
                .timeout(Duration.ofSeconds(10))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .header(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE)
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"conversationId\":" + id + ",\"message\":\"" + question + "\"}"))
                .build();
    }

    private String send(String token, long id, String question) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(streamRequest(token, id, question), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            return response.body();
        }
    }

    private ChatStreamRequest chatRequest(long id, String question) {
        var request = new ChatStreamRequest(id, question);

        return request;
    }

    private void seedTurn(long id, long userId, int turn, String question, String reply, int state) {
        long questionId = jdbc.queryForObject("INSERT INTO messages (conversation_id,user_id,role,content,sequence) VALUES (?,?,1,?,?) RETURNING id",
                Long.class, id, userId, question, turn * 2 - 1);
        jdbc.update("INSERT INTO messages (conversation_id,user_id,role,content,sequence,reply_to_message_id,generation_status) VALUES (?,?,2,?,?,?,?)",
                id, userId, reply, turn * 2, questionId, state);
    }
}

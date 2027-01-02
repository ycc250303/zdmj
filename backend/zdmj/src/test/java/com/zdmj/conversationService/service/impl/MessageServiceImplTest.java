package com.zdmj.conversationService.service.impl;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.model.PageDTO;
import com.zdmj.conversationService.dto.MessageHistory;
import com.zdmj.conversationService.dto.MessageResponse;
import com.zdmj.conversationService.entity.Conversation;
import com.zdmj.conversationService.entity.Message;
import com.zdmj.conversationService.enums.MessageGenerationStatusEnum;
import com.zdmj.conversationService.enums.MessageRoleEnum;
import com.zdmj.conversationService.mapper.ConversationMapper;
import com.zdmj.conversationService.mapper.MessageMapper;
import com.zdmj.conversationService.service.ConversationService;
import java.time.Clock;
import java.util.List;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class MessageServiceImplTest {

    private final CurrentActor actor = new CurrentActor(1L);

    @Mock
    private MessageMapper messageMapper;
    @Mock
    private ConversationService conversationService;
    @Mock
    private ConversationMapper conversationMapper;
    @Mock
    private TransactionTemplate transactionTemplate;

    private MessageServiceImpl messageService;

    @BeforeEach
    void setUp() {
        messageService = new MessageServiceImpl(messageMapper, conversationService, conversationMapper,
                transactionTemplate, Clock.systemUTC());
    }

    @Test
    void getMessages_limitCapped100_shouldReturnCappedPage() {
        Page<Message> mpPage = new Page<>(1, 100);
        Message message = new Message();
        message.setRole(MessageRoleEnum.ASSISTANT.getCode());
        mpPage.setRecords(List.of(message));
        mpPage.setTotal(5);
        doReturn(mpPage).when(messageMapper).selectPageByConversationId(any(Page.class), eq(201L));

        PageDTO<MessageResponse> page = messageService.getMessagesByConversationId(actor, 201L, 1, 500);

        assertEquals(100, page.getLimit());
        assertEquals(1, page.getPage());
        assertEquals(5L, page.getTotal());
        assertEquals(1, page.getList().size());
        var response = page.getList().getFirst();
        assertEquals(2, response.role());
        Assertions.assertThat(response.toolCalls()).isEmpty();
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
    void beginGeneration_按指定轮数读取原始历史_保留角色和空回复() {
        var conversation = new Conversation();
        conversation.setUseSystemKnowledge(true);
        conversation.setRagDocumentIds(new Long[]{9L, 4L});
        var question = new Message();
        question.setRole(MessageRoleEnum.USER.getCode());
        question.setContent("上轮问题");
        var answer = new Message();
        answer.setRole(MessageRoleEnum.ASSISTANT.getCode());
        answer.setContent("");
        answer.setGenerationStatus(MessageGenerationStatusEnum.FAILED.getCode());
        stubHistory(conversation, List.of(question, answer));
        doReturn(4).when(conversationMapper).incrementMessageCountAndGet(eq(201L), eq(1L), eq(2), any());
        Mockito.doAnswer(invocation -> {
            Message message = invocation.getArgument(0);
            message.setId(message.getSequence().longValue());
            return 1;
        }).when(messageMapper).insert(any(Message.class));

        var snapshot = messageService.beginGeneration(actor, 201L, "新问题", 3);

        assertEquals(4L, snapshot.assistantMessageId());
        assertEquals(List.of(9L, 4L), snapshot.config().ragDocumentIds());
        assertTrue(snapshot.config().useSystemKnowledge());
        Assertions.assertThat(snapshot.history()).containsExactly(
                new MessageHistory(MessageRoleEnum.USER, "上轮问题"),
                new MessageHistory(MessageRoleEnum.ASSISTANT, ""));
        var order = Mockito.inOrder(messageMapper);
        order.verify(messageMapper).selectContextHistory(1L, 201L, 3);
        var inserted = org.mockito.ArgumentCaptor.forClass(Message.class);
        order.verify(messageMapper, times(2)).insert(inserted.capture());
        assertEquals(3L, inserted.getAllValues().getFirst().getId());
        assertEquals(3L, inserted.getValue().getReplyToMessageId());
    }

    @ParameterizedTest
    @CsvSource({"1,历史回复仍在生成", "99,助手回复生成状态非法：99", ",助手回复生成状态非法：null"})
    void beginGeneration_历史回复状态无效时拒绝写入(Integer status, String expectedMessage) {
        var answer = new Message();
        answer.setRole(MessageRoleEnum.ASSISTANT.getCode());
        answer.setGenerationStatus(status);
        stubHistory(new Conversation(), List.of(answer));

        var failure = assertThrows(IllegalStateException.class,
                () -> messageService.beginGeneration(actor, 201L, "新问题", 3));

        assertEquals(expectedMessage, failure.getMessage());
        verify(conversationMapper, never()).incrementMessageCountAndGet(anyLong(), anyLong(), anyInt(), any());
        verify(messageMapper, never()).insert(any(Message.class));
    }

    /**
     * 模拟锁定会话后读取指定历史消息的事务，无返回值。
     *
     * @param conversation 已锁定的会话
     * @param history 历史问答记录
     */
    private void stubHistory(Conversation conversation, List<Message> history) {
        Mockito.when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(new SimpleTransactionStatus());
        });
        doReturn(conversation).when(conversationMapper).selectOwnedForUpdate(201L, 1L);
        doReturn(history).when(messageMapper).selectContextHistory(1L, 201L, 3);
    }

    @Test
    void 生成参数非法_拒绝在事务中读写() {
        assertThrows(IllegalArgumentException.class, () -> messageService.beginGeneration(actor, 201L, "问题", 0));
        assertThrows(IllegalArgumentException.class, () -> messageService.finishGeneration(actor, 201L, 4L, "",
                MessageGenerationStatusEnum.PROCESSING, List.of()));
        Mockito.verifyNoInteractions(transactionTemplate, messageMapper, conversationMapper);
    }
}

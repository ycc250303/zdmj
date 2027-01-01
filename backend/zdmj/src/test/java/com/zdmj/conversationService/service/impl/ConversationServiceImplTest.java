package com.zdmj.conversationService.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.conversationService.dto.ConversationConfig;
import com.zdmj.common.config.WebMvcConfig;
import tools.jackson.databind.json.JsonMapper;
import com.zdmj.conversationService.dto.ConversationDeletedEvent;
import com.zdmj.conversationService.dto.ConversationResponse;
import com.zdmj.conversationService.entity.Conversation;
import com.zdmj.conversationService.mapper.ConversationMapper;
import com.zdmj.conversationService.mapper.MessageMapper;
import java.math.BigInteger;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证会话创建、归属检查、标题维护及检索配置的业务规则。 */
@ExtendWith(MockitoExtension.class)
class ConversationServiceImplTest {

    private static final ConversationConfig ENABLE_SYSTEM = new ConversationConfig(true, null);

    private final JsonMapper json = WebMvcConfig.httpMapper(new JsonMapper());
    private final CurrentActor actor = new CurrentActor(1L);

    @Mock
    private ConversationMapper conversationMapper;
    @Mock
    private MessageMapper messageMapper;

    @Mock
    private ApplicationEventPublisher events;

    private ConversationServiceImpl conversationService;

    @BeforeEach
    void setUp() {
        conversationService = new ConversationServiceImpl(conversationMapper, messageMapper, events, Clock.system(ZoneId.of("Asia/Shanghai")));
    }

    @Test
    void createConversation_withConfig_shouldReturnConversationAndMessageCountZero() {
        var config = new ConversationConfig(true, List.of(1L, 2L));

        doAnswer(invocation -> {
            Conversation saved = invocation.getArgument(0);
            saved.setId(1L);
            return 1;
        }).when(conversationMapper).insert(any(Conversation.class));

        ConversationResponse actual = conversationService.create(actor, config);

        assertEquals(1L, actual.id());
        assertEquals(1L, actual.userId());
        assertEquals(0, actual.messageCount());
        assertTrue(actual.config().useSystemKnowledge());
        assertEquals(List.of(1L, 2L), actual.config().ragDocumentIds());
        verify(conversationMapper).insert(any(Conversation.class));
    }

    @Test
    void createConversation_saveFailed_shouldThrow9001() {
        when(conversationMapper.insert(any(Conversation.class))).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> conversationService.create(actor, new ConversationConfig(false, null)));

        assertEquals(ErrorCode.CONVERSATION_CREATE_FAILED.getCode(), ex.getCode());
        assertEquals(ErrorCode.CONVERSATION_CREATE_FAILED.getMessage(), ex.getMessage());
        verify(conversationMapper).insert(any(Conversation.class));
    }

    @Test
    void createConversation_withAllDocuments_shouldKeepNullRangeAndZeroMessageCount() {
        doAnswer(invocation -> {
            Conversation saved = invocation.getArgument(0);
            saved.setId(2L);
            return 1;
        }).when(conversationMapper).insert(any(Conversation.class));

        ConversationResponse actual = conversationService.create(actor, new ConversationConfig(false, null));

        assertEquals(1L, actual.userId());
        assertEquals(0, actual.messageCount());
        assertEquals(new ConversationConfig(false, null), actual.config());
        verify(conversationMapper).insert(any(Conversation.class));
    }

    @Test
    void getById_idNull_shouldThrow1001() {
        BusinessException ex = assertThrows(BusinessException.class, () -> conversationService.getById(actor, null));

        assertEquals(ErrorCode.VALIDATION_ERROR.getCode(), ex.getCode());
        assertEquals("会话ID不能为空", ex.getMessage());
        verify(conversationMapper, never()).selectById(any());
    }

    @Test
    void getById_dbHitAuthorized_shouldReturnConversation() {
        Conversation db = new Conversation();
        db.setId(11L);
        db.setUserId(1L);
        when(conversationMapper.selectById(11L)).thenReturn(db);

        ConversationResponse out = conversationService.getById(actor, 11L);

        assertEquals(11L, out.id());
        verify(conversationMapper).selectById(11L);
    }

    @Test
    void getById_noPermission_shouldThrow1003() {
        Conversation other = new Conversation();
        other.setId(12L);
        other.setUserId(2L);
        when(conversationMapper.selectById(12L)).thenReturn(other);

        BusinessException ex = assertThrows(BusinessException.class, () -> conversationService.getById(actor, 12L));

        assertEquals(ErrorCode.NO_PERMISSION.getCode(), ex.getCode());
        assertEquals(ErrorCode.NO_PERMISSION.getMessage(), ex.getMessage());
        verify(conversationMapper).selectById(12L);
    }

    @Test
    void login_getById_notFound_shouldThrow9003() {
        when(conversationMapper.selectById(13L)).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class, () -> conversationService.getById(actor, 13L));

        assertEquals(ErrorCode.CONVERSATION_NOT_FOUND.getCode(), ex.getCode());
        assertEquals(ErrorCode.CONVERSATION_NOT_FOUND.getMessage(), ex.getMessage());
        verify(conversationMapper).selectById(13L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"标", "😀"})
    void 手工标题超过容量_返回参数错误并且不访问数据库(String unit) {
        BusinessException failure = assertThrows(BusinessException.class,
                () -> conversationService.updateTitle(actor, 1L, unit.repeat(256)));
        assertEquals(1001, failure.getCode());
        Mockito.verifyNoInteractions(conversationMapper);
    }

    @Test
    void updateTitle_titleBlank_shouldThrow1001() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> conversationService.updateTitle(actor, 1L, "   "));

        assertEquals(ErrorCode.VALIDATION_ERROR.getCode(), ex.getCode());
        assertEquals("会话标题不能为空", ex.getMessage());
        verify(conversationMapper, never()).updateTitleByIdAndUserId(any(), any(), any(), any(LocalDateTime.class));
    }

    @Test
    void updateTitle_shouldTrimAndUpdate() {
        Conversation owned = new Conversation();
        owned.setId(15L);
        owned.setUserId(1L);
        owned.setMessageCount(4);
        when(conversationMapper.selectIdentity(15L)).thenReturn(owned);
        when(conversationMapper.selectById(15L)).thenReturn(refreshedTitle());
        when(conversationMapper.updateTitleByIdAndUserId(eq(15L), eq(1L), eq("new title"), any(LocalDateTime.class))).thenReturn(1);

        ConversationResponse out = conversationService.updateTitle(actor, 15L, "  new title  ");

        assertEquals("new title", out.title());
        assertEquals(4, out.messageCount());
        verify(conversationMapper).updateTitleByIdAndUserId(eq(15L), eq(1L), eq("new title"), any(LocalDateTime.class));
    }

    @Test
    void updateTitle_noPermission_shouldThrow1003() {
        Conversation other = new Conversation();
        other.setId(16L);
        other.setUserId(2L);
        when(conversationMapper.selectIdentity(16L)).thenReturn(other);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> conversationService.updateTitle(actor, 16L, "new"));

        assertEquals(ErrorCode.NO_PERMISSION.getCode(), ex.getCode());
        assertEquals(ErrorCode.NO_PERMISSION.getMessage(), ex.getMessage());
        verify(conversationMapper, never()).updateTitleByIdAndUserId(any(), any(), any(), any(LocalDateTime.class));
    }

    @Test
    void updateTitle_updateFailed_shouldThrow9004() {
        Conversation owned = new Conversation();
        owned.setId(17L);
        owned.setUserId(1L);
        when(conversationMapper.selectIdentity(17L)).thenReturn(owned);
        when(conversationMapper.updateTitleByIdAndUserId(eq(17L), eq(1L), eq("updated"), any(LocalDateTime.class))).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> conversationService.updateTitle(actor, 17L, "updated"));

        assertEquals(ErrorCode.CONVERSATION_UPDATE_FAILED.getCode(), ex.getCode());
        assertEquals(ErrorCode.CONVERSATION_UPDATE_FAILED.getMessage(), ex.getMessage());
        verify(conversationMapper).updateTitleByIdAndUserId(eq(17L), eq(1L), eq("updated"), any(LocalDateTime.class));
    }

    @Test
    void removeFailed_whenDelete_shouldThrow9002() {
        Conversation owned = new Conversation();
        owned.setId(21L);
        owned.setUserId(1L);
        when(conversationMapper.selectIdentity(21L)).thenReturn(owned);
        when(conversationMapper.selectOwnedForUpdate(21L, 1L)).thenReturn(owned);
        when(messageMapper.delete(any(Wrapper.class))).thenReturn(0);
        when(conversationMapper.delete(any(Wrapper.class))).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class, () -> conversationService.delete(actor, 21L));

        assertEquals(ErrorCode.CONVERSATION_DELETE_FAILED.getCode(), ex.getCode());
        assertEquals(ErrorCode.CONVERSATION_DELETE_FAILED.getMessage(), ex.getMessage());
        verify(messageMapper).delete(any(Wrapper.class));
        verify(conversationMapper).delete(any(Wrapper.class));
    }

    @Test
    void delete_shouldLockConversationAndClearMessages() {
        Conversation owned = new Conversation();
        owned.setId(24L);
        owned.setUserId(1L);
        when(conversationMapper.selectIdentity(24L)).thenReturn(owned);
        when(messageMapper.delete(any(Wrapper.class))).thenReturn(3);
        when(conversationMapper.delete(any(Wrapper.class))).thenReturn(1);

        when(conversationMapper.selectOwnedForUpdate(24L, 1L)).thenReturn(owned);
        conversationService.delete(actor, 24L);
        verify(events).publishEvent(new ConversationDeletedEvent(actor, 24L));

        verify(conversationMapper).selectOwnedForUpdate(24L, 1L);
        verify(messageMapper).delete(any(Wrapper.class));
        verify(conversationMapper).delete(any(Wrapper.class));
    }

    @Test
    void update_delete_noPermission_shouldThrow1003() {
        Conversation other = new Conversation();
        other.setId(22L);
        other.setUserId(2L);
        when(conversationMapper.selectIdentity(22L)).thenReturn(other);

        BusinessException ex = assertThrows(BusinessException.class, () -> conversationService.delete(actor, 22L));

        assertEquals(ErrorCode.NO_PERMISSION.getCode(), ex.getCode());
        assertEquals(ErrorCode.NO_PERMISSION.getMessage(), ex.getMessage());
        verify(conversationMapper, never()).delete(any(Wrapper.class));
        verify(messageMapper, never()).delete(any(Wrapper.class));
    }

    @Test
    void updateConfig_whenIdle_shouldReplaceEntireScope() {
        Conversation owned = new Conversation();
        owned.setId(23L);
        owned.setUserId(1L);
        owned.setMessageCount(0);
        var locked = new Conversation();
        locked.setMessageCount(0);
        locked.setUseSystemKnowledge(true);
        Conversation refreshed = new Conversation();
        refreshed.setId(23L);
        refreshed.setUserId(1L);
        refreshed.setMessageCount(0);
        refreshed.setRagDocumentIds(new Long[]{1L, 2L});
        refreshed.setConfigVersion(1L);
        when(conversationMapper.selectIdentity(23L)).thenReturn(owned);
        when(conversationMapper.selectById(23L)).thenReturn(refreshed);
        when(conversationMapper.selectOwnedForUpdate(23L, 1L)).thenReturn(locked);
        when(conversationMapper.updateConfigByIdAndUserId(eq(23L), eq(1L), any(), any(LocalDateTime.class))).thenReturn(1);

        ConversationResponse out = conversationService.updateConfig(actor, 23L,
                new ConversationConfig(false, List.of(1L, 2L)), 0L);

        assertFalse(out.config().useSystemKnowledge());
        assertEquals(1L, out.configVersion());
        ArgumentCaptor<Conversation> configCaptor = ArgumentCaptor.forClass(Conversation.class);
        verify(conversationMapper).updateConfigByIdAndUserId(eq(23L), eq(1L), configCaptor.capture(), any(LocalDateTime.class));
        assertFalse(configCaptor.getValue().isUseSystemKnowledge());
        assertEquals(List.of(1L, 2L), List.of(configCaptor.getValue().getRagDocumentIds()));
        assertEquals(0L, configCaptor.getValue().getConfigVersion());
        var order = Mockito.inOrder(conversationMapper);
        order.verify(conversationMapper).selectIdentity(23L);
        order.verify(conversationMapper).selectOwnedForUpdate(23L, 1L);
        order.verify(conversationMapper).updateConfigByIdAndUserId(eq(23L), eq(1L), any(), any(LocalDateTime.class));
        order.verify(conversationMapper).selectById(23L);
    }

    @Test
    void updateConfig_afterFirstMessage_shouldThrow9006() {
        Conversation owned = new Conversation();
        owned.setId(25L);
        owned.setUserId(1L);
        owned.setMessageCount(0);
        var locked = new Conversation();
        locked.setMessageCount(2);
        when(conversationMapper.selectIdentity(25L)).thenReturn(owned);
        when(conversationMapper.selectOwnedForUpdate(25L, 1L)).thenReturn(locked);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> conversationService.updateConfig(actor, 25L, ENABLE_SYSTEM, 0L));

        assertEquals(ErrorCode.CONVERSATION_CONFIG_LOCKED.getCode(), ex.getCode());
        verify(conversationMapper, never()).updateConfigByIdAndUserId(any(), any(), any(), any(LocalDateTime.class));
    }

    @Test
    void updateConfig_deletedBeforeLock_shouldReturnNotFound() {
        Conversation owned = new Conversation();
        owned.setUserId(actor.userId());
        when(conversationMapper.selectIdentity(23L)).thenReturn(owned);

        BusinessException failure = assertThrows(BusinessException.class,
                () -> conversationService.updateConfig(actor, 23L, ENABLE_SYSTEM, 0L));

        assertEquals(ErrorCode.CONVERSATION_NOT_FOUND.getCode(), failure.getCode());
        verify(conversationMapper).selectOwnedForUpdate(23L, 1L);
        verify(conversationMapper, never()).updateConfigByIdAndUserId(any(), any(), any(), any(LocalDateTime.class));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    void updateConfig_unexpectedRowsAfterLock_shouldFailImmediately(int rows) {
        Conversation owned = new Conversation();
        owned.setMessageCount(0);
        owned.setUserId(actor.userId());
        when(conversationMapper.selectIdentity(23L)).thenReturn(owned);
        when(conversationMapper.selectOwnedForUpdate(23L, 1L)).thenReturn(owned);
        when(conversationMapper.updateConfigByIdAndUserId(eq(23L), eq(1L), any(), any(LocalDateTime.class))).thenReturn(rows);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> conversationService.updateConfig(actor, 23L, ENABLE_SYSTEM, 0L));

        assertTrue(failure.getMessage().contains("conversationId=23"));
        assertTrue(failure.getMessage().contains("rows=" + rows));
        verify(conversationMapper).selectIdentity(23L);
    }

    @Test
    void updateConfig_invalidRequest_shouldRejectBeforeWriting() {
        BusinessException error = assertThrows(BusinessException.class,
                () -> conversationService.updateConfig(actor, 23L, null, 0L));
        assertEquals(ErrorCode.VALIDATION_ERROR.getCode(), error.getCode());
        Mockito.verifyNoInteractions(conversationMapper);
    }

    @Test
    void updateConfig_staleVersion_shouldRejectBeforeWriting() {
        Conversation owned = new Conversation();
        owned.setUserId(actor.userId());
        owned.setMessageCount(0);
        owned.setConfigVersion(1L);
        when(conversationMapper.selectIdentity(23L)).thenReturn(owned);
        when(conversationMapper.selectOwnedForUpdate(23L, 1L)).thenReturn(owned);
        var error = assertThrows(BusinessException.class,
                () -> conversationService.updateConfig(actor, 23L, ENABLE_SYSTEM, 0L));
        assertEquals(ErrorCode.CONVERSATION_CONFIG_CONFLICT.getCode(), error.getCode());
        verify(conversationMapper, never()).updateConfigByIdAndUserId(any(), any(), any(), any());
    }

    @Test
    void integerIds_shouldKeepOrderDuplicatesAndLongBoundary() {
        List<Object> raw = List.of((byte) 1, (short) 2, 3, 4L, BigInteger.valueOf(Long.MAX_VALUE), 3);
        List<Long> expected = List.of(1L, 2L, 3L, 4L, Long.MAX_VALUE, 3L);
        ConversationConfig config = json.readValue(json.writeValueAsString(
                Map.of("useSystemKnowledge", false, "ragDocumentIds", raw)), ConversationConfig.class);
        assertEquals(expected, config.ragDocumentIds());
        doAnswer(invocation -> {
            Conversation saved = invocation.getArgument(0);
            saved.setId(1L);
            return 1;
        }).when(conversationMapper).insert(any(Conversation.class));
        assertEquals(expected, conversationService.create(actor, config).config().ragDocumentIds());
    }

    @Test
    void explicitNullAndEmptyIds_shouldPreserveRetrievalSemantics() {
        var all = json.readValue("{\"ragDocumentIds\":null,\"useSystemKnowledge\":false}", ConversationConfig.class);
        assertEquals(new ConversationConfig(false, null), all);
        var none = json.readValue("{\"ragDocumentIds\":[],\"useSystemKnowledge\":false}", ConversationConfig.class);
        assertEquals(List.of(), none.ragDocumentIds());
    }

    private static Conversation refreshedTitle() {
        Conversation refreshed = new Conversation();
        refreshed.setId(15L);
        refreshed.setUserId(1L);
        refreshed.setTitle("new title");
        refreshed.setMessageCount(4);
        return refreshed;
    }
}

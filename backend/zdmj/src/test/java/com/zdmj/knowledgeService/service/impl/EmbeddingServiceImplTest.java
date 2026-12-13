package com.zdmj.knowledgeService.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.embedding.EmbeddingModel;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;

/** 验证嵌入入口的身份检查、文本校验和平台模型调用契约。 */
@ExtendWith(MockitoExtension.class)
class EmbeddingServiceImplTest {

    @Mock
    private EmbeddingModel embeddingModel;

    @Test
    void embed_whenActorMissing_shouldThrowNotLogin() {
        EmbeddingServiceImpl embeddingService = embeddingService();

        BusinessException missingActor = assertThrows(BusinessException.class,
                () -> embeddingService.embed(null, List.of("hello")));

        assertEquals(ErrorCode.USER_NOT_LOGIN.getCode(), missingActor.getCode());
        verify(embeddingModel, never()).embed(anyList());
    }

    @Test
    void embed_whenTextsBlank_shouldThrowBeforeCallingModel() {
        EmbeddingServiceImpl embeddingService = embeddingService();

        assertThrows(IllegalArgumentException.class, () -> embeddingService.embed(new CurrentActor(1L), null));
        assertThrows(IllegalArgumentException.class, () -> embeddingService.embed(new CurrentActor(1L), List.of()));
        assertThrows(IllegalArgumentException.class, () -> embeddingService.embed(new CurrentActor(1L), List.of(" ")));
        verify(embeddingModel, never()).embed(anyList());
    }

    @Test
    void embed_shouldDelegateToPlatformModel() {
        when(embeddingModel.embed(anyList())).thenReturn(List.of(new float[] {0.1f}));
        EmbeddingServiceImpl embeddingService = embeddingService();

        List<float[]> vectors = embeddingService.embed(new CurrentActor(1L), List.of("hello"));

        assertEquals(1, vectors.size());
        assertEquals(0.1f, vectors.get(0)[0]);
        verify(embeddingModel).embed(List.of("hello"));
    }

    @Test
    void embed_whenResultCountMismatches_shouldThrow() {
        when(embeddingModel.embed(anyList())).thenReturn(List.of());
        EmbeddingServiceImpl embeddingService = embeddingService();

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> embeddingService.embed(new CurrentActor(1L), List.of("hello")));

        assertEquals("嵌入结果数量与文本数量不一致", ex.getMessage());
    }

    @Test
    void 系统资料复用平台模型() {
        when(embeddingModel.embed(List.of("系统资料"))).thenReturn(List.of(new float[] {1}));
        assertEquals(1, embeddingService().embedSystem(List.of("系统资料")).size());
        verify(embeddingModel).embed(List.of("系统资料"));
    }

    private EmbeddingServiceImpl embeddingService() {
        return new EmbeddingServiceImpl(embeddingModel);
    }
}

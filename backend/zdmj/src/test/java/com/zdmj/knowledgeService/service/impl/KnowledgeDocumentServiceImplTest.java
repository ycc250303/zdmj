package com.zdmj.knowledgeService.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.zdmj.common.config.TimeConfiguration;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.knowledgeService.service.KnowledgeFileStorageService;
import com.zdmj.knowledgeService.dto.StoredFile;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentRequest;
import com.zdmj.knowledgeService.entity.KnowledgeDocument;
import com.zdmj.knowledgeService.enums.KnowledgeScopeEnum;
import com.zdmj.knowledgeService.mapper.KnowledgeDocumentMapper;
import com.zdmj.knowledgeService.mapper.KnowledgeVectorMapper;
import com.zdmj.knowledgeService.service.KnowledgeEmbeddingService;
import java.util.*;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.ErrorResponseException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KnowledgeDocumentServiceImplTest {
    private final CurrentActor actor = new CurrentActor(1L);
    private final KnowledgeDocumentMapper mapper = mock(KnowledgeDocumentMapper.class);
    private final KnowledgeEmbeddingService embedding = mock(KnowledgeEmbeddingService.class);
    private final KnowledgeFileStorageService files = mock(KnowledgeFileStorageService.class);
    private final KnowledgeVectorMapper vectors = mock(KnowledgeVectorMapper.class);

    @BeforeAll static void init() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), KnowledgeDocument.class);
    }

    private KnowledgeDocumentServiceImpl service() {
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        return new KnowledgeDocumentServiceImpl(mapper, embedding, files, vectors, new TransactionTemplate(manager), new TimeConfiguration().applicationClock());
    }

    @Test void 无权查看文档_不读取原文件() {
        KnowledgeDocument document = document(1);
        document.setUserId(2L);
        when(mapper.selectById(9L)).thenReturn(document);
        assertThatThrownBy(() -> service().openDownload(actor, 9L)).isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(ErrorCode.KNOWLEDGE_DOCUMENT_NOT_FOUND.getCode());
        verifyNoInteractions(files);
    }

    @ParameterizedTest
    @EnumSource(value = KnowledgeScopeEnum.class, names = {"SYSTEM", "LEARNING_PATH"})
    void 系统范围文档不允许通过私有下载入口访问(KnowledgeScopeEnum scope) {
        KnowledgeDocument document = document(1);
        document.setScope(scope.getCode());
        when(mapper.selectById(9L)).thenReturn(document);
        assertThatThrownBy(() -> service().openDownload(actor, 9L)).isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(ErrorCode.KNOWLEDGE_DOCUMENT_NOT_FOUND.getCode());
        verifyNoInteractions(files);
    }

    @Test void 下载只允许原文件可用状态() {
        when(mapper.selectById(9L)).thenReturn(document(3));
        assertThatThrownBy(() -> service().openDownload(actor, 9L)).extracting("code")
                .isEqualTo(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT.getCode());
        verifyNoInteractions(files);
    }

    @Test void 删除磁盘失败_不删除数据库记录_保留原始原因() {
        KnowledgeDocument document = document(1);
        when(mapper.selectOwnedForUpdate(9L, 1L)).thenReturn(document);
        when(mapper.update(isNull(), any())).thenReturn(1);
        RuntimeException failure = new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE);
        doThrow(failure).when(files).delete(actor, document.getContent());
        assertThatThrownBy(() -> service().delete(actor, 9L)).isSameAs(failure);
        verify(vectors, never()).deleteByDocumentIdAndUserId(any(), any());
        verify(mapper, never()).delete(any(Wrapper.class));
    }

    @Test void 删除中记录可继续删除_同时清理待写入和旧原文件() {
        KnowledgeDocument document = document(3);
        document.getMetadata().put("pendingKey", "new");
        document.getMetadata().put("retiredFile", "old");
        when(mapper.selectOwnedForUpdate(9L, 1L)).thenReturn(document);
        when(mapper.update(isNull(), any())).thenReturn(1);
        when(mapper.delete(any(Wrapper.class))).thenReturn(1);
        service().delete(actor, 9L);
        var order = inOrder(files, vectors, mapper);
        order.verify(files).delete(actor, document.getContent());
        order.verify(files).delete(actor, "new");
        order.verify(files).delete(actor, "old");
        order.verify(vectors).deleteByDocumentIdAndUserId(9L, 1L);
        order.verify(mapper).delete(any(Wrapper.class));
    }

    @Test void 正在写入的文档不能删除() {
        when(mapper.selectOwnedForUpdate(9L, 1L)).thenReturn(document(0));
        assertThatThrownBy(() -> service().delete(actor, 9L)).extracting("code")
                .isEqualTo(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT.getCode());
        verifyNoInteractions(files, vectors);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void 上传保存失败_不执行向量化_文档记录保留(boolean businessFailure) {
        var file = new MockMultipartFile("file", "a.md", "text/markdown", "text".getBytes());
        var target = new StoredFile("user-1/" + "a".repeat(32) + ".md", "a.md", 4L, "text/markdown");
        when(files.prepare(actor, file)).thenReturn(target);
        when(mapper.insert(any(KnowledgeDocument.class))).thenAnswer(invocation -> {
            invocation.<KnowledgeDocument>getArgument(0).setId(9L); return 1;
        });
        RuntimeException failure = businessFailure
                ? new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE, "文件写入不可用")
                : new IllegalStateException("internal database information");
        ErrorCode expected = businessFailure ? ErrorCode.FILE_STORAGE_UNAVAILABLE : ErrorCode.SYSTEM_EXCEPTION;
        doThrow(failure).when(files).save(actor, target, file);
        assertThatThrownBy(() -> service().create(actor, request("学习路径"), file))
                .isInstanceOfSatisfying(ErrorResponseException.class, response -> {
                    assertThat(response.getCause()).isSameAs(failure);
                    assertThat(response.getStatusCode()).isEqualTo(expected.getHttpStatus());
                    assertThat(response.getBody().getProperties()).containsEntry("documentId", 9L)
                            .containsEntry("code", expected.getCode());
                    assertThat(response.getBody().getDetail())
                            .isEqualTo(businessFailure ? failure.getMessage() : expected.getMessage());
                });
        verifyNoInteractions(embedding);
        verify(mapper).update(isNull(), any());
    }

    @Test void 向量化失败_保留已确认原文件状态及文档编号() {
        var file = new MockMultipartFile("file", "a.md", "text/markdown", "text".getBytes());
        var target = new StoredFile("user-1/" + "a".repeat(32) + ".md", "a.md", 4L, "text/markdown");
        when(files.prepare(actor, file)).thenReturn(target);
        when(files.save(actor, target, file)).thenReturn("hash");
        when(mapper.insert(any(KnowledgeDocument.class))).thenAnswer(invocation -> {
            invocation.<KnowledgeDocument>getArgument(0).setId(9L); return 1;
        });
        when(mapper.selectOwnedForUpdate(9L, 1L)).thenReturn(document(0));
        when(mapper.selectById(9L)).thenReturn(document(1));
        when(mapper.update(isNull(), any())).thenReturn(1);
        var failure = new IllegalStateException("模型处理失败");
        doThrow(failure).when(embedding).vectorizeAndStore(actor, 9L);

        assertThatThrownBy(() -> service().create(actor, request("学习路径"), file))
                .isInstanceOfSatisfying(ErrorResponseException.class, response -> {
                    assertThat(response.getCause()).isSameAs(failure);
                    assertThat(response.getBody().getProperties()).containsEntry("documentId", 9L);
                });
        // 1.只执行文件确认更新，向量化失败不追加文件失败状态更新
        verify(mapper, times(1)).update(isNull(), any());
        verify(files, never()).delete(any(), any());
    }

    @Test void 失败状态写入异常_保留文件保存原始原因和附加原因() {
        var file = new MockMultipartFile("file", "a.md", "text/markdown", "text".getBytes());
        var target = new StoredFile("user-1/" + "a".repeat(32) + ".md", "a.md", 4L, "text/markdown");
        when(files.prepare(actor, file)).thenReturn(target);
        when(mapper.insert(any(KnowledgeDocument.class))).thenAnswer(invocation -> {
            invocation.<KnowledgeDocument>getArgument(0).setId(9L); return 1;
        });
        var failure = new IllegalStateException("文件写入失败");
        var markingFailure = new IllegalStateException("数据库不可用");
        doThrow(failure).when(files).save(actor, target, file);
        when(mapper.update(isNull(), any())).thenThrow(markingFailure);

        assertThatThrownBy(() -> service().create(actor, request("学习路径"), file))
                .isInstanceOfSatisfying(ErrorResponseException.class, response -> {
                    assertThat(response.getCause()).isSameAs(failure);
                    assertThat(response.getCause().getSuppressed()).containsExactly(markingFailure);
                    assertThat(response.getBody().getProperties()).containsEntry("documentId", 9L);
                });
        verifyNoInteractions(embedding, vectors);
    }

    @Test void 标题修改保留文件元数据_公开结果不暴露内部清理标识() {
        KnowledgeDocument document = document(1);
        document.getMetadata().put("retiredFile", "internal");
        when(mapper.selectOwnedForUpdate(9L, 1L)).thenReturn(document);
        when(mapper.selectById(9L)).thenReturn(document);
        when(mapper.update(isNull(), any())).thenReturn(1);
        var result = service().update(actor, request("职业规划"), null);
        assertThat(result.content()).isEqualTo("/knowledge-document/9/download");
        assertThat(result.metadata()).containsEntry("fileName", "a.md").doesNotContainKey("retiredFile");
        verifyNoInteractions(files, embedding, vectors);
    }

    @Test void 更新提交原文件_向量化进行中拒绝替换_不写入文件或向量() {
        var file = new MockMultipartFile("file", "a.md", "text/markdown", "text".getBytes());
        var target = new StoredFile("user-1/" + "b".repeat(32) + ".md", "a.md", 4L, "text/markdown");
        KnowledgeDocument document = document(1);
        document.setEmbeddingStatus(2);
        when(files.prepare(actor, file)).thenReturn(target);
        when(mapper.selectOwnedForUpdate(9L, 1L)).thenReturn(document);

        assertThatThrownBy(() -> service().update(actor, request("新标题"), file))
                .isInstanceOf(BusinessException.class).extracting("code")
                .isEqualTo(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT.getCode());
        verify(files, never()).save(any(), any(), any());
        verify(mapper, never()).update(isNull(), any());
        verifyNoInteractions(embedding, vectors);
    }

    @Test void 非法标题拒绝() {
        var request = request(" ");
        assertThatThrownBy(() -> service().create(actor, request, null)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(files);
    }

    private KnowledgeDocument document(int state) {
        var d = new KnowledgeDocument();
        d.setId(9L); d.setUserId(1L); d.setScope(KnowledgeScopeEnum.USER.getCode());
        d.setContent("user-1/" + "a".repeat(32) + ".md");
        d.setTitle("Java项目"); d.setFileStatus(state); d.setEmbeddingStatus(3);
        d.setMetadata(new LinkedHashMap<>(Map.of("fileName", "a.md", "fileSize", 4L, "contentType", "text/markdown")));
        return d;
    }

    private KnowledgeDocumentRequest request(String title) {
        var r = new KnowledgeDocumentRequest(9L, title, null);    return r;
    }
}

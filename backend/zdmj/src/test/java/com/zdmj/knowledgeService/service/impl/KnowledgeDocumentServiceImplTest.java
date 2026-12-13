package com.zdmj.knowledgeService.service.impl;

import com.zdmj.common.config.TimeConfiguration;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.knowledgeService.service.KnowledgeFileStorageService;
import com.zdmj.knowledgeService.dto.StoredFile;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentRequest;
import com.zdmj.knowledgeService.entity.KnowledgeDocument;
import com.zdmj.knowledgeService.enums.KnowledgeEmbeddingStatusEnum;
import com.zdmj.knowledgeService.enums.KnowledgeScopeEnum;
import com.zdmj.knowledgeService.mapper.KnowledgeDocumentMapper;
import com.zdmj.knowledgeService.mapper.KnowledgeVectorMapper;
import com.zdmj.knowledgeService.service.KnowledgeEmbeddingService;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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

    private KnowledgeDocumentServiceImpl service() {
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        return new KnowledgeDocumentServiceImpl(mapper, embedding, files, vectors, new TransactionTemplate(manager), new TimeConfiguration().applicationClock());
    }

    @Test void 无权查看文档_不读取原文件() {
        when(mapper.findOwned(9L, 1L)).thenReturn(null);
        assertThatThrownBy(() -> service().download(actor, 9L)).isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(ErrorCode.KNOWLEDGE_DOCUMENT_NOT_FOUND.getCode());
        verifyNoInteractions(files);
    }

    @Test void 下载只允许原文件可用状态() {
        when(mapper.findOwned(9L, 1L)).thenReturn(document(3));
        assertThatThrownBy(() -> service().download(actor, 9L)).extracting("code")
                .isEqualTo(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT.getCode());
        verifyNoInteractions(files);
    }

    @Test void 删除磁盘失败_不删除数据库记录_保留原始原因() {
        KnowledgeDocument document = document(1);
        when(mapper.startDelete(eq(9L), eq(1L), any())).thenReturn(document);
        RuntimeException failure = new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE);
        doThrow(failure).when(files).delete(actor, document.getContent());
        assertThatThrownBy(() -> service().delete(actor, 9L)).isSameAs(failure);
        verify(vectors, never()).deleteByDocumentIdAndUserId(any(), any());
        verify(mapper, never()).deleteOwned(9L, 1L, document.getContent());
    }

    @Test void 删除中记录可继续删除_同时清理待写入和旧原文件() {
        KnowledgeDocument document = document(3);
        document.getMetadata().put("pendingKey", "new");
        document.getMetadata().put("retiredFile", "old");
        when(mapper.startDelete(eq(9L), eq(1L), any())).thenReturn(document);
        when(mapper.deleteOwned(9L, 1L, document.getContent())).thenReturn(1);
        service().delete(actor, 9L);
        var order = inOrder(files, vectors, mapper);
        order.verify(files).delete(actor, document.getContent());
        order.verify(files).delete(actor, "new");
        order.verify(files).delete(actor, "old");
        order.verify(vectors).deleteByDocumentIdAndUserId(9L, 1L);
        order.verify(mapper).deleteOwned(9L, 1L, document.getContent());
    }

    @Test void 正在写入的文档不能删除() {
        when(mapper.findOwned(9L, 1L)).thenReturn(document(0));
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
        when(mapper.insertDocument(eq(1L), eq(target.key()), any(), any(), any())).thenReturn(9L);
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
        verify(mapper).failFile(eq(9L), eq(1L), eq(target.key()), isNull(), any());
    }

    @Test void 保存文件请求不调用模型_返回等待处理的统一响应() {
        var file = new MockMultipartFile("file", "a.md", "text/markdown", "text".getBytes());
        var target = new StoredFile("user-1/" + "a".repeat(32) + ".md", "a.md", 4L, "text/markdown");
        when(files.prepare(actor, file)).thenReturn(target);
        when(files.save(actor, target, file)).thenReturn("hash");
        when(mapper.insertDocument(eq(1L), eq(target.key()), any(), any(), any())).thenReturn(9L);
        var document = document(1);
        document.setEmbeddingStatus(1);
        when(mapper.confirmFile(eq(9L), eq(1L), eq(target.key()), eq("hash"), any())).thenReturn(document);
        var result = service().create(actor, request("学习路径"), file);
        assertThat(result.embeddingStatus()).isEqualTo("PENDING");
        assertThat(result.searchable()).isFalse();
        verifyNoInteractions(embedding);
    }

    @Test void 失败状态写入异常_保留文件保存原始原因和附加原因() {
        var file = new MockMultipartFile("file", "a.md", "text/markdown", "text".getBytes());
        var target = new StoredFile("user-1/" + "a".repeat(32) + ".md", "a.md", 4L, "text/markdown");
        when(files.prepare(actor, file)).thenReturn(target);
        when(mapper.insertDocument(eq(1L), eq(target.key()), any(), any(), any())).thenReturn(9L);
        var failure = new IllegalStateException("文件写入失败");
        var markingFailure = new IllegalStateException("数据库不可用");
        doThrow(failure).when(files).save(actor, target, file);
        when(mapper.failFile(eq(9L), eq(1L), eq(target.key()), isNull(), any())).thenThrow(markingFailure);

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
        when(mapper.edit(eq(9L), eq(1L), isNull(), eq("职业规划"), any(), any())).thenReturn(document);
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
        when(mapper.findOwned(9L, 1L)).thenReturn(document);

        assertThatThrownBy(() -> service().update(actor, request("新标题"), file))
                .isInstanceOf(BusinessException.class).extracting("code")
                .isEqualTo(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT.getCode());
        verify(files, never()).save(any(), any(), any());
        verify(mapper).startReplace(eq(9L), eq(1L), eq(target.key()), any());
        verifyNoInteractions(embedding, vectors);
    }

    @Test void 非法标题拒绝() {
        var request = request(" ");
        assertThatThrownBy(() -> service().create(actor, request, null)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(files);
    }

    @Test
    void 文件失败登记发生冲突_保留原始原因和文档编号() {
        var file = new MockMultipartFile("file", "a.md", "text/markdown", "text".getBytes());
        var target = new StoredFile("user-1/" + "a".repeat(32) + ".md", "a.md", 4L, "text/markdown");
        when(files.prepare(actor, file)).thenReturn(target);
        when(mapper.insertDocument(eq(1L), eq(target.key()), any(), any(), any())).thenReturn(9L);
        var cause = new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE);
        doThrow(cause).when(files).save(actor, target, file);
        when(mapper.failFile(eq(9L), eq(1L), eq(target.key()), isNull(), any())).thenReturn(0);

        assertThatThrownBy(() -> service().create(actor, request("文档"), file))
                .isInstanceOfSatisfying(ErrorResponseException.class, failure -> {
                    assertThat(failure.getCause()).isSameAs(cause);
                    assertThat(failure.getBody().getProperties()).containsEntry("documentId", 9L);
                    assertThat(cause.getSuppressed()).singleElement()
                            .isInstanceOf(BusinessException.class).extracting("code")
                            .isEqualTo(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT.getCode());
                });
        verifyNoInteractions(embedding, vectors);
    }

    @Test
    void 旧文件清理期间文档发生替换_拒绝覆盖后续元数据() {
        KnowledgeDocument snapshot = document(1);
        snapshot.getMetadata().put("retiredFile", "old");
        when(mapper.findOwned(9L, 1L)).thenReturn(snapshot);

        assertThatThrownBy(() -> service().retry(actor, 9L))
                .isInstanceOf(BusinessException.class).extracting("code")
                .isEqualTo(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT.getCode());

        verify(files).delete(actor, "old");
        verify(mapper).clearRetired(eq(9L), eq(1L), eq(snapshot.getContent()), eq("old"), any());
        verifyNoInteractions(embedding, vectors);
    }

    @Test
    void 恢复失败替换时待处理标识变化_拒绝覆盖后续元数据() {
        KnowledgeDocument snapshot = document(2);
        snapshot.getMetadata().put("pendingKey", "pending-old");
        when(mapper.findOwned(9L, 1L)).thenReturn(snapshot);

        assertThatThrownBy(() -> service().retry(actor, 9L))
                .isInstanceOf(BusinessException.class).extracting("code")
                .isEqualTo(ErrorCode.KNOWLEDGE_DOCUMENT_STATE_CONFLICT.getCode());

        verify(files).delete(actor, "pending-old");
        verify(mapper).restoreFile(eq(9L), eq(1L), eq(snapshot.getContent()), eq("pending-old"), any());
        verifyNoInteractions(embedding, vectors);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4})
    void 响应转换保持状态类型并隐藏内部文件信息(int embeddingStatus) {
        KnowledgeDocument document = document(2);
        document.setEmbeddingStatus(embeddingStatus);
        document.getMetadata().putAll(Map.of("pendingKey", "pending", "pendingFile", Map.of(),
                "pendingTitle", "title", "retiredFile", "retired"));

        when(mapper.findOwned(9L, 1L)).thenReturn(document);
        var view = service().get(actor, 9L);
        var edited = document(1);
        edited.setEmbeddingStatus(embeddingStatus);
        edited.getMetadata().put("retiredFile", "retired");
        when(mapper.edit(eq(9L), eq(1L), isNull(), any(), any(), any())).thenReturn(edited);
        var response = service().update(actor, request("编辑标题"), null);
        assertThat(response.metadata()).doesNotContainKey("retiredFile");
        assertThatThrownBy(() -> response.metadata().clear()).isInstanceOf(UnsupportedOperationException.class);

        assertThat(response.embeddingStatus()).isEqualTo(KnowledgeEmbeddingStatusEnum.fromCode(embeddingStatus).getName());
        assertThat(view.embeddingStatus()).isEqualTo(
                KnowledgeEmbeddingStatusEnum.fromCode(embeddingStatus).getName());
        assertThat(view.content()).isEqualTo("/knowledge-document/9/download");
        assertThat(view.metadata()).containsEntry("canRestoreOriginal", true)
                .doesNotContainKeys("pendingKey", "pendingFile", "pendingTitle", "retiredFile");
        assertThat(document.getMetadata()).containsKeys("pendingKey", "pendingFile", "pendingTitle", "retiredFile");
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
        return new KnowledgeDocumentRequest(9L, title, null);
    }
}

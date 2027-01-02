package com.zdmj.knowledgeService.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.knowledgeService.config.SystemKnowledgeImportConfig;
import com.zdmj.knowledgeService.dto.KnowledgeDocumentSource;
import com.zdmj.knowledgeService.dto.PreparedKnowledgeDocument;
import com.zdmj.knowledgeService.dto.SystemKnowledgeImportRequest;
import com.zdmj.knowledgeService.dto.SystemKnowledgeImportResult;
import com.zdmj.knowledgeService.dto.SystemKnowledgeImportSnapshot;
import com.zdmj.knowledgeService.dto.SystemKnowledgeSource;
import com.zdmj.knowledgeService.entity.KnowledgeDocument;
import com.zdmj.knowledgeService.entity.KnowledgeVector;
import com.zdmj.knowledgeService.enums.KnowledgeEmbeddingStatusEnum;
import com.zdmj.knowledgeService.enums.KnowledgeFileStatusEnum;
import com.zdmj.knowledgeService.enums.KnowledgeScopeEnum;
import com.zdmj.knowledgeService.mapper.KnowledgeDocumentMapper;
import com.zdmj.knowledgeService.mapper.KnowledgeVectorMapper;
import com.zdmj.knowledgeService.service.KnowledgeDocumentService;
import com.zdmj.knowledgeService.service.SystemKnowledgeImportService;
import com.zdmj.knowledgeService.service.KnowledgeEmbeddingService;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.support.TransactionTemplate;

/** 命令行增量导入；按成功入库摘要识别变化，新增和变更文档的向量准备成功后单事务发布。 */
@Slf4j
@RequiredArgsConstructor
public class SystemKnowledgeImportServiceImpl implements SystemKnowledgeImportService {
    private static final String REPOSITORY = "https://github.com/Snailclimb/JavaGuide";
    private static final String SOURCE_PREFIX = "javaguide:";
    private final SystemKnowledgeImportConfig sourceConfig;
    private final ObjectMapper objectMapper;
    private final KnowledgeDocumentMapper documents;
    private final KnowledgeVectorMapper vectors;
    private final KnowledgeEmbeddingService embeddingService;
    private final TransactionTemplate transactions;
    private final Clock clock;

    /**
     * 读取并校验清理全文，对比成功入库摘要，仅生成新增和变更文档的向量，再单事务发布。
     * @param request 运行编号及清单摘要，由服务器更新脚本提供
     * @return 数据库已提交的导入摘要，相同运行编号成功后直接返回已有摘要
     * @throws BusinessException 来源或正文非法、文件不可用或模型处理失败
     */
    @Override
    public SystemKnowledgeImportResult importDocuments(SystemKnowledgeImportRequest request) {
        // 1.核对当前清单与已发布的文档，识别同一批次重试
        long started = System.nanoTime();
        List<SystemKnowledgeSource> sources = readSources(request);
        SystemKnowledgeImportSnapshot baseline = snapshot(false);
        SystemKnowledgeImportResult existing = findCommitted(request, sources, baseline);
        if (existing != null) { return existing; }
        // 2.在事务外准备向量，按清单排除仍需保留的文档
        Map<String, KnowledgeDocument> removed = new HashMap<>(baseline.documents());
        Map<SystemKnowledgeSource, PreparedKnowledgeDocument> prepared = new LinkedHashMap<>();
        for (var source : sources) {
            if (Thread.currentThread().isInterrupted()) { throw new IllegalStateException("系统导入已中断"); }
            KnowledgeDocument previous = removed.remove(source.document().key());
            prepared.put(source, embeddingService.prepare(previous, source.document()));
        }
        // 3.整批提交成功后，按本次实际发布的资料记录变化
        SystemKnowledgeImportResult result = transactions.execute(status ->
                publish(request, prepared, removed.values(), baseline));
        int added = 0, updated = 0, generated = 0;
        for (var entry : prepared.entrySet()) {
            var item = entry.getValue();
            if (item.reuseVectors()) { continue; }
            KnowledgeDocument previous = baseline.documents().get(item.source().key());
            if (previous == null) { added++; } else { updated++; }
            generated += item.chunkCount();
            log.info("系统资料文档发布成功: operationId={}, sourcePath={}, action={}, previousDocumentId={}, removedChunks={}, generatedChunks={}",
                    request.runId(), entry.getKey().path(), previous == null ? "ADDED" : "UPDATED",
                    previous == null ? null : previous.getId(), previous == null ? 0 : baseline.chunkIds().get(previous.getId()).size(), item.chunkCount());
        }
        for (var obsolete : removed.values()) {
            log.info("系统资料文档移除成功: operationId={}, sourcePath={}, documentId={}, removedChunks={}",
                    request.runId(), obsolete.getContent().substring(SOURCE_PREFIX.length()), obsolete.getId(),
                    baseline.chunkIds().get(obsolete.getId()).size());
        }
        log.info("系统资料增量发布成功: operationId={}, documents={}, chunks={}, added={}, updated={}, unchanged={}, removed={}, generatedChunks={}, elapsedMs={}",
                result.runId(), result.documents(), result.chunks(), added, updated, prepared.size() - added - updated,
                removed.size(), generated, (System.nanoTime() - started) / 1_000_000);
        return result;
    }

    /**
     * 核对相同运行编号是否已经完整提交，避免重复发布。
     * @param request 当前运行编号和清单摘要
     * @param sources 已校验的清单资料
     * @param baseline 本次导入前的文档及片段快照
     * @return 已提交的导入摘要，尚未提交时为空
     */
    private SystemKnowledgeImportResult findCommitted(SystemKnowledgeImportRequest request,
            List<SystemKnowledgeSource> sources, SystemKnowledgeImportSnapshot baseline) {
        var current = baseline.documents();
        if (current.values().stream().noneMatch(doc -> request.runId().equals(doc.getMetadata().get("importRunId")))) {
            return null;
        }
        if (current.size() != sources.size()) {
            throw new IllegalStateException("运行编号对应的系统资料文档数量与清单不一致");
        }
        int chunks = 0;
        for (var source : sources) {
            var doc = current.get(source.document().key());
            if (doc == null || !KnowledgeDocumentService.isSearchable(doc.getFileStatus(), doc.getEmbeddingStatus())
                    || !source.document().hash().equals(doc.getContentHash())
                    || !request.runId().equals(doc.getMetadata().get("importRunId"))
                    || !request.manifestHash().equals(doc.getMetadata().get("manifestHash"))) {
                throw new IllegalStateException("运行编号对应的系统资料提交记录不完整或清单摘要不一致");
            }
            chunks += doc.getChunkCount();
        }
        return new SystemKnowledgeImportResult(request.runId(), request.manifestHash(), sources.size(), chunks);
    }

    /**
     * 在同一事务内核对快照，发布整批资料并清理已移除的来源。
     * @param request 运行编号及清单摘要
     * @param prepared 已完成向量准备的全部资料，包含复用原片段的资料
     * @param removed 本次清单已移除的文档
     * @param baseline 生成向量前的文档及片段快照
     * @return 发布后的文档及片段统计
     */
    private SystemKnowledgeImportResult publish(SystemKnowledgeImportRequest request,
            Map<SystemKnowledgeSource, PreparedKnowledgeDocument> prepared, Collection<KnowledgeDocument> removed,
            SystemKnowledgeImportSnapshot baseline) {
        if (!baseline.equals(snapshot(true))) {
            throw new IllegalStateException("系统知识库文档或片段在向量生成期间发生变化，停止本次发布");
        }
        LocalDateTime completed = LocalDateTime.now(clock);
        int totalChunks = 0;
        for (var entry : prepared.entrySet()) {
            var source = entry.getKey();
            var item = entry.getValue();
            String key = item.source().key();
            KnowledgeDocument doc = baseline.documents().get(key);
            int previousChunks = doc == null ? 0 : baseline.chunkIds().get(doc.getId()).size();
            Map<String, Object> metadata = Map.of("source", "javaguide", "sourcePath", source.path(),
                    "sourceUrl", source.url(), "sourceCommit", source.commit(), "importRunId", request.runId(),
                    "manifestHash", request.manifestHash(), "docCategory", source.path().split("/")[1]);
            if (doc == null) {
                doc = new KnowledgeDocument();
                doc.setScope(KnowledgeScopeEnum.SYSTEM.getCode());
                doc.setUserId(null);
                doc.setContent(key);
                doc.setTitle(source.title());
                doc.setContentHash(source.document().hash());
                doc.setFileStatus(KnowledgeFileStatusEnum.READY.code());
                doc.setEmbeddingStatus(KnowledgeEmbeddingStatusEnum.SUCCESS.getCode());
                doc.setChunkCount(item.chunkCount());
                doc.setLastEmbeddedAt(completed);
                doc.setCreatedAt(completed);
                doc.setUpdatedAt(completed);
                doc.setMetadata(metadata);
                if (documents.insert(doc) != 1 || doc.getId() == null) { throw new IllegalStateException("系统文档新增数量非法"); }
            } else {
                var update = sourceUpdate(doc.getId(), key)
                        .set(KnowledgeDocument::getTitle, source.title())
                        .set(KnowledgeDocument::getContentHash, source.document().hash())
                        .set(KnowledgeDocument::getFileStatus, KnowledgeFileStatusEnum.READY.code())
                        .set(KnowledgeDocument::getEmbeddingStatus, KnowledgeEmbeddingStatusEnum.SUCCESS.getCode())
                        .set(KnowledgeDocument::getLastError, null)
                        .set(KnowledgeDocument::getUpdatedAt, completed)
                        .set(KnowledgeDocument::getMetadata, metadata,
                                "typeHandler=com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler");
                if (!item.reuseVectors()) {
                    update.set(KnowledgeDocument::getChunkCount, item.chunkCount())
                            .set(KnowledgeDocument::getLastEmbeddedAt, completed);
                }
                if (documents.update(null, update) != 1) {
                    throw new IllegalStateException("系统文档更新数量非法");
                }
            }
            if (!item.reuseVectors()) {
                embeddingService.replace(KnowledgeScopeEnum.SYSTEM, null, doc.getId(),
                        previousChunks, item.rows());
            }
            totalChunks += item.chunkCount();
        }
        for (var obsolete : removed) {
            embeddingService.delete(KnowledgeScopeEnum.SYSTEM, null, obsolete.getId(),
                    baseline.chunkIds().get(obsolete.getId()).size());
            if (documents.delete(sourceQuery().eq(KnowledgeDocument::getId, obsolete.getId())
                    .eq(KnowledgeDocument::getContent, obsolete.getContent())) != 1) {
                throw new IllegalStateException("系统文档删除数量非法");
            }
        }
        return new SystemKnowledgeImportResult(request.runId(), request.manifestHash(), prepared.size(), totalChunks);
    }

    /**
     * 读取本来源的文档和片段编号，核对可检索文档的实际片段数量。
     * @param lock 发布阶段是否按文档编号锁定记录
     * @return 用于比较向量生成前后数据的快照
     */
    private SystemKnowledgeImportSnapshot snapshot(boolean lock) {
        var query = sourceQuery().orderByAsc(KnowledgeDocument::getId);
        if (lock) { query.last("FOR UPDATE"); }
        Map<String, KnowledgeDocument> current = new HashMap<>();
        Map<Long, List<Long>> chunkIds = new HashMap<>();
        for (var doc : documents.selectList(query)) {
            current.put(doc.getContent(), doc);
            chunkIds.put(doc.getId(), new ArrayList<>());
        }
        if (!current.isEmpty()) {
            var chunks = vectors.selectList(new LambdaQueryWrapper<KnowledgeVector>()
                    .select(KnowledgeVector::getId, KnowledgeVector::getDocumentId)
                    .in(KnowledgeVector::getDocumentId, chunkIds.keySet()).orderByAsc(KnowledgeVector::getId));
            for (var chunk : chunks) { chunkIds.get(chunk.getDocumentId()).add(chunk.getId()); }
        }
        for (var doc : current.values()) {
            int actual = chunkIds.get(doc.getId()).size();
            if (doc.getEmbeddingStatus() == KnowledgeEmbeddingStatusEnum.SUCCESS.getCode()
                    && (actual == 0 || doc.getChunkCount() != actual)) {
                throw new IllegalStateException("系统知识库成功文档的实际片段数量与记录不一致，文档编号=" + doc.getId());
            }
        }
        chunkIds.replaceAll((id, ids) -> List.copyOf(ids));
        return new SystemKnowledgeImportSnapshot(current, chunkIds);
    }

    private static LambdaQueryWrapper<KnowledgeDocument> sourceQuery() {
        return new LambdaQueryWrapper<KnowledgeDocument>().eq(KnowledgeDocument::getScope, KnowledgeScopeEnum.SYSTEM.getCode())
                .isNull(KnowledgeDocument::getUserId).likeRight(KnowledgeDocument::getContent, SOURCE_PREFIX + "docs/");
    }

    private static LambdaUpdateWrapper<KnowledgeDocument> sourceUpdate(Long id, String key) {
        return new LambdaUpdateWrapper<KnowledgeDocument>().eq(KnowledgeDocument::getId, id)
                .eq(KnowledgeDocument::getScope, KnowledgeScopeEnum.SYSTEM.getCode())
                .isNull(KnowledgeDocument::getUserId).eq(KnowledgeDocument::getContent, key);
    }

    /**
     * 固定 current 的真实目录并读取不可变正文快照。
     * @param request 运行目录编号和清单摘要
     * @return 全部已验证资料，最多2000篇，每篇最多4MiB，正文总计最多100MiB
     * @throws BusinessException 清单、来源、路径或摘要非法，或服务器文件不可用
     */
    List<SystemKnowledgeSource> readSources(SystemKnowledgeImportRequest request) {
        try {
            Path root = Path.of(sourceConfig.root());
            if (!root.equals(root.toRealPath())) { throw invalid("资料根目录必须为真实绝对路径"); }
            Path versions = root.resolve("versions");
            requireDirectory(versions);
            Path directory = versions.resolve(request.runId());
            requireDirectory(directory);
            Path pointer = root.resolve("current");
            if (!Files.isSymbolicLink(pointer) || !pointer.toRealPath().equals(directory)) {
                throw invalid("运行编号必须指向当前成功资料");
            }
            byte[] manifest = readFile(directory.resolve("manifest.json"), 4 * 1024 * 1024);
            if (!hash(manifest).equals(request.manifestHash())) { throw invalid("清单摘要不一致"); }
            JsonNode json = objectMapper.readTree(manifest);
            String commit = text(json, "source_commit");
            if (!REPOSITORY.equals(text(json, "repository")) || !commit.matches("[0-9a-f]{40}")
                    || !"SHA-256".equals(text(json, "hash_algorithm"))) { throw invalid("清单来源非法"); }
            JsonNode documents = json.path("documents");
            if (!documents.isArray() || documents.isEmpty() || documents.size() > 2000) { throw invalid("清单文档数量非法"); }
            List<SystemKnowledgeSource> sources = new ArrayList<>();
            Set<String> names = new HashSet<>();
            long totalBytes = 0;
            for (JsonNode document : documents) {
                String name = text(document, "source_path");
                Path relative = Path.of(name);
                if (!name.startsWith("docs/") || !name.endsWith(".md") || name.contains("\\")
                        || !name.equals(relative.normalize().toString()) || !names.add(name)
                        || !name.equals(text(document, "output_path")) || !"SYSTEM".equals(text(document, "scope"))) {
                    throw invalid("资料路径或范围非法");
                }
                String title = text(document, "title"), digest = text(document, "content_hash");
                String url = REPOSITORY + "/blob/" + commit + "/" + name;
                if (title.isBlank() || title.length() > 500
                        || !url.equals(text(document, "source_url"))) { throw invalid("资料标题或来源非法"); }
                Path file = directory.resolve(relative);
                for (Path parent = file.getParent(); !parent.equals(directory); parent = parent.getParent()) {
                    requireDirectory(parent);
                }
                byte[] bytes = readFile(file, 4 * 1024 * 1024);
                totalBytes += bytes.length;
                if (totalBytes > 100L * 1024 * 1024 || !hash(bytes).equals(digest)) { throw invalid("正文容量超限或摘要不一致"); }
                // UTF-8 解码必须完整成功，防止非法字节被解析器替换。
                StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes));
                var source = new KnowledgeDocumentSource(SOURCE_PREFIX + name, digest,
                        () -> new ByteArrayInputStream(bytes));
                sources.add(new SystemKnowledgeSource(name, title, url, commit, source));
            }
            return List.copyOf(sources);
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.FILE_STORAGE_UNAVAILABLE, "系统资料读取失败", exception);
        }
    }

    static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }

    /**
     * 限定导入路径逐级经过真实目录，无返回值。
     * @param directory 当前检查的目录
     */
    private static void requireDirectory(Path directory) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw invalid("资料目录含符号链接或缺失");
        }
    }

    /**
     * 在容量上限内读取清单或正文，拒绝跟随符号链接。
     * @param path 受控目录下的文件
     * @param maxBytes 允许读取的最大字节数
     * @return 本次导入使用的文件快照
     */
    private static byte[] readFile(Path path, int maxBytes) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { throw invalid("资料必须为普通文件"); }
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(maxBytes + 1);
            if (bytes.length > maxBytes) { throw invalid("资料文件容量非法"); }
            return bytes;
        }
    }

    private static String text(JsonNode json, String name) {
        String value = json.path(name).textValue();
        if (value == null) { throw invalid("清单字段类型非法：" + name); }
        return value;
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.VALIDATION_ERROR, message);
    }
}

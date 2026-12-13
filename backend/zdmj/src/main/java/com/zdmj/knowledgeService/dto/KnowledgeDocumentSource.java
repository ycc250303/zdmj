package com.zdmj.knowledgeService.dto;

import java.io.InputStream;
import java.util.function.Supplier;

/**
 * 描述已校验的文档来源，延迟到确需重建向量时才打开正文。
 * @param key 服务端登记的个人文件标识或系统资料来源标识
 * @param hash 原文件或清理正文的 SHA-256 摘要
 * @param reader 由业务入口绑定用户身份和文件标识或系统正文快照，返回由调用方关闭的输入流
 */
public record KnowledgeDocumentSource(String key, String hash, Supplier<InputStream> reader) {
}

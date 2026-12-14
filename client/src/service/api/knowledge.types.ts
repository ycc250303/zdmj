/** 向量化状态枚举 */
export type EmbeddingStatus = 'PENDING' | 'RUNNING' | 'SUCCESS' | 'FAILED';

/** 创建知识文档 DTO */
export interface KnowledgeDocumentCreate {
  title: string;
  content: string;
}

/** 更新知识文档 DTO */
export interface KnowledgeDocumentUpdate extends KnowledgeDocumentCreate {
  id: number;
}

/** 知识文档响应 DTO (公开视图) */
export interface KnowledgeDocumentDTO {
  id: number;
  content: string;
  title: string;
  embeddingStatus: EmbeddingStatus | null;
  /** 当前文件及向量可用于检索 */
  searchable: boolean;
  /** 0 写入中、1 可用、2 写入失败、3 删除中 */
  fileStatus: 0 | 1 | 2 | 3;
  lastEmbeddedAt: string | null;
  lastError: string | null;
  metadata: {
    fileName: string;
    canRestoreOriginal: boolean;
    processingPending: boolean;
    replacing: boolean;
    cleanupPending: boolean;
  };
}

import { request } from '../request';
import type * as KnowledgeApi from './knowledge.types';

export type { KnowledgeApi };

/** 分页查询知识文档列表 */
export function fetchGetKnowledgeDocumentList(params?: Api.Common.PageQueryParams) {
  return request<Api.Common.PageDTO<KnowledgeApi.KnowledgeDocumentDTO>>({
    url: '/knowledge-document',
    method: 'get',
    params
  });
}

/** 创建知识文档 */
export function fetchCreateKnowledgeDocument(data: KnowledgeApi.KnowledgeDocumentCreate, file: File) {
  return request<KnowledgeApi.KnowledgeDocumentDTO>({
    url: '/knowledge-document',
    method: 'post',
    data: documentBody(data, file),
    timeout: 60000
  });
}

/** 更新知识文档 */
export function fetchUpdateKnowledgeDocument(data: KnowledgeApi.KnowledgeDocumentUpdate, file?: File) {
  return request<KnowledgeApi.KnowledgeDocumentDTO>({
    url: '/knowledge-document',
    method: 'put',
    data: documentBody(data, file),
    timeout: 60000
  });
}

/** 删除知识文档 */
export function fetchDeleteKnowledgeDocument(id: number) {
  return request<undefined>({ url: `/knowledge-document/${id}`, method: 'delete' });
}

/** 构建文档表单，文件标识由服务器生成。 */
function documentBody(data: KnowledgeApi.KnowledgeDocumentCreate | KnowledgeApi.KnowledgeDocumentUpdate, file?: File) {
  const body = new FormData();
  body.append('title', data.title);
  if (file) body.append('file', file);
  else body.append('content', data.content);
  if ('id' in data) body.append('id', String(data.id));
  return body;
}

/** 下载原文件，认证头由统一请求层提供。 */
export function fetchDownloadKnowledgeDocument(id: number) {
  return request<Blob, 'blob'>({ url: `/knowledge-document/${id}/download`, responseType: 'blob' });
}

/** 同步处理已保存的文件，或恢复未完成的文件操作。 */
export function fetchProcessKnowledgeDocument(id: number) {
  return request<KnowledgeApi.KnowledgeDocumentDTO>({
    url: `/knowledge-document/${id}/embedding`,
    method: 'post',
    timeout: 300000
  });
}

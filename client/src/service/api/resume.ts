import { request } from '../request';
import type * as ResumeApi from './resume.types';

/** * =====================================================================
 * TypeScript 类型定义区域 (DTOs)
 * 规范：与后端 OpenAPI Schema 严格对齐，保障数据结构在前端的强类型约束
 * =====================================================================
 */

export type { ResumeApi };

/** * =====================================================================
 * API 请求封装区域
 * 规范：统一使用 request() 进行调用，返回 Promise 响应
 * =====================================================================
 */

/** 当前用户简历列表。没有技能和经历时为空，有内容时为一条。 */
export function fetchGetResumeFullContentList() {
  return request<ResumeApi.ResumeContentDTO[]>({ url: '/resumes/content', method: 'get' });
}

/** 获取当前用户简历完整内容，空简历包含空列表与个人信息 */
export function fetchGetMyResumeContent() {
  return request<ResumeApi.ResumeContentDTO>({ url: '/resumes/me/content', method: 'get' });
}

/** 导入预览确认后整体替换当前用户简历内容。 */
export function fetchConfirmResumeImport(data: ResumeApi.ResumeContentSaveRequest) {
  return request<ResumeApi.ResumeContentDTO>({ url: '/resumes/import/content', method: 'put', data });
}

/** 识别简历纯文本，直接返回结构化结果（不写库） */
export function fetchParseResumeImport(data: ResumeApi.ResumeImportParseRequest) {
  return request<ResumeApi.ResumeImportParseResult>({
    url: '/resumes/import/parse',
    method: 'post',
    data,
    timeout: 300000
  });
}

/** 上传简历文件并识别。文件只随本次请求提交。 */
export function fetchParseResumeImportFile(file: File) {
  const formData = new FormData();
  formData.append('file', file);
  return request<ResumeApi.ResumeImportParseResult>({
    url: '/resumes/import/parse',
    method: 'post',
    data: formData,
    timeout: 300000
  });
}

/** 完整替换指定栏目，空列表清空；其他栏目保持原值。 */
export function fetchSaveResumeSection<K extends ResumeApi.ResumeSection>(
  section: K,
  data: ResumeApi.ResumeSectionPayloads[K]
) {
  const path = section === 'personalInfo' ? 'personal-info' : section;
  return request<ResumeApi.ResumeContentDTO>({ url: `/resumes/me/${path}`, method: 'put', data });
}

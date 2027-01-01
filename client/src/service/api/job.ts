import { request } from '../request';
import type * as JobApi from './job.types';

export type { JobApi };

/**
 * =====================================================================
 * API 请求封装区域
 * 规范：统一使用 request() 进行调用，返回 Promise 响应
 * =====================================================================
 */

/**
 * 查询岗位详情
 * 后端：GET /jobs/{id}
 */
export function fetchGetJobDetail(id: number | string) {
  return request<JobApi.JobListItem>({ url: `/jobs/${id}`, method: 'get' });
}

/** 分页查询岗位，多选条件按同名参数传递，例如 companySizes=1&companySizes=2。 */
export function fetchGetJobPage(query: JobApi.JobPageQuery) {
  return request<JobApi.PageResponse<JobApi.JobListItem>>({
    url: '/jobs',
    method: 'get',
    params: query,
    paramsSerializer: { indexes: null }
  });
}

/**
 * 创建岗位
 * 后端：POST /jobs
 */
export function fetchCreateJob(data: JobApi.JobCreate) {
  return request<JobApi.JobListItem>({ url: '/jobs', method: 'post', data });
}

/**
 * 更新岗位
 * 后端：PUT /jobs （请求体含 id）
 */
export function fetchUpdateJob(data: JobApi.JobUpdate) {
  return request<JobApi.JobListItem>({ url: '/jobs', method: 'put', data });
}

/**
 * 删除岗位
 * 后端：DELETE /jobs/{id}
 */
export function fetchDeleteJob(id: number | string) {
  return request({ url: `/jobs/${id}`, method: 'delete' });
}

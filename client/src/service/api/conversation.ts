import { request } from '../request';
import { type ApiErrorBody, parseApiErrorBody } from '../request/api-error';
import { getAuthorization } from '../request/shared';
import { toolCallStatuses } from './conversation.types';
import type * as ConversationApi from './conversation.types';

/**
 * =====================================================================
 * TypeScript 类型定义区域 (DTOs)
 * =====================================================================
 */

export type { ConversationApi };

/**
 * =====================================================================
 * API 请求封装区域
 * =====================================================================
 */

/** 创建会话 */
export function fetchCreateConversation(data: ConversationApi.ConversationConfig) {
  return request<ConversationApi.Conversation>({ url: '/conversations', method: 'post', data });
}

/** 分页查询会话，默认20条，上限100条。 */
export function fetchGetConversations(params?: Api.Common.PageQueryParams) {
  return request<ConversationApi.PageResult<ConversationApi.Conversation>>({
    url: '/conversations',
    method: 'get',
    params
  });
}

/** 根据ID查询会话 */
export function fetchGetConversationById(id: number) {
  return request<ConversationApi.Conversation>({ url: `/conversations/${id}`, method: 'get' });
}

/** 修改会话标题 */
export function fetchUpdateConversationTitle(id: number, title: string) {
  return request<ConversationApi.Conversation>({
    url: `/conversations/${id}/title`,
    method: 'put',
    params: { title }
  });
}

/** 更新会话检索配置（仅尚未发出首条消息时） */
export function fetchUpdateConversationConfig(
  id: number,
  config: ConversationApi.ConversationConfig,
  configVersion: number
) {
  return request<ConversationApi.Conversation>({
    url: `/conversations/${id}/config`,
    method: 'put',
    params: { configVersion },
    data: config
  });
}

/** 删除会话 */
export function fetchDeleteConversation(id: number) {
  return request<string>({ url: `/conversations/${id}`, method: 'delete' });
}

/** 分页查询会话消息列表 */
export function fetchGetMessages(params: ConversationApi.MessageQueryParams) {
  return request<ConversationApi.PageResult<ConversationApi.Message>>({
    url: '/messages',
    method: 'get',
    params
  });
}

interface ChatStreamHandlers {
  onMessage: (text: string) => void;
  onToolCall: (call: ConversationApi.ToolCallRecord) => void;
}

function chatStreamUrl() {
  const baseUrl = import.meta.env.VITE_SERVICE_BASE_URL || '/api';
  const useProxy = import.meta.env.DEV && import.meta.env.VITE_HTTP_PROXY === 'Y';
  return useProxy ? '/proxy-default/messages/chat' : `${baseUrl}/messages/chat`;
}

function chatStreamHeaders() {
  const headers: Record<string, string> = {
    'Content-Type': 'application/json'
  };
  const token = getAuthorization();
  if (token) {
    headers.Authorization = token;
  }
  return headers;
}

function chatError(body: ApiErrorBody, status = body.status) {
  const { msg } = parseApiErrorBody(body);
  return Object.assign(new Error(msg || '对话请求失败'), { response: { status, data: body } });
}

/** 开始事件携带执行中快照，超限等结束事件可以独立到达。 */
function parseToolCall(event: 'tool_start' | 'tool_end', payload: Partial<ConversationApi.ToolCallRecord>) {
  const { id, name, params, status, durationMs } = payload;
  if (
    !Number.isInteger(id) ||
    typeof name !== 'string' ||
    !params ||
    typeof params !== 'object' ||
    Array.isArray(params) ||
    !status ||
    !toolCallStatuses.includes(status) ||
    (event === 'tool_start') !== (status === 'RUNNING') ||
    (event === 'tool_start' ? durationMs !== null : !Number.isFinite(durationMs))
  ) {
    throw new Error('工具调用记录格式错误');
  }
  return payload as ConversationApi.ToolCallRecord;
}

/** 一次只处理一个完整事件，工具、错误和正文分别分发。 */
function emitChatEvent(frame: string, handlers: ChatStreamHandlers) {
  const lines = frame.split(/\r?\n/);
  const event = lines
    .find(line => line.startsWith('event:'))
    ?.slice(6)
    .trim();
  const data = lines
    .filter(line => line.startsWith('data:'))
    .map(line => line.slice(5))
    .join('\n');
  if (!event && !data) return;
  if (data.trim() === '[DONE]') return;

  const payload = JSON.parse(data);
  switch (event) {
    case 'delta': {
      const text = payload.choices?.[0]?.delta?.content;
      if (typeof text !== 'string') throw new Error('回答内容格式错误');
      handlers.onMessage(text);
      break;
    }
    case 'tool_start':
    case 'tool_end':
      handlers.onToolCall(parseToolCall(event, payload));
      break;
    case 'error':
      throw chatError(payload);
    default:
      throw new Error('无法识别的对话事件');
  }
}

/** 按空行划分事件，保留跨网络分片的 UTF-8 字符和未完整接收的事件。 */
async function readSseBody(body: NonNullable<Response['body']>, handlers: ChatStreamHandlers) {
  let buffer = '';
  await body.pipeThrough(new TextDecoderStream('utf-8', { fatal: true })).pipeTo(
    new WritableStream<string>({
      write(chunk) {
        const frames = (buffer + chunk).split(/\r?\n\r?\n/);
        buffer = frames.pop()!;
        frames.forEach(frame => emitChatEvent(frame, handlers));
      },
      close() {
        if (buffer.trim()) throw new Error('对话事件接收不完整');
      }
    })
  );
}

/** 发送流式消息。HTTP 与流内错误均交给调用方处理。 */
export async function fetchChatStream(data: ConversationApi.MessageDTO, handlers: ChatStreamHandlers) {
  const response = await fetch(chatStreamUrl(), {
    method: 'POST',
    headers: chatStreamHeaders(),
    body: JSON.stringify(data)
  });
  if (!response.ok) throw chatError(await response.json(), response.status);
  if (!response.body) throw new Error('对话响应缺少内容');
  await readSseBody(response.body, handlers);
}

/** 检索范围；null 表示全部，空数组表示关闭，非空数组保留顺序与重复编号。 */
export interface ConversationConfig {
  ragDocumentIds?: number[] | null;
  useSystemKnowledge?: boolean | null;
}

/** 会话 DTO */
export interface ConversationDTO {
  config?: ConversationConfig;
}

/** 会话实体 */
export interface Conversation {
  id: number;
  userId: number;
  title: string | null;
  config: ConversationConfig;
  messageCount?: number;
  lastMessageAt: string | null;
}

/** 消息 DTO */
export interface MessageDTO {
  conversationId: number;
  message: string;
}

export const toolCallStatuses = ['RUNNING', 'SUCCESS', 'FAILED', 'TIMEOUT', 'LIMIT_EXCEEDED', 'CANCELLED'] as const;

/** 同一轮回复中一次工具调用的最新记录。 */
export interface ToolCallRecord {
  id: number;
  name: string;
  params: Record<string, unknown>;
  status: (typeof toolCallStatuses)[number];
  durationMs: number | null;
}

/** 消息实体 */
export interface Message {
  id: number;
  conversationId: number;
  userId: number;
  role: number; // 1=user, 2=assistant, 3=system
  content: string;
  toolCalls: ToolCallRecord[];
  sequence: number;
  createdAt: string;
}

/** 分页查询参数 */
export type MessageQueryParams = Api.Common.PageQueryParams & {
  conversationId: number;
};

/** 分页结果 */
export type PageResult<T> = Api.Common.PageDTO<T>;

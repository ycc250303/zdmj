package com.zdmj.conversationService.dto;

import com.zdmj.conversationService.enums.ToolCallStatus;
import java.util.Map;

/**
 * 单次工具调用的展示快照，保存已校验的模型参数，不含服务端身份、工具结果或异常正文。
 *
 * @param id 本轮从 1 开始的调用序号，开始和结束事件共用
 * @param name 工具名称
 * @param params 已校验的工具参数，无参工具为空映射
 * @param status 当前执行状态
 * @param durationMs 已结束调用的耗时毫秒数，执行中为空
 */
public record ToolCallRecord(int id, String name, Map<String, Object> params, ToolCallStatus status, Long durationMs) {
}

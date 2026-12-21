package com.zdmj.agentService.dto;

/**
 * 保存单个工具在本轮准备阶段确定的可用性与环境信息，供所有模型调用复用。
 * @param available 本轮是否向模型开放工具
 * @param context 追加到系统提示词的环境信息，空字符串表示没有补充信息
 */
public record ToolPreparation(boolean available, String context) {
}

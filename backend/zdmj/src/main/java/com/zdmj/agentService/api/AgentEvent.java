package com.zdmj.agentService.api;

import org.springframework.util.Assert;

/**
 * 一轮回答的增量事件，每次携带一段回答正文或一次工具状态变化。
 *
 * @param text 回答正文片段，工具事件时为空
 * @param toolCall 工具执行快照，正文事件时为空
 */
public record AgentEvent(String text, ToolCallRecord toolCall) {
    /**
     * 构造仅有一种内容的事件。
     * @param text 回答文本片段
     * @param toolCall 单次工具调用记录
     */
    public AgentEvent {
        Assert.isTrue((text == null) != (toolCall == null), "事件必须且只能携带正文或工具记录");
    }

    /**
     * 创建回答增量，保留空格及换行。
     * @param text 模型生成的文本片段
     * @return 正文事件
     */
    public static AgentEvent delta(String text) {
        return new AgentEvent(text, null);
    }
}

package com.zdmj.llmService.api;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.util.Assert;

/**
 * 文本、结构化和流式调用共用的不可变模型输入。
 *
 * @param message 本轮用户消息或业务数据，历史中不重复追加
 * @param promptName 必填的 Langfuse 提示词完整名称
 * @param promptVars 提示词变量，构造时复制，变量对象由调用方保证稳定
 * @param history 按时间正序排列的历史消息，由调用方完成归属和窗口选择
 * @param historyNotice 服务端生成的历史完成情况说明，不包含异常详情
 */
public record ModelRequest(String message, String promptName, Map<String, Object> promptVars,
        List<ModelHistoryMessage> history, String historyNotice) {

    /**
     * 创建一次模型调用的输入快照，固定变量映射和历史消息的集合结构。
     *
     * @param message 当前问题或业务数据，Chat 模板通过变量填入
     * @param promptName 必填的 Langfuse 提示词完整名称
     * @param promptVars 提示词变量，允许为空，映射内的空值保持原样
     * @param history 非空且不含空元素的历史消息列表，顺序由调用方保证
     * @param historyNotice 非空的历史状态说明，无需说明时使用空字符串
     * @throws IllegalArgumentException 提示词名称为空或空白时抛出
     * @throws NullPointerException 历史列表、历史元素或历史状态说明为空时抛出
     */
    public ModelRequest {
        Assert.hasText(promptName, "提示词名称不能为空");
        promptVars = promptVars == null ? null
                : Collections.unmodifiableMap(new LinkedHashMap<>(promptVars));
        history = List.copyOf(Objects.requireNonNull(history, "历史消息不能为空"));
        Objects.requireNonNull(historyNotice, "历史状态说明不能为空");
    }

    /**
     * 创建无需历史消息的单次模型请求。
     *
     * @param message 本次用户输入
     * @param promptName 必填的 Langfuse 提示词完整名称
     * @param promptVars 提示词变量，允许为空
     */
    public ModelRequest(String message, String promptName, Map<String, Object> promptVars) {
        this(message, promptName, promptVars, List.of(), "");
    }
}

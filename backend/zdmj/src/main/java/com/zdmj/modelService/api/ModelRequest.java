package com.zdmj.modelService.api;

import java.util.List;
import java.util.Objects;

/**
 * 文本、结构化和流式调用共用的不可变模型输入。
 *
 * @param message 本轮用户消息或业务数据，历史中不重复追加
 * @param prompt 非空的提示词名称及本轮变量配置
 * @param history 按时间正序排列的历史消息，由调用方完成归属和窗口选择
 */
public record ModelRequest(String message, PromptSpec prompt,
        List<ModelHistoryMessage> history) {

    /**
     * 创建一次模型调用的输入快照，固定历史消息的集合结构。
     *
     * @param message 当前问题或业务数据，Chat 模板通过变量填入
     * @param prompt 非空的提示词配置，变量映射由该配置固定
     * @param history 非空且不含空元素的历史消息列表，顺序由调用方保证
     * @throws NullPointerException 提示词配置、历史列表或历史元素为空时抛出
     */
    public ModelRequest {
        Objects.requireNonNull(prompt, "提示词配置不能为空");
        history = List.copyOf(Objects.requireNonNull(history, "历史消息不能为空"));
    }

    /**
     * 创建无需历史消息的单次模型请求。
     *
     * @param message 本次用户输入
     * @param prompt 非空的提示词配置
     */
    public ModelRequest(String message, PromptSpec prompt) {
        this(message, prompt, List.of());
    }
}

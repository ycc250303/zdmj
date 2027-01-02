package com.zdmj.modelService.service;

import com.zdmj.modelService.dto.ModelRequest;

import com.zdmj.modelService.dto.PromptTemplate;

/** 获取生产提示词并为单次模型调用填充变量。 */
public interface PromptService {

    /**
     * 获取 Agent 使用的系统提示词，无需传入问题或检索资料。
     *
     * @return 生产版本的系统提示词及版本信息
     */
    PromptTemplate getAgentSystemPrompt();

    /**
     * 加载生产版本并完成一次变量替换。
     * @param request 含提示词名称和业务变量的模型输入
     * @return 本次调用的消息正文及实际版本
     */
    PromptTemplate render(ModelRequest request);
}

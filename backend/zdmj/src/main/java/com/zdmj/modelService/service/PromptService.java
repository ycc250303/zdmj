package com.zdmj.modelService.service;

import com.zdmj.modelService.api.ModelRequest;
import com.zdmj.modelService.dto.PromptTemplate;

/** 获取生产提示词并为单次模型调用填充变量。 */
public interface PromptService {

    /**
     * 加载生产版本并完成一次变量替换。
     * @param request 含提示词名称和业务变量的模型输入
     * @return 本次调用的消息正文及实际版本
     */
    PromptTemplate render(ModelRequest request);
}

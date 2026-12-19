package com.zdmj.modelService.api;

import com.zdmj.modelService.api.ModelRequest;
import com.zdmj.modelService.api.PromptName;
import com.zdmj.modelService.api.PromptSpec;
import com.zdmj.modelService.dto.PromptTemplate;
import java.util.Map;

/** 获取生产提示词并为单次模型调用填充变量。 */
public interface PromptService {

    /**
     * 获取 Agent 使用的系统提示词，无需传入问题或检索资料。
     *
     * @return 生产版本的系统提示词及版本信息
     */
    default PromptTemplate getAgentSystemPrompt() {
        // 1.旧版系统模板中的检索占位符按无资料渲染，Agent 通过工具获取资料。
        return render(new ModelRequest(null, PromptSpec.of(PromptName.SYSTEM.key(), Map.of("context", ""))));
    }

    /**
     * 加载生产版本并完成一次变量替换。
     * @param request 含提示词名称和业务变量的模型输入
     * @return 本次调用的消息正文及实际版本
     */
    PromptTemplate render(ModelRequest request);
}

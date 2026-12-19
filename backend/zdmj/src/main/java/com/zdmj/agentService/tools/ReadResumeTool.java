package com.zdmj.agentService.tools;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.resumeService.dto.ResumeContentResponse;
import com.zdmj.resumeService.service.ResumeService;
import java.time.Duration;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

/** 供 Agent 按需读取服务端绑定用户的完整简历。 */
@Component
public class ReadResumeTool extends AgentTool {

    private final ResumeService resumeService;

    /**
     * 创建每轮最多读取一次、单次等待五秒的简历工具。
     * @param resumeService 简历业务服务
     */
    public ReadResumeTool(ResumeService resumeService) {
        super(1, Duration.ofSeconds(5));
        this.resumeService = resumeService;
    }

    /**
     * 读取当前用户的简历，模型无须提供参数。
     * @param context 服务端绑定的操作者上下文
     * @return 当前用户的完整简历
     */
    @Tool(name = "read_resume", description = "读取用户的简历，包括基本信息、教育经历（学历）、工作经历、项目经历、技能和获奖信息。")
    public ResumeContentResponse readResume(ToolContext context) {
        return resumeService.getMyResumeContent((CurrentActor) context.getContext().get("actor"));
    }
}

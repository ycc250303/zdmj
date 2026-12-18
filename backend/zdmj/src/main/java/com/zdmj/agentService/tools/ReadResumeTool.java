package com.zdmj.agentService.tools;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.resumeService.dto.ResumeContentResponse;
import com.zdmj.resumeService.service.ResumeService;
import java.time.Duration;
import org.springframework.stereotype.Component;

/** 供 Agent 按需读取当前登录用户的完整简历。 */
@Component
public class ReadResumeTool extends AgentTool<ResumeContentResponse> {

    private final ResumeService resumeService;

    /**
     * 创建每轮最多读取一次、单次等待不超过五秒的简历工具。
     *
     * @param resumeService 当前用户的简历业务服务
     */
    public ReadResumeTool(ResumeService resumeService) {
        super("read_resume",
                "读取用户的简历，包括基本信息、教育经历（学历）、工作经历、项目经历、技能和获奖信息。",
                1,
                Duration.ofSeconds(5));
        this.resumeService = resumeService;
    }

    @Override
    protected ResumeContentResponse invoke(CurrentActor actor) {
        return resumeService.getMyResumeContent(actor);
    }
}

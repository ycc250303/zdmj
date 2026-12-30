package com.zdmj.agentService.tools;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.jobService.dto.JobRequest;
import com.zdmj.jobService.dto.JobResponse;
import com.zdmj.jobService.service.JobService;
import java.time.Duration;
import java.util.List;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/** 在当前用户明确要求新增岗位时，通过岗位业务服务写入归属该用户的岗位。 */
@Component
public class CreateJobTool extends AgentTool {

    private final JobService jobService;

    /**
     * 创建每轮最多调用一次、单次等待十五秒的岗位新增工具。
     *
     * @param jobService 岗位业务服务
     */
    public CreateJobTool(JobService jobService) {
        super(1, Duration.ofSeconds(15));
        this.jobService = jobService;
    }

    /**
     * 使用服务端绑定的操作者创建岗位，不接收模型提供的用户编号。
     *
     * @param jobName 岗位名称
     * @param companyName 公司名称
     * @param companySize 公司人员规模码值，可选
     * @param companyFundingType 公司融资阶段码值，可选
     * @param companyIndustries 公司行业列表，可选
     * @param companyIntroduction 公司介绍，可选
     * @param description 岗位描述
     * @param location 工作地点
     * @param salaryMin 最低薪资
     * @param salaryMax 最高薪资
     * @param salaryType 薪资类型：1=日薪，2=月薪，3=年薪
     * @param link 岗位链接，可选
     * @param keywords 岗位关键词列表，可选
     * @param context 服务端绑定的工具上下文，包含已认证操作者
     * @return 已创建的岗位
     */
    @Tool(name = "create_job", description = "为当前用户新增岗位。"
            + "仅在用户明确要求新增岗位且已提供必填参数时调用；信息不足时先向用户补齐，不要猜测。"
            + "岗位归属由服务端绑定当前用户，不接受用户编号；成功后返回创建的岗位，失败时不得声称创建成功。")
    public JobResponse createJob(
            @ToolParam(description = "岗位名称") String jobName,
            @ToolParam(description = "公司名称；同名公司复用已有资料") String companyName,
            @ToolParam(required = false, description = "公司人员规模码值：1=20人以下，2=20-99人，3=100-299人，"
                    + "4=300-499人，5=500-999人，6=1000-9999人，7=10000人以上") Integer companySize,
            @ToolParam(required = false, description = "公司融资阶段码值：1=A轮，2=B轮，3=C轮，4=D轮及以上，"
                    + "5=不需要融资，6=天使轮，7=已上市，8=未融资") Integer companyFundingType,
            @ToolParam(required = false, description = "公司所属行业列表") List<String> companyIndustries,
            @ToolParam(required = false, description = "公司介绍") String companyIntroduction,
            @ToolParam(description = "岗位描述，包含工作内容与岗位要求") String description,
            @ToolParam(description = "工作地点") String location,
            @ToolParam(description = "最低薪资") Integer salaryMin,
            @ToolParam(description = "最高薪资") Integer salaryMax,
            @ToolParam(description = "薪资类型：1=日薪，2=月薪，3=年薪") Integer salaryType,
            @ToolParam(required = false, description = "岗位链接") String link,
            @ToolParam(required = false, description = "岗位关键词列表") List<String> keywords,
            ToolContext context) {
        CurrentActor actor = actor(context);
        JobRequest request = new JobRequest(null, jobName, companyName, companySize, companyFundingType,
                companyIndustries, companyIntroduction, description, location, salaryMin, salaryMax, salaryType,
                link, keywords);
        return jobService.create(actor, request);
    }
}

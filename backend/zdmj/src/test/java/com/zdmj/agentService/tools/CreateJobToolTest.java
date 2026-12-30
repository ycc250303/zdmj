package com.zdmj.agentService.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.jobService.dto.JobRequest;
import com.zdmj.jobService.dto.JobResponse;
import com.zdmj.jobService.service.JobService;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.model.ToolContext;
import tools.jackson.databind.ObjectMapper;

/** 验证 Agent 新增岗位工具的参数边界、身份绑定和业务调用。 */
class CreateJobToolTest {

    private final JobService jobService = mock(JobService.class);
    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
    private final CreateJobTool tool = new CreateJobTool(jobService, validator);
    private final CurrentActor actor = new CurrentActor(7L);
    private final ToolContext context = new ToolContext(Map.of("actor", actor));

    @Test
    void 参数声明包含全部创建字段_不暴露岗位编号和用户编号() throws Exception {
        var schema = new ObjectMapper().readTree(tool.callback().getToolDefinition().inputSchema());

        assertThat(schema.path("properties").propertyNames())
                .containsExactlyInAnyOrder("jobName", "companyName", "companySize", "companyFundingType",
                        "companyIndustries", "companyIntroduction", "description", "location", "salaryMin",
                        "salaryMax", "salaryType", "link", "keywords");
        List<String> required = new ArrayList<>();
        schema.path("required").forEach(node -> required.add(node.asString()));
        assertThat(required).containsExactlyInAnyOrder("jobName", "companyName", "description", "location",
                "salaryMin", "salaryMax", "salaryType");
        assertThat(schema.path("additionalProperties").asBoolean()).isFalse();
        assertThat(tool.callback().getToolDefinition().description()).contains("明确要求新增岗位");
    }

    @Test
    void 创建岗位_使用工具上下文身份并调用现有创建方法() {
        JobResponse expected = new JobResponse(101L, actor.userId(), "Java后端", 88L, "示例科技", "负责后端开发",
                "上海", 10000, 20000, 2, List.of("Java"), "https://example.com/jobs/101");
        when(jobService.create(eq(actor), any(JobRequest.class))).thenReturn(expected);

        JobResponse actual = create("Java后端", "负责后端开发", 2, context);

        assertThat(actual).isSameAs(expected);
        ArgumentCaptor<JobRequest> request = ArgumentCaptor.forClass(JobRequest.class);
        verify(jobService).create(eq(actor), request.capture());
        assertThat(request.getValue().id()).isNull();
        assertThat(request.getValue().jobName()).isEqualTo("Java后端");
        assertThat(request.getValue().companyName()).isEqualTo("示例科技");
        assertThat(request.getValue().description()).isEqualTo("负责后端开发");
        assertThat(request.getValue().salaryType()).isEqualTo(2);
        assertThat(request.getValue().companyIndustries()).isNull();
        assertThat(request.getValue().keywords()).isNull();
    }

    @Test
    void 创建岗位_工具上下文缺少身份时拒绝访问业务服务() {
        Throwable failure = catchThrowableOfType(
                () -> create("Java后端", "负责后端开发", 2, new ToolContext(Map.of())),
                IllegalStateException.class);

        assertThat(failure).hasMessage("工具上下文缺少有效的操作者");
        verifyNoInteractions(jobService);
    }

    @Test
    void 创建岗位_必填字段缺失或薪资类型越界时按创建校验组拒绝() {
        BusinessException failure = catchThrowableOfType(
                () -> tool.createJob(" ", " ", null, null, null, null, "", "上海", 10000, 20000, 7, null, null,
                        context),
                BusinessException.class);

        assertThat(failure).isNotNull();
        assertThat(failure.getCode()).isEqualTo(ErrorCode.VALIDATION_ERROR.getCode());
        assertThat(failure.getMessage()).contains("岗位名称不能为空")
                .contains("公司名称不能为空")
                .contains("岗位描述不能为空")
                .contains("薪资类型最大值为3");
        verifyNoInteractions(jobService);
    }

    private JobResponse create(String jobName, String description, Integer salaryType, ToolContext toolContext) {
        return tool.createJob(jobName, "示例科技", null, null, null, null, description, "上海", 10000, 20000,
                salaryType, null, null, toolContext);
    }
}

package com.zdmj.agentService.tools;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.resumeService.dto.ResumeContentResponse;
import com.zdmj.resumeService.dto.ResumePersonalInfo;
import com.zdmj.resumeService.dto.ResumeSkill;
import com.zdmj.resumeService.service.ResumeService;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.execution.ToolExecutionException;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证本轮身份、工具额度、限时执行及日志，使用阻塞工具模拟慢查询。 */
class AgentToolTest extends AgentTool<String> {

    private final CurrentActor actor = new CurrentActor(7L);
    private final ResumeService resumes = mock(ResumeService.class);
    private final ReadResumeTool tool = new ReadResumeTool(resumes);
    private final Logger logger = (Logger) LoggerFactory.getLogger(AgentTool.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final CountDownLatch interrupted = new CountDownLatch(1);

    AgentToolTest() {
        super("slow_tool", "验证超时中断", 1, Duration.ofMillis(500));
    }

    @Override
    protected String invoke(CurrentActor actor) {
        try {
            Thread.sleep(10_000);
            throw new AssertionError("超时后仍在运行");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            interrupted.countDown();
            throw new IllegalStateException(exception);
        }
    }

    @BeforeEach
    void captureLogs() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        logger.detachAppender(logs);
        logs.stop();
    }

    @Test
    void 模型无须提供参数_只返回本人简历且每轮独立计数() {
        var resume = new ResumeContentResponse(List.of(new ResumeSkill(1L, "Java", "后端开发")),
                List.of(), List.of(), List.of(), List.of(),
                new ResumePersonalInfo("张三", "13800138000", "https://example.com", "杭州"));
        when(resumes.getMyResumeContent(actor)).thenReturn(resume);
        var callback = tool.bind(actor);
        var definition = callback.getToolDefinition();
        var mapper = new ObjectMapper();
        assertThat(definition.name()).isEqualTo("read_resume");
        assertThat(definition.description()).contains("简历");
        assertThat(mapper.readTree(definition.inputSchema()).get("properties").size()).isZero();
        assertThat(definition.inputSchema()).doesNotContain("userId");

        var result = mapper.readTree(callback.call("{}"));
        assertThat(result.at("/skills/0/name").asString()).isEqualTo("Java");
        assertThat(result.at("/personalInfo/name").asString()).isEqualTo("张三");
        assertThat(result.has("status")).isFalse();
        assertThatThrownBy(() -> callback.call("{}")).hasRootCauseMessage("工具本轮调用次数已达上限：read_resume");
        assertThat(tool.bind(actor).call("{}")).contains("Java");
        verify(resumes, times(2)).getMyResumeContent(actor);
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage).satisfiesExactly(
                line -> assertThat(line).contains("tool=read_resume userId=7 attempt=1 status=SUCCESS elapsedMs="),
                line -> assertThat(line).contains("attempt=2 status=LIMIT_EXCEEDED"),
                line -> assertThat(line).contains("attempt=1 status=SUCCESS"));
        assertThat(logs.list.toString()).doesNotContain("张三", "13800138000", "https://example.com");
    }

    @Test
    void 业务失败时保留原因并消耗额度() {
        var failure = new IllegalStateException("读取失败");
        when(resumes.getMyResumeContent(actor)).thenThrow(failure);
        var callback = tool.bind(actor);
        assertThatThrownBy(() -> callback.call("{}")).isInstanceOf(ToolExecutionException.class).hasCause(failure);
        assertThatThrownBy(() -> callback.call("{}")).hasRootCauseMessage("工具本轮调用次数已达上限：read_resume");
        verify(resumes).getMyResumeContent(actor);
        assertThat(logs.list.getFirst().getFormattedMessage()).contains("status=FAILED");
    }

    @Test
    void 超时后中断业务调用并消耗额度() throws InterruptedException {
        var callback = bind(actor);
        long start = System.nanoTime();
        assertThatThrownBy(() -> callback.call("{}")).hasRootCauseInstanceOf(TimeoutException.class);
        assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        assertThat(logs.list.getFirst().getFormattedMessage()).contains("tool=slow_tool userId=7 attempt=1 status=TIMEOUT");
        assertThatThrownBy(() -> callback.call("{}")).hasRootCauseMessage("工具本轮调用次数已达上限：slow_tool");
    }
}

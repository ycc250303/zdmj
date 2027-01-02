package com.zdmj.architecture;

import com.zdmj.jobService.enums.JobRole;
import com.zdmj.modelService.enums.PromptName;

import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 校验业务模板目录及远端类型契约，测试不连接生产项目。 */
class PromptResourcesTest {

    @Test
    void 全部岗位和固定模板具有唯一名称且类型正确() {
        var names = new HashSet<String>();
        for (String key : List.of("system")) {
            assertThat(PromptName.fromKey(key).isText()).isTrue();
            names.add(key);
        }
        for (String key : List.of("job-detect", "resume-import-parse", "knowledgebase-query-rewrite",
                "career-report/generate", "career-report/polish", "career-report/integrity-check")) {
            assertThat(PromptName.fromKey(key).isText()).isFalse();
            names.add(key);
        }
        for (JobRole role : JobRole.values()) {
            String analysis = PromptName.RESUME_ANALYSIS.forRole(role.slug());
            String match = PromptName.JOB_STUDENT_MATCH.forRole(role.slug());
            assertThat(analysis).isEqualTo("resume-analysis/" + role.slug());
            assertThat(match).isEqualTo("job-student-match/" + role.slug());
            assertThat(PromptName.fromKey(analysis)).isEqualTo(PromptName.RESUME_ANALYSIS);
            assertThat(PromptName.fromKey(analysis).isText()).isFalse();
            assertThat(PromptName.fromKey(match)).isEqualTo(PromptName.JOB_STUDENT_MATCH);
            assertThat(PromptName.fromKey(match).isText()).isFalse();
            names.add(analysis);
            names.add(match);
        }
        assertThat(names).hasSize(29);
    }

    @Test
    void 拒绝非业务路径和未指定岗位的目录() {
        for (String path : List.of("knowledgebase-rag-system", "", "/system", "../system", "a/../system", "https://example.com",
                "file:/system", "a\\system", "system.md", "resume-analysis/", "job-student-match/../system")) {
            assertThatThrownBy(() -> PromptName.fromKey(path)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(PromptName.RESUME_ANALYSIS::key).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> PromptName.SYSTEM.forRole("default")).isInstanceOf(IllegalArgumentException.class);
    }
}

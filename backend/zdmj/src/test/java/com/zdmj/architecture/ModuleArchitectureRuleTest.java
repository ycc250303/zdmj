package com.zdmj.architecture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.zdmj.resumeService.api.InternalLeakFixture;
import com.zdmj.resumeService.service.ForeignInternalDependencyFixture;
import com.zdmj.resumeService.service.PublicDependencyFixture;
import org.junit.jupiter.api.Test;

/** 使用违规与合法依赖样例验证模块架构规则能够正确识别类型访问。 */
class ModuleArchitectureRuleTest {
    @Test
    void 外部依赖_引用其他模块实现与持久化类型_拒绝() {
        var classes = new ClassFileImporter().importClasses(ForeignInternalDependencyFixture.class);
        var result = ModuleArchitectureTest.foreignInternalsRule("resumeService").evaluate(classes);
        assertThat(result.hasViolation()).isTrue();
        assertThat(result.getFailureReport().getDetails()).anySatisfy(detail -> assertThat(detail).contains("JobController"))
                .anySatisfy(detail -> assertThat(detail).contains("JobMapper"))
                .anySatisfy(detail -> assertThat(detail).contains("entity.Job"))
                .anySatisfy(detail -> assertThat(detail).contains("JobServiceImpl"))
                .noneSatisfy(detail -> assertThat(detail).contains("JobRequest"))
                .noneSatisfy(detail -> assertThat(detail).contains("JobService>"))
                .noneSatisfy(detail -> assertThat(detail).contains("JobEmploymentEnum"));
    }

    @Test
    void 公开接口_引用本模块持久化实体_拒绝并允许DTO() {
        var classes = new ClassFileImporter().importClasses(InternalLeakFixture.class);
        assertThatThrownBy(() -> ModuleArchitectureTest.publicInterfaceRule("resumeService").check(classes))
                .isInstanceOf(AssertionError.class).hasMessageContaining("entity.StudentCapabilityProfile")
                .hasMessageNotContaining("StudentCapabilityProfileResponse");
    }

    @Test
    void 外部依赖_引用业务接口与DTO及枚举和独立API_通过() {
        var classes = new ClassFileImporter().importClasses(PublicDependencyFixture.class);
        assertThatCode(() -> ModuleArchitectureTest.foreignInternalsRule("resumeService").check(classes))
                .doesNotThrowAnyException();
    }
}

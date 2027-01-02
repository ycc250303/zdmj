package com.zdmj.architecture;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.util.JavacTask;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaParameterizedType;
import com.tngtech.archunit.core.domain.JavaType;
import com.tngtech.archunit.core.domain.JavaTypeVariable;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/** 检查数据类的手写方法、业务依赖与字段类型。 */
@AnalyzeClasses(packages = "com.zdmj", importOptions = ImportOption.DoNotIncludeTests.class)
class DataModelArchitectureTest {

    private static final DescribedPredicate<JavaClass> DATA_MODEL = DescribedPredicate.describe(
            "领域 DTO、实体与公共分页数据", type -> type.getPackageName().endsWith(".dto")
                    || type.getPackageName().endsWith(".entity")
                    || Set.of("com.zdmj.common.model.PageDTO", "com.zdmj.common.model.PageParameters",
                            "com.zdmj.common.model.BaseEntity").contains(type.getName()));

    private static final Set<String> REDACTED_TYPES = Set.of(
            "com.zdmj.userAuthService.dto.UserLoginRequest",
            "com.zdmj.userAuthService.dto.UserLoginResponse",
            "com.zdmj.userAuthService.dto.UserRegisterRequest",
            "com.zdmj.userAuthService.dto.UserResetPasswordRequest",
            "com.zdmj.modelService.dto.UserLlmConfigRequest",
            "com.zdmj.modelService.dto.ResolvedModelConfig");

    private static final Set<String> DYNAMIC_FIELDS = Set.of(
            "com.zdmj.careerReportService.dto.CareerReportResponse.reportContent",
            "com.zdmj.careerReportService.dto.CareerReportResponse.qualityFlags",
            "com.zdmj.careerReportService.dto.CareerReportUpdateRequest.reportContent",
            "com.zdmj.careerReportService.dto.LlmReportPayload.reportContent",
            "com.zdmj.careerReportService.entity.CareerDevelopmentReport.reportContent",
            "com.zdmj.careerReportService.entity.CareerDevelopmentReport.qualityFlags",
            "com.zdmj.knowledgeService.dto.KnowledgeDocumentResponse.metadata",
            "com.zdmj.knowledgeService.entity.KnowledgeDocument.metadata",
            "com.zdmj.knowledgeService.entity.KnowledgeVector.metadata",
            "com.zdmj.conversationService.dto.ToolCallRecord.params",
            "com.zdmj.modelService.dto.PromptSpec.variables");

    @ArchTest
    static final ArchRule data_models_do_not_call_business_layers = noClasses().that(DATA_MODEL)
            .should().accessClassesThat().resideInAnyPackage("..controller..", "..service..", "..mapper..")
            .as("数据类禁止直接调用 Controller、Service 和 Mapper");

    @ArchTest
    static final ArchRule data_models_do_not_manage_json = noClasses().that(DATA_MODEL)
            .should().dependOnClassesThat(DescribedPredicate.describe("JSON 对象映射器", type ->
                    type.isAssignableTo("tools.jackson.databind.ObjectMapper")
                            || type.isAssignableTo("com.fasterxml.jackson.databind.ObjectMapper")))
            .as("数据类禁止自行创建或调用 JSON 对象映射器");

    /**
     * 检查固定结构字段，保留报告、知识元数据、工具参数与提示词变量的动态键值。
     *
     * @param classes 生产代码类型
     */
    @ArchTest
    static void 固定结构字段必须声明具体类型(JavaClasses classes) {
        for (var type : classes.that(DATA_MODEL)) {
            for (var field : type.getFields()) {
                if (DYNAMIC_FIELDS.contains(field.getFullName())) {
                    assertThat(field.getType().getName()).as(field.getFullName())
                            .isEqualTo("java.util.Map<java.lang.String, java.lang.Object>");
                } else {
                    assertThat(hasExplicitType(field.getType())).as(field.getFullName()).isTrue();
                }
            }
        }
    }

    /**
     * 判断字段是否声明具体类型，保留分页等数据类声明的泛型参数。
     *
     * @param type 字段类型或集合元素类型
     * @return 字段及其类型参数均未使用 Object 或原始集合类型时为真
     */
    private static boolean hasExplicitType(JavaType type) {
        if (type instanceof JavaParameterizedType parameterized) {
            return parameterized.getActualTypeArguments().stream().allMatch(DataModelArchitectureTest::hasExplicitType);
        }
        if (type instanceof JavaClass raw) {
            return !raw.isEquivalentTo(Object.class) && !raw.isAssignableTo(Map.class)
                    && !raw.isAssignableTo(Collection.class);
        }
        return type instanceof JavaTypeVariable<?>;
    }

    /**
     * 校验数据类源码仅声明构造器和指定敏感类型的脱敏方法。
     *
     * @param classes 生产代码类型
     * @throws IOException 读取 Java 源文件失败
     */
    @ArchTest
    static void 数据类仅允许必要构造器与脱敏方法(JavaClasses classes) throws IOException {
        var sources = classes.that(DATA_MODEL).stream().filter(JavaClass::isTopLevelClass)
                .map(type -> Path.of("src/main/java", type.getName().replace('.', '/') + ".java")).toList();
        assertThat(sources).isNotEmpty();
        var compiler = ToolProvider.getSystemJavaCompiler();
        var methods = new ArrayList<String>();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        // 1.仅读取语法树，避免将注解处理器和编译器生成的方法计入手写代码
        try (var files = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            var task = (JavacTask) compiler.getTask(null, files, diagnostics, List.of("-proc:none"), null,
                    files.getJavaFileObjectsFromPaths(sources));
            for (var unit : task.parse()) {
                for (var declaration : unit.getTypeDecls()) {
                    if (declaration instanceof ClassTree type) {
                        var name = unit.getPackageName() + "." + type.getSimpleName();
                        type.getMembers().stream().filter(MethodTree.class::isInstance).map(MethodTree.class::cast)
                                .filter(method -> method.getReturnType() != null)
                                .forEach(method -> methods.add(name + "." + method.getName()
                                        + "(" + method.getParameters().size() + "个参数)"));
                    }
                }
            }
        }
        assertThat(diagnostics.getDiagnostics()).isEmpty();
        assertThat(methods).as("数据类中的手写方法").containsExactlyInAnyOrderElementsOf(
                REDACTED_TYPES.stream().map(name -> name + ".toString(0个参数)").toList());
    }
}

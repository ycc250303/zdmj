package com.zdmj.architecture;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import java.time.Clock;
import java.util.Set;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noFields;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

/** 严格校验模块公开接口、持久化访问和依赖方向。 */
@AnalyzeClasses(packages = "com.zdmj", importOptions = ImportOption.DoNotIncludeTests.class)
class ModuleArchitectureTest {

    @ArchTest
    static final ArchRule agent_orchestration_uses_public_contracts_and_local_tools = noClasses()
            .that().haveFullyQualifiedName("com.zdmj.agentService.service.impl.AgentServiceImpl")
            .should().dependOnClassesThat(DescribedPredicate.describe("业务模块或模型内部服务", target ->
                    target.getPackageName().startsWith("com.zdmj.knowledgeService.")
                            || target.getPackageName().startsWith("com.zdmj.resumeService.")
                            || (target.getPackageName().startsWith("com.zdmj.modelService.service")
                                    && !Set.of("ModelGateway", "PromptService", "UserLlmConfigChecker")
                                            .contains(target.getSimpleName()))));

    @ArchTest
    static final ArchRule application_clock_has_no_static_state = noFields()
            .that().haveRawType(Clock.class).should().beStatic();

    @ArchTest
    static final ArchRule system_clock_is_created_in_time_configuration = noClasses()
            .that().doNotHaveFullyQualifiedName("com.zdmj.common.config.TimeConfiguration")
            .should().callMethodWhere(DescribedPredicate.describe("在统一配置外创建系统时钟",
                    call -> call.getTargetOwner().isEquivalentTo(Clock.class)
                            && Set.of("system", "systemUTC", "systemDefaultZone").contains(call.getName())));

    @ArchTest
    static final ArchRule current_time_uses_injected_clock = noClasses()
            .should().callMethodWhere(DescribedPredicate.describe("绕过应用时钟获取当前时间",
                    call -> (call.getName().equals("now")
                            && call.getTargetOwner().getPackageName().equals("java.time")
                            && !(call.getTarget().getRawParameterTypes().size() == 1
                                    && call.getTarget().getRawParameterTypes().get(0)
                                            .isEquivalentTo(Clock.class)))
                            || (call.getTargetOwner().isEquivalentTo(System.class)
                                    && call.getName().equals("currentTimeMillis"))));

    private static final String[] MODULES = {
            "userAuthService",
            "resumeService",
            "jobService",
            "matchService",
            "knowledgeService",
            "conversationService",
            "agentService",
            "careerReportService",
            "modelService"
    };

    @ArchTest
    static final ArchRule conversation_stream_has_no_manual_subscription = noClasses()
            .that().resideInAnyPackage("com.zdmj.conversationService..", "com.zdmj.agentService..")
            .should().callMethodWhere(DescribedPredicate.describe("手工订阅 Reactor 流",
                    call -> call.getTargetOwner().getPackageName().startsWith("reactor.")
                            && (call.getName().equals("subscribe") || call.getName().equals("subscribeWith"))));

    @ArchTest
    static final ArchRule business_receives_identity_explicitly = noClasses()
            .that().resideInAnyPackage("..service..", "..support..", "..controller..",
                    "com.zdmj.common.context..", "com.zdmj.common.document..")
            .should().dependOnClassesThat().haveFullyQualifiedName(
                    "org.springframework.security.core.context.SecurityContextHolder")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("java.lang.ThreadLocal")
            .orShould().dependOnClassesThat().haveFullyQualifiedName(
                    "org.springframework.web.context.request.RequestContextHolder");

    @ArchTest
    static final ArchRule knowledge_file_storage_stays_inside_knowledge = noClasses()
            .that().resideOutsideOfPackage("com.zdmj.knowledgeService..")
            .should().dependOnClassesThat().haveFullyQualifiedName(
                    "com.zdmj.knowledgeService.service.KnowledgeFileStorageService")
            .orShould().dependOnClassesThat().haveFullyQualifiedName(
                    "com.zdmj.knowledgeService.service.impl.KnowledgeFileStorageServiceImpl")
            .orShould().dependOnClassesThat().haveFullyQualifiedName(
                    "com.zdmj.knowledgeService.dto.StoredFile");

    @ArchTest
    static final ArchRule old_common_storage_and_util_packages_are_empty = classes()
            .should().resideOutsideOfPackages("com.zdmj.common.storage..", "com.zdmj.common.util..");

    @ArchTest
    static final ArchRule user_auth_does_not_depend_on_llm = noClasses()
            .that().resideInAPackage("com.zdmj.userAuthService..")
            .should().dependOnClassesThat().resideInAPackage("com.zdmj.modelService..");

    @ArchTest
    static final ArchRule llm_does_not_depend_on_user_auth = noClasses()
            .that().resideInAPackage("com.zdmj.modelService..")
            .should().dependOnClassesThat().resideInAPackage("com.zdmj.userAuthService..");

    @ArchTest
    static final ArchRule llm_mappers_stay_inside_module = mapperAccessRule("modelService");

    @ArchTest
    static final ArchRule llm_does_not_depend_on_job_types = noClasses()
            .that().resideInAPackage("com.zdmj.modelService..")
            .should().dependOnClassesThat().resideInAPackage("com.zdmj.jobService..");

    @ArchTest
    static final ArchRule embedding_model_stays_inside_knowledge = noClasses()
            .that().resideOutsideOfPackage("com.zdmj.knowledgeService..")
            .should().dependOnClassesThat().haveFullyQualifiedName(
                    "org.springframework.ai.embedding.EmbeddingModel")
            .orShould().dependOnClassesThat().haveFullyQualifiedName(
                    "org.springframework.ai.openai.OpenAiEmbeddingModel")
            .as("只有 knowledgeService 依赖嵌入模型");

    @ArchTest
    static final ArchRule role_detection_implementation_stays_inside_job = noClasses()
            .that().resideOutsideOfPackage("com.zdmj.jobService..")
            .should().dependOnClassesThat().haveFullyQualifiedName(
                    "com.zdmj.jobService.service.impl.JobRoleDetectionServiceImpl");

    @ArchTest
    static final ArchRule common_does_not_depend_on_business_modules = noClasses()
            .that().resideInAPackage("com.zdmj.common..")
            .should().dependOnClassesThat().resideInAnyPackage(modulePackages())
            .as("common 不依赖业务模块");

    @ArchTest
    static final ArchRule controllers_do_not_depend_on_mappers = noClasses()
            .that().resideInAPackage("..controller..")
            .should().dependOnClassesThat().resideInAPackage("..mapper..")
            .as("Controller 不直接依赖 Mapper");

    @ArchTest
    static final ArchRule user_auth_does_not_access_foreign_internals = foreignInternalsRule("userAuthService");

    @ArchTest
    static final ArchRule resume_does_not_access_foreign_internals = foreignInternalsRule("resumeService");

    @ArchTest
    static final ArchRule job_does_not_access_foreign_internals = foreignInternalsRule("jobService");

    @ArchTest
    static final ArchRule match_does_not_access_foreign_internals = foreignInternalsRule("matchService");

    @ArchTest
    static final ArchRule knowledge_does_not_access_foreign_internals = foreignInternalsRule("knowledgeService");

    @ArchTest
    static final ArchRule conversation_does_not_access_foreign_internals = foreignInternalsRule("conversationService");

    @ArchTest
    static final ArchRule agent_does_not_access_foreign_internals = foreignInternalsRule("agentService");

    @ArchTest
    static final ArchRule knowledge_uses_gateway_only_for_query_rewriting = noClasses()
            .that().resideInAPackage("com.zdmj.knowledgeService..")
            .should().callMethodWhere(DescribedPredicate.describe("在查询改写之外调用对话模型",
                    call -> call.getTargetOwner().getName().equals("com.zdmj.modelService.service.ModelGateway")
                            && !(call.getOrigin().getName().equals("rewriteQuery")
                                    && call.getName().equals("generate"))));

    @ArchTest
    static final ArchRule messages_use_agent_for_answers = noClasses()
            .that().haveFullyQualifiedName("com.zdmj.conversationService.service.impl.MessageServiceImpl")
            .should().dependOnClassesThat().haveFullyQualifiedName("com.zdmj.knowledgeService.service.KnowledgeRagService")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("com.zdmj.modelService.service.ModelGateway")
            .as("消息服务通过 Agent 发起对话");

    @ArchTest
    static final ArchRule career_report_does_not_access_foreign_internals = foreignInternalsRule("careerReportService");

    @ArchTest
    static final ArchRule llm_does_not_access_foreign_internals = foreignInternalsRule("modelService");

    @ArchTest
    static final ArchRule user_auth_mappers_stay_inside_module = mapperAccessRule("userAuthService");

    @ArchTest
    static final ArchRule resume_mappers_stay_inside_module = mapperAccessRule("resumeService");

    @ArchTest
    static final ArchRule job_mappers_stay_inside_module = mapperAccessRule("jobService");

    @ArchTest
    static final ArchRule match_mappers_stay_inside_module = mapperAccessRule("matchService");

    @ArchTest
    static final ArchRule knowledge_mappers_stay_inside_module = mapperAccessRule("knowledgeService");

    @ArchTest
    static final ArchRule conversation_mappers_stay_inside_module = mapperAccessRule("conversationService");

    @ArchTest
    static final ArchRule career_report_mappers_stay_inside_module = mapperAccessRule("careerReportService");

    @ArchTest
    static final ArchRule modules_are_free_of_cycles = slices().matching("com.zdmj.(*)..")
            .should().beFreeOfCycles()
            .as("模块之间不存在循环依赖");

    @ArchTest
    static void public_interfaces_hide_internal_types(JavaClasses classes) {
        for (String module : MODULES) {
            publicInterfaceRule(module).check(classes);
        }
    }

    static ArchRule foreignInternalsRule(String module) {
        return noClasses()
                .that().resideInAPackage("com.zdmj." + module + "..")
                .should().dependOnClassesThat(DescribedPredicate.describe("其他模块的内部类型", target -> {
                    for (String other : MODULES) {
                        if (!other.equals(module) && isInternal(target, other)) {
                            return true;
                        }
                    }
                    return false;
                }))
                .as(module + " 通过其他模块的业务接口、DTO、枚举或独立 API 协作");
    }

    /** 尚无公开能力的模块允许不存在 api 类型；一旦存在即检查全部公开类型。 */
    static ArchRule publicInterfaceRule(String module) {
        return noClasses()
                .that().resideInAPackage("com.zdmj." + module + ".api..")
                .should().dependOnClassesThat(DescribedPredicate.describe("本模块的内部类型",
                        target -> isInternal(target, module)))
                .allowEmptyShould(true)
                .as(module + " 的 api 不泄漏内部类型");
    }

    /**
     * 判断类型是否属于受保护的模块实现，业务接口、DTO、枚举及独立 API 可公开复用。
     * @param target 被依赖类型
     * @param module 所属模块名称
     * @return 属于该模块且未公开时返回 true
     */
    private static boolean isInternal(JavaClass target, String module) {
        String prefix = "com.zdmj." + module + ".";
        String packageName = target.getPackageName();
        boolean belongsToModule = packageName.equals("com.zdmj." + module) || packageName.startsWith(prefix);
        boolean publicType = packageName.equals(prefix + "api") || packageName.startsWith(prefix + "api.")
                || packageName.equals(prefix + "dto") || packageName.startsWith(prefix + "dto.")
                || packageName.equals(prefix + "enums") || packageName.startsWith(prefix + "enums.")
                || (packageName.equals(prefix + "service") && target.isInterface());
        return belongsToModule && !publicType;
    }

    private static ArchRule mapperAccessRule(String module) {
        String mapperPackage = "com.zdmj." + module + ".mapper..";
        return classes()
                .that().resideInAPackage(mapperPackage)
                .should().onlyBeAccessed().byAnyPackage(mapperPackage,
                        "com.zdmj." + module + ".service..", "com.zdmj." + module + ".support..")
                .as(module + " 的 Mapper 只由本模块应用服务或适配层访问");
    }

    private static String[] modulePackages() {
        String[] packages = new String[MODULES.length];
        for (int i = 0; i < MODULES.length; i++) {
            packages[i] = "com.zdmj." + MODULES[i] + "..";
        }
        return packages;
    }

}

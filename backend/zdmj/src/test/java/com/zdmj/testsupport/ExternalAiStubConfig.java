package com.zdmj.testsupport;

import com.zdmj.common.context.AiObservations;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import io.micrometer.observation.ObservationRegistry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.springframework.transaction.support.TransactionSynchronizationManager;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.security.JwtTokenService;
import com.zdmj.common.security.RedisJwtSessionStore;
import com.zdmj.modelService.api.ModelGateway;
import com.zdmj.modelService.api.PromptName;
import com.zdmj.modelService.api.UserLlmConfigChecker;
import com.zdmj.modelService.dto.PromptTemplate;
import com.zdmj.modelService.api.PromptService;
import com.zdmj.modelService.service.UserLlmConfigService;
import com.zdmj.modelService.service.impl.ModelGatewayImpl;
import com.zdmj.modelService.support.ModelClientFactory;
import com.zdmj.common.config.TimeConfiguration;
import com.zdmj.userAuthService.mapper.UserMapper;

import reactor.core.publisher.Flux;

/**
 * 固定的对话、流式输出与 1024 维向量，不访问外部模型。
 */
@TestConfiguration
public class ExternalAiStubConfig {

    public static final String FIXED_REPLY = "测试模型固定回复";
    public static final String FIXED_MATCH_SUMMARY = "固定匹配摘要";
    public static final int FIXED_MATCH_SCORE = 80;
    public static final int DIMENSION = 1024;

    static final String FIXED_MATCH_JSON = """
            {
              "summary": "%s",
              "matchedHighlights": ["固定亮点"],
              "criticalGaps": ["固定差距"],
              "matchedKeywords": [],
              "missingKeywords": [],
              "dimensions": {
                "basic": {"score": %d, "jobSide": "学历", "studentSide": "本科", "gap": "无", "evidence": ["固定证据"]},
                "professionalSkill": {"score": %d, "jobSide": "技能", "studentSide": "Java", "gap": "无", "evidence": ["固定证据"]},
                "professionalQuality": {"score": %d, "jobSide": "沟通", "studentSide": "清晰", "gap": "无", "evidence": ["固定证据"]},
                "developmentPotential": {"score": %d, "jobSide": "学习", "studentSide": "主动", "gap": "无", "evidence": ["固定证据"]}
              }
            }
            """.formatted(FIXED_MATCH_SUMMARY, FIXED_MATCH_SCORE, FIXED_MATCH_SCORE, FIXED_MATCH_SCORE,
            FIXED_MATCH_SCORE);

    static final String FIXED_REPORT_JSON = """
            {
              "reportContent": {
                "careerExploration": "生成探索",
                "careerGoals": ["生成目标"],
                "careerPath": ["生成路径"],
                "actionPlan": {
                  "shortTerm": [{"task": "补齐技能", "cycle": "4周", "deliverable": "演示"}],
                  "midTerm": [{"task": "投递", "cycle": "8周", "deliverable": "清单"}]
                },
                "evaluationPlan": {"cycle": "双周", "metrics": ["完成率"]},
                "evidence": ["生成证据"]
              }
            }
            """;

    static final String FIXED_POLISHED_REPORT_JSON = """
            {
              "reportContent": {
                "careerExploration": "润色探索",
                "careerGoals": ["润色目标"],
                "careerPath": ["润色路径"],
                "actionPlan": {
                  "shortTerm": [{"task": "补齐技能", "cycle": "4周", "deliverable": "演示"}],
                  "midTerm": [{"task": "投递", "cycle": "8周", "deliverable": "清单"}]
                },
                "evaluationPlan": {"cycle": "双周", "metrics": ["完成率"]},
                "evidence": ["润色证据"]
              }
            }
            """;

    static final String FIXED_REPORT_CHECK_JSON = """
            {
              "passed": true,
              "completenessScore": 80,
              "riskLevel": "low",
              "missingSections": [],
              "nonActionableItems": [],
              "weakEvidenceItems": []
            }
            """;

    @Bean
    @Primary
    MutableClock mutableClock() {
        return new MutableClock(TimeConfiguration.ZONE_ID);
    }

    @Bean
    @Primary
    ChatModel testChatModel() {
        return new FixedChatModel();
    }

    public static void clearModelTransactionObservations() {
        FixedChatModel.TRANSACTION_ACTIVE.clear();
    }

    public static List<Boolean> modelTransactionObservations() {
        return List.copyOf(FixedChatModel.TRANSACTION_ACTIVE);
    }

    /**
     * 隔离 Langfuse 远端，只提供模型替身区分任务所需的测试标记，无参数。
     * @return 生成测试消息的提示词服务
     */
    @Bean
    @Primary
    PromptService testPromptService() {
        return request -> {
            String name = request.prompt().name();
            String system = switch (name) {
                case "job-detect" -> "你是岗位分类器";
                case "career-report/generate" -> "请生成结构化职业发展报告";
                case "career-report/polish" -> "请对以下职业发展报告进行润色";
                case "career-report/integrity-check" -> "请检查这份职业发展报告是否完整且可执行";
                case "system" -> {
                    Object context = request.prompt().variables().get("context");
                    if (!(context instanceof String)) {
                        throw new IllegalStateException("统一对话请求缺少 context");
                    }
                    yield "测试资料：" + context;
                }
                default -> name.startsWith("resume-analysis/") ? "专项评估"
                        : name.startsWith("job-student-match/") ? "请输出 JSON" : name;
            };
            return new PromptTemplate(name, 1, system, PromptName.fromKey(name).isText() ? null : request.message());
        };
    }

    /**
     * 业务对话经 {@link ModelGateway} 取客户端，不使用全局 ChatModel。
     * 测试替身只替换取客户端的方法，配置预检查通过独立的公开契约替换。
     */
    @Bean
    @Primary
    ModelGateway testModelGateway(PromptService promptService, UserLlmConfigService configurationReader,
            ModelClientFactory clients, ChatModel chatModel, ObservationRegistry registry, AiObservations observations) {
        return new StubModelGateway(promptService, configurationReader, clients, chatModel, registry, observations);
    }

    /**
     * 为使用固定模型的测试提供独立配置预检查替身，无参数。
     *
     * @return 校验显式身份、将测试用户视为已配置的检查契约
     */
    @Bean
    @Primary
    UserLlmConfigChecker testUserLlmConfigChecker() {
        return actor -> {
            if (actor == null) {
                throw new BusinessException(ErrorCode.USER_NOT_LOGIN);
            }
        };
    }

    @Bean
    @Primary
    EmbeddingModel testEmbeddingModel() {
        return new FixedEmbeddingModel();
    }

    @Bean
    @Primary
    TestMailSender testMailSender() {
        return new TestMailSender();
    }

    @Bean
    DatabaseCleaner databaseCleaner(JdbcTemplate jdbcTemplate, StringRedisTemplate redisTemplate) {
        return new DatabaseCleaner(jdbcTemplate, redisTemplate);
    }

    @Bean
    TestUsers testUsers(UserMapper userMapper) {
        return new TestUsers(userMapper);
    }

    @Bean
    @Primary
    ToggleJwtSessionStore jwtSessionStore(RedisJwtSessionStore redisJwtSessionStore) {
        return new ToggleJwtSessionStore(redisJwtSessionStore);
    }

    @Bean
    TestJwt testJwt(ToggleJwtSessionStore jwtSessionStore, JwtTokenService jwtTokenService) {
        return new TestJwt(jwtSessionStore, jwtTokenService);
    }

    static final class FixedChatModel implements ChatModel {

        static final List<Boolean> TRANSACTION_ACTIVE = Collections.synchronizedList(new ArrayList<>());

        @Override
        public ChatResponse call(Prompt prompt) {
            markTransaction();
            StringBuilder text = new StringBuilder();
            if (prompt != null && prompt.getInstructions() != null) {
                for (Message message : prompt.getInstructions()) {
                    if (message.getText() != null) {
                        text.append(message.getText()).append('\n');
                    }
                }
            }
            if (text.indexOf("你是岗位分类器") >= 0) {
                return response("{\"roleCode\":\"java-backend\",\"confidence\":0.88,\"reason\":\"岗位方向识别\"}");
            }
            if (text.indexOf("专项评估") >= 0) {
                return response("{\"professionalSkills\":\"Java 简历能力\",\"competitivenessScore\":80}");
            }
            if (text.indexOf("请生成结构化职业发展报告") >= 0) {
                return response(FIXED_REPORT_JSON);
            }
            if (text.indexOf("请对以下职业发展报告进行润色") >= 0) {
                return response(FIXED_POLISHED_REPORT_JSON);
            }
            if (text.indexOf("请检查这份职业发展报告是否完整且可执行") >= 0) {
                return response(FIXED_REPORT_CHECK_JSON);
            }
            if (text.indexOf("请输出 JSON") >= 0) {
                return response(FIXED_MATCH_JSON);
            }
            return response(FIXED_REPLY);
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            markTransaction();
            return Flux.just(response("测试"), response("模型"), response("固定回复"));
        }

        @Override
        public OpenAiChatOptions getOptions() {
            return OpenAiChatOptions.builder().build();
        }

        private static void markTransaction() {
            TRANSACTION_ACTIVE.add(TransactionSynchronizationManager.isActualTransactionActive());
        }

        private static ChatResponse response(String text) {
            return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
        }
    }

    static final class FixedEmbeddingModel implements EmbeddingModel {

        @Override
        public EmbeddingResponse call(EmbeddingRequest request) {
            List<Embedding> embeddings = new ArrayList<>();
            List<String> inputs = request.getInstructions();
            for (int i = 0; i < inputs.size(); i++) {
                embeddings.add(new Embedding(vector(), i));
            }
            return new EmbeddingResponse(embeddings);
        }

        @Override
        public float[] embed(Document document) {
            return vector();
        }

        @Override
        public int dimensions() {
            return DIMENSION;
        }

        private static float[] vector() {
            float[] values = new float[DIMENSION];
            values[0] = 1.0F;
            return values;
        }
    }

    static final class StubModelGateway extends ModelGatewayImpl {

        private final ChatClient plain;
        private final ChatModel model;

        StubModelGateway(PromptService promptService, UserLlmConfigService configurationReader,
                ModelClientFactory clients, ChatModel chatModel, ObservationRegistry registry, AiObservations observations) {
            super(promptService, configurationReader, clients, registry, observations);
            this.model = chatModel;
            this.plain = ChatClient.builder(chatModel, registry, null, null).build();
        }

        @Override
        public ChatModel getChatModel(CurrentActor actor) {
            return model;
        }

        @Override
        protected ChatClient userChatClient(CurrentActor actor) {
            return plain;
        }
    }
}

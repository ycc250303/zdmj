package com.zdmj.modelService.service.impl;

import com.openai.errors.OpenAIException;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.security.crypto.encrypt.Encryptors;
import org.springframework.security.crypto.encrypt.TextEncryptor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;
import org.springframework.util.StringUtils;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.modelService.service.UserLlmConfigChecker;
import com.zdmj.modelService.dto.ResolvedModelConfig;
import com.zdmj.modelService.dto.UserLlmConfigRequest;
import com.zdmj.modelService.dto.UserLlmConfigResponse;
import com.zdmj.modelService.entity.UserLlmConfig;
import com.zdmj.modelService.enums.ModelCode;
import com.zdmj.modelService.mapper.UserLlmConfigMapper;
import com.zdmj.modelService.service.UserLlmConfigService;
import com.zdmj.modelService.support.ModelClientFactory;
import com.zdmj.common.context.AiObservations;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 管理当前用户的模型配置，统一完成配置预检查与读取、密钥保护、展示和保存前的连通性检查。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserLlmConfigServiceImpl implements UserLlmConfigService, UserLlmConfigChecker {
    /** 沿用已存储密钥使用的固定十六进制盐，保证历史密文可解密。 */
    private static final String SALT = "7a646d6a757365726c6c6d00";

    private final UserLlmConfigMapper userLlmConfigMapper;
    private final TextEncryptor textEncryptor;
    private final ModelClientFactory clients;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final ObservationRegistry observationRegistry;
    private final AiObservations aiObservations;

    /**
     * 在业务准备前检查本人模型配置，不返回配置或密钥，无返回值。
     *
     * @param actor 服务端显式传入的当前操作者
     * @throws BusinessException 身份缺失、未配置、模型非法或密钥无法解析时抛出
     */
    @Override
    public void requireConfig(CurrentActor actor) {
        requireUserId(actor);
        findConfig(actor).orElseThrow(() -> new BusinessException(ErrorCode.USER_LLM_NOT_CONFIGURED));
    }

    /**
     * 获取当前用户模型设置及完整的可选模型目录。
     *
     * @param actor 当前操作者
     * @return 已配置时包含模型及密钥掩码，未配置时仍包含可选模型目录
     */
    @Override
    public UserLlmConfigResponse getMyConfig(CurrentActor actor) {
        requireUserId(actor);
        // 1.按固定目录顺序生成选项，仅将密钥掩码用于配置展示。
        var models = Arrays.asList(ModelCode.values());
        return findConfig(actor)
                .map(config -> new UserLlmConfigResponse(
                        true,
                        config.model().code(),
                        config.model().displayName(),
                        mask(config.apiKey()), models))
                .orElseGet(() -> new UserLlmConfigResponse(
                        false,
                        null,
                        null,
                        null,
                        models));
    }

    /**
     * 读取当前用户的配置，解析模型目录并解密本次调用所需的密钥。
     *
     * @param actor 已由调用入口检查的当前操作者，读取范围限定为其本人
     * @return 已解析的配置；仅配置记录不存在时返回空结果
     * @throws BusinessException 模型非法、解密失败或解密结果为空白时抛出
     */
    @Override
    public Optional<ResolvedModelConfig> findConfig(CurrentActor actor) {
        // 1.限定当前用户的读取范围，只有记录不存在时返回空结果。
        UserLlmConfig config = userLlmConfigMapper.selectById(actor.userId());
        if (config == null) {
            return Optional.empty();
        }
        // 2.解析固定模型目录并解密密钥，配置损坏时立即终止读取。
        ModelCode model = ModelCode.fromCode(config.getModelCode());
        String apiKey = decrypt(config.getApiKeyCiphertext());
        if (!StringUtils.hasText(apiKey)) {
            throw new BusinessException(ErrorCode.USER_LLM_CONFIG_INVALID);
        }
        return Optional.of(new ResolvedModelConfig(model, apiKey));
    }

    /**
     * 验证供应商连通性后，加密保存当前用户的模型配置。
     * 探测失败时保留原配置，写入失败时由事务回滚。
     *
     * @param actor   当前操作者
     * @param request 已通过入口参数校验的模型编号与明文密钥
     * @throws BusinessException     身份缺失、模型非法、探测失败或密钥加密失败时抛出
     * @throws IllegalStateException 配置写入未影响一条记录时抛出
     */
    @Override
    public void saveMyConfig(CurrentActor actor, UserLlmConfigRequest request) {
        // 1.限定配置所属用户，解析受支持的模型并去除密钥首尾空白。
        Long userId = requireUserId(actor);
        ModelCode model = ModelCode.fromCode(request.modelCode());
        String apiKey = request.apiKey().trim();
        // 2.挂起调用方事务执行供应商探测，避免网络等待占用数据库事务。
        TransactionTemplate probeTransaction = new TransactionTemplate(transactionTemplate.getTransactionManager());
        probeTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        probeTransaction.executeWithoutResult(status -> testConnection(actor, model, apiKey));
        // 3.探测通过后加密密钥，并使用应用时钟生成本次保存时间。
        String ciphertext = encrypt(apiKey);
        UserLlmConfig config = new UserLlmConfig();
        config.setUserId(userId);
        config.setModelCode(model.code());
        config.setApiKeyCiphertext(ciphertext);
        LocalDateTime now = LocalDateTime.now(clock);
        config.setCreatedAt(now);
        config.setUpdatedAt(now);
        // 4.在短事务内原子插入或覆盖配置，SQL 保留已有记录的创建时间。
        transactionTemplate.executeWithoutResult(status -> {
            if (userLlmConfigMapper.upsert(config) != 1) {
                throw new IllegalStateException("保存模型配置必须影响一条记录");
            }
        });
    }

    /**
     * 删除当前用户的模型配置。
     *
     * @param actor 当前操作者
     * @throws IllegalStateException 删除影响行数超出零至一条时抛出
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteMyConfig(CurrentActor actor) {
        Long userId = requireUserId(actor);
        int deleted = userLlmConfigMapper.deleteById(userId);
        if (deleted < 0 || deleted > 1) {
            throw new IllegalStateException("删除模型配置最多影响一条记录");
        }
    }

    /**
     * 验证本次提交的模型和密钥能否完成供应商调用，失败时终止保存。
     *
     * <p>
     * 返回值：无。客户端构建异常直接传播。
     *
     * @param model  模型目录项
     * @param actor  已认证操作者
     * @param apiKey 明文密钥
     * @throws BusinessException 网络或供应商调用异常时抛出连通性检查失败异常，并保留原因
     */
    private void testConnection(CurrentActor actor, ModelCode model, String apiKey) {
        // 1.创建业务观测
        Observation observation = aiObservations.create(
                observationRegistry,
                "test-model-connection",
                "chain",
                actor,
                "ping")
                .highCardinalityKeyValue(
                        "langfuse.trace.metadata.feature",
                        "model-connection-test");
        // 2.执行连通性测试
        observation.observe(() -> {
            long startedAt = System.nanoTime();
            // 1.创建模型客户端
            ChatClient client = ChatClient.builder(
                    clients.buildProbe(model, apiKey),
                    observationRegistry,
                    null,
                    null)
                    .build();
            // 2.执行连通性测试
            try {
                // 1.调用模型，取得完整回答
                String result = client.prompt().user("ping").call().content();
                // 2.将回答写入当前业务观测
                aiObservations.output(observation.getContext(), result);
                log.info(
                        "[UserLlmConfig] testConnection ok " + "modelCode={} apiModel={} elapsedMs={}",
                        model.code(),
                        model.apiModelName(),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
            } catch (RestClientException | OpenAIException failure) {
                log.warn(
                        "[UserLlmConfig] testConnection failed " + "modelCode={} elapsedMs={}",
                        model.code(),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt),
                        failure);
                throw new BusinessException(ErrorCode.USER_LLM_CONNECTION_TEST_FAILED, failure);
            }
        });
    }

    /**
     * 校验配置操作具有明确身份，并取得配置所属用户编号。
     *
     * @param actor 当前操作者，用户编号由操作者构造规则保证有效
     * @return 当前用户编号
     * @throws BusinessException 操作者缺失时抛出用户未登录异常
     */
    private static Long requireUserId(CurrentActor actor) {
        if (actor == null) {
            throw new BusinessException(ErrorCode.USER_NOT_LOGIN);
        }
        return actor.userId();
    }

    /**
     * 创建用户模型密钥的加密器，并在应用启动时校验加密口令。
     *
     * @param encryptionKey 应用加密口令，必须为非空的偶数位十六进制文本
     * @return 沿用既有算法和盐、能够解密历史配置的文本加密器
     * @throws BusinessException 口令缺失或格式非法时抛出，终止应用启动
     */
    @Bean
    public static TextEncryptor userModelKeyEncryptor(
            @Value("${app.ai.user-llm.encryption-key:}") String encryptionKey) {
        return Encryptors.text(resolvePassword(encryptionKey), SALT);
    }

    /**
     * 将用户模型密钥加密为可持久化的文本。
     *
     * @param plainText 已由调用方校验的明文密钥
     * @return 用于写入配置表的密文
     * @throws BusinessException 加密失败时抛出，并保留原始异常
     */
    private String encrypt(String plainText) {
        try {
            return textEncryptor.encrypt(plainText);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.USER_LLM_API_KEY_ENCRYPT_FAILED, e);
        }
    }

    /**
     * 将已存储密文还原为本次模型调用或展示掩码需要的密钥。
     *
     * @param ciphertext 从用户模型配置中读取的密文
     * @return 明文密钥，由调用方校验有效性
     * @throws BusinessException 解密失败时抛出，并保留原始异常
     */
    private String decrypt(String ciphertext) {
        try {
            return textEncryptor.decrypt(ciphertext);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.USER_LLM_API_KEY_DECRYPT_FAILED, e);
        }
    }

    /**
     * 为模型设置页面生成用户密钥的展示掩码。
     *
     * @param apiKey 已经解析、去除首尾空白且非空的明文密钥
     * @return 短密钥完全遮盖，其他密钥仅保留前三位和末四位
     */
    private static String mask(String apiKey) {
        if (apiKey.length() <= 8) {
            return "****";
        }
        return apiKey.substring(0, 3) + "****" + apiKey.substring(apiKey.length() - 4);
    }

    /**
     * 解析配置的加密口令。
     *
     * @param configuredKey 配置的加密口令
     * @return 去除首尾空白且通过格式校验的加密口令
     * @throws BusinessException 口令缺失或不符合偶数位十六进制格式时抛出
     */
    private static String resolvePassword(String configuredKey) {
        if (!StringUtils.hasText(configuredKey)) {
            throw new BusinessException(
                    ErrorCode.USER_LLM_API_KEY_DECRYPT_FAILED,
                    "APP_AI_USER_KEY_ENCRYPTION_KEY 未配置（须为偶数位 hex 字符串）");
        }
        String password = configuredKey.trim();
        if (!isEvenHex(password)) {
            throw new BusinessException(
                    ErrorCode.USER_LLM_API_KEY_DECRYPT_FAILED,
                    "APP_AI_USER_KEY_ENCRYPTION_KEY 须为偶数位 hex 字符串");
        }
        return password;
    }

    /**
     * 判断是否为偶数位十六进制字符串。
     *
     * @param value 要判断的字符串
     * @return 是否为偶数位十六进制字符串
     */
    private static boolean isEvenHex(String value) {
        if (value.length() % 2 != 0) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.digit(value.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }
}

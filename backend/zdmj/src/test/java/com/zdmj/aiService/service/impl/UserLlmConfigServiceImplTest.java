package com.zdmj.aiService.service.impl;

import com.zdmj.common.context.AiObservations;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import java.util.concurrent.CopyOnWriteArrayList;
import tools.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.prompt.ChatOptions;
import com.openai.errors.OpenAIException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.crypto.encrypt.TextEncryptor;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.llmService.dto.ResolvedModelConfig;
import com.zdmj.llmService.dto.UserLlmConfigRequest;
import com.zdmj.llmService.entity.UserLlmConfig;
import com.zdmj.llmService.enums.ModelCode;
import com.zdmj.llmService.mapper.UserLlmConfigMapper;
import com.zdmj.llmService.service.impl.UserLlmConfigServiceImpl;
import com.zdmj.llmService.support.ModelClientFactory;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.ResourceAccessException;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
/** 验证模型配置校验、探测观测、凭据保护、加解密及保存失败的业务规则。 */
class UserLlmConfigServiceImplTest {

    @Mock
    private UserLlmConfigMapper mapper;
    @Mock
    private TextEncryptor cipher;
    @Mock
    private ModelClientFactory clients;
    @Mock
    private ChatModel probe;

    private UserLlmConfigServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new UserLlmConfigServiceImpl(mapper, cipher, clients,
                Clock.fixed(Instant.parse("2026-11-09T00:00:00Z"), ZoneOffset.UTC),
                new TransactionTemplate(mock(PlatformTransactionManager.class)),
                ObservationRegistry.NOOP, new AiObservations(new ObjectMapper(), false, "test", 20000));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-actor", "missing-config", "invalid-model", "invalid-ciphertext", "blank-key"})
    void requireConfig_invalidConfiguration_shouldRejectWithoutCallingProvider(String state) {
        CurrentActor actor = "missing-actor".equals(state) ? null : new CurrentActor(7L);
        ErrorCode expected;
        switch (state) {
            case "missing-actor" -> expected = ErrorCode.USER_NOT_LOGIN;
            case "missing-config" -> expected = ErrorCode.USER_LLM_NOT_CONFIGURED;
            case "invalid-model" -> {
                when(mapper.selectById(7L)).thenReturn(config("unsupported-model", "ciphertext"));
                expected = ErrorCode.USER_LLM_CONFIG_INVALID;
            }
            case "invalid-ciphertext" -> {
                when(mapper.selectById(7L)).thenReturn(config("deepseek-flash", "ciphertext"));
                when(cipher.decrypt("ciphertext")).thenThrow(new IllegalArgumentException("invalid ciphertext"));
                expected = ErrorCode.USER_LLM_API_KEY_DECRYPT_FAILED;
            }
            case "blank-key" -> {
                when(mapper.selectById(7L)).thenReturn(config("deepseek-flash", "ciphertext"));
                when(cipher.decrypt("ciphertext")).thenReturn("   ");
                expected = ErrorCode.USER_LLM_CONFIG_INVALID;
            }
            default -> throw new IllegalArgumentException("未知测试状态：" + state);
        }

        BusinessException failure = assertThrows(BusinessException.class, () -> service.requireConfig(actor));

        assertEquals(expected, failure.getErrorCode());
        verifyNoInteractions(clients);
        if (actor == null) verifyNoInteractions(mapper, cipher);
    }

    @Test
    void requireConfig_configurationDeleted_shouldReadLatestStateWithoutCallingProvider() {
        var actor = new CurrentActor(7L);
        when(mapper.selectById(7L)).thenReturn(config("deepseek-flash", "ciphertext"), null);
        when(cipher.decrypt("ciphertext")).thenReturn("configured-key");

        service.requireConfig(actor);

        assertEquals(ErrorCode.USER_LLM_NOT_CONFIGURED,
                assertThrows(BusinessException.class, () -> service.requireConfig(actor)).getErrorCode());
        verify(mapper, org.mockito.Mockito.times(2)).selectById(7L);
        verify(cipher).decrypt("ciphertext");
        verifyNoInteractions(clients);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @SuppressWarnings("unchecked")
    void 保存配置_探测成功或失败_观测关联操作者且不暴露供应商密钥(boolean failed) {
        var registry = ObservationRegistry.create();
        var stopped = new CopyOnWriteArrayList<Observation.Context>();
        ObservationHandler<Observation.Context> handler =
                mock(ObservationHandler.class);
        when(handler.supportsContext(any())).thenReturn(true);
        org.mockito.Mockito.doAnswer(invocation -> {
            stopped.add(invocation.getArgument(0));
            return null;
        }).when(handler).onStop(any());
        var helper = new AiObservations(new ObjectMapper(), true, "test", 20000);
        registry.observationConfig().observationFilter(helper).observationHandler(handler);
        service = new UserLlmConfigServiceImpl(mapper, cipher, clients, Clock.systemUTC(),
                new TransactionTemplate(mock(PlatformTransactionManager.class)), registry, helper);
        when(clients.buildProbe(ModelCode.DEEPSEEK_FLASH, "sk-test_secret123")).thenReturn(probe);
        when(probe.getOptions()).thenReturn(ChatOptions.builder().build());
        var failure = new ResourceAccessException("provider failed");
        if (failed) {
            when(probe.call(any(Prompt.class))).thenThrow(failure);
            assertSame(failure, assertThrows(BusinessException.class, () -> service.saveMyConfig(new CurrentActor(7L),
                    request("deepseek-flash", "sk-test_secret123"))).getCause());
            verifyNoInteractions(cipher, mapper);
        } else {
            when(probe.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("pong")))));
            when(cipher.encrypt("sk-test_secret123")).thenReturn("encrypted");
            when(mapper.upsert(any())).thenReturn(1);
            service.saveMyConfig(new CurrentActor(7L), request("deepseek-flash", "sk-test_secret123"));
        }
        var observation = stopped.stream().filter(context -> "test-model-connection".equals(context.getName()))
                .findFirst().orElseThrow();
        assertEquals("7", observation.getHighCardinalityKeyValue("langfuse.user.id").getValue());
        assertEquals("model-connection-test", observation.getHighCardinalityKeyValue("langfuse.trace.metadata.feature").getValue());
        assertEquals("\"ping\"", observation.getHighCardinalityKeyValue("langfuse.observation.input").getValue());
        if (failed) assertSame(failure, observation.getError().getCause());
        else assertEquals("\"pong\"", observation.getHighCardinalityKeyValue("langfuse.observation.output").getValue());
        org.assertj.core.api.Assertions.assertThat(stopped).allSatisfy(context ->
                org.assertj.core.api.Assertions.assertThat(context.getHighCardinalityKeyValues().toString())
                        .doesNotContain("sk-test_secret123", "encrypted"));
        org.assertj.core.api.Assertions.assertThat(registry.getCurrentObservation()).isNull();
    }

    @Test
    void getMyConfig_shouldReadConfigurationAndOnlyExposeMaskedKey() {
        CurrentActor actor = new CurrentActor(7L);
        when(mapper.selectById(7L)).thenReturn(config("deepseek-flash", "ciphertext"));
        when(cipher.decrypt("ciphertext")).thenReturn("sk-secret-key");

        var response = service.getMyConfig(actor);

        assertEquals(true, response.configured());
        assertEquals("deepseek-flash", response.modelCode());
        assertEquals(ModelCode.DEEPSEEK_FLASH.displayName(), response.modelDisplayName());
        assertEquals("sk-****-key", response.apiKeyMasked());
        assertEquals(Arrays.stream(ModelCode.values()).map(ModelCode::code).toList(),
                response.models().stream().map(option -> option.code()).toList());
        verify(mapper).selectById(7L);
        verify(cipher).decrypt("ciphertext");
    }

    @Test
    void getMyConfig_whenNoRecord_shouldReturnUnconfigured() {
        var response = service.getMyConfig(new CurrentActor(7L));

        assertEquals(false, response.configured());
        assertEquals(ModelCode.values().length, response.models().size());
        Assertions.assertNull(response.apiKeyMasked());
        Assertions.assertNull(response.modelCode());
        verifyNoInteractions(cipher);
    }

    @Test
    void writes_whenActorMissing_shouldRejectBeforeAccessingStorage() {
        assertEquals(ErrorCode.USER_NOT_LOGIN, assertThrows(BusinessException.class,
                () -> service.saveMyConfig(null, request("deepseek-flash", "secret"))).getErrorCode());
        assertEquals(ErrorCode.USER_NOT_LOGIN, assertThrows(BusinessException.class,
                () -> service.deleteMyConfig(null)).getErrorCode());
        verifyNoInteractions(mapper, cipher);
    }

    @Test
    void save_whenWriteCountInvalid_shouldExposeImplementationFailure() {
        when(clients.buildProbe(ModelCode.DEEPSEEK_FLASH, "secret")).thenReturn(probe);
        when(probe.getOptions()).thenReturn(ChatOptions.builder().build());
        when(probe.call(any(Prompt.class)))
                .thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("pong")))));
        when(cipher.encrypt("secret")).thenReturn("ciphertext");
        when(mapper.upsert(any())).thenReturn(0);

        assertThrows(IllegalStateException.class,
                () -> service.saveMyConfig(new CurrentActor(7L), request(" DEEPSEEK-FLASH ", " secret ")));

        verify(mapper).upsert(ArgumentMatchers.argThat(config ->
                config.getUserId().equals(7L) && config.getModelCode().equals("deepseek-flash")
                        && config.getApiKeyCiphertext().equals("ciphertext")
                        && config.getCreatedAt().equals(LocalDateTime.of(2026, 11, 9, 0, 0))
                        && config.getUpdatedAt().equals(config.getCreatedAt())));
    }

    @Test
    void save_whenModelCodeInvalid_shouldThrowBeforeBuildingProbe() {
        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.saveMyConfig(new CurrentActor(7L), request("not-a-model", "key")));

        assertEquals(ErrorCode.USER_LLM_CONFIG_INVALID, exception.getErrorCode());
        verify(clients, never()).buildProbe(any(), any());
        verifyNoInteractions(mapper, cipher);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void save_whenProbeFails_shouldPreserveCauseAndReturnExistingError(boolean sdkFailure) {
        RuntimeException failure = sdkFailure ? new OpenAIException("probe unavailable")
                : new ResourceAccessException("probe unavailable");
        when(clients.buildProbe(ModelCode.DEEPSEEK_FLASH, "key")).thenReturn(probe);
        when(probe.getOptions()).thenReturn(ChatOptions.builder().build());
        when(probe.call(any(Prompt.class))).thenThrow(failure);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.saveMyConfig(new CurrentActor(7L), request("deepseek-flash", "key")));

        assertEquals(ErrorCode.USER_LLM_CONNECTION_TEST_FAILED, exception.getErrorCode());
        assertSame(failure, exception.getCause());
        verifyNoInteractions(mapper, cipher);
    }

    @Test
    void save_whenBusinessFailure_shouldPropagateOriginalException() {
        BusinessException failure = new BusinessException(ErrorCode.USER_LLM_CONFIG_INVALID);
        when(clients.buildProbe(ModelCode.DEEPSEEK_FLASH, "key")).thenThrow(failure);

        assertSame(failure, assertThrows(BusinessException.class,
                () -> service.saveMyConfig(new CurrentActor(7L), request("deepseek-flash", "key"))));
        verifyNoInteractions(mapper, cipher);
    }

    @Test
    void save_whenClientConstructionFails_shouldExposeImplementationFailure() {
        IllegalStateException failure = new IllegalStateException("invalid client setup");
        when(clients.buildProbe(ModelCode.DEEPSEEK_FLASH, "key")).thenThrow(failure);

        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service.saveMyConfig(new CurrentActor(7L), request("deepseek-flash", "key"))));
        verifyNoInteractions(mapper, cipher);
    }

    private static UserLlmConfigRequest request(String modelCode, String apiKey) {
        UserLlmConfigRequest request = new UserLlmConfigRequest(modelCode, apiKey);

        return request;
    }

    /** 验证配置查询入口在读取配置前拒绝缺失身份。 */
    @Test
    void getMyConfig_whenActorMissing_shouldRejectWithoutReadingStorage() {
        assertEquals(ErrorCode.USER_NOT_LOGIN,
                assertThrows(BusinessException.class, () -> service.getMyConfig(null)).getErrorCode());

        verifyNoInteractions(mapper, cipher);
    }

    @Test
    void find_whenConfigMissing_shouldReturnEmpty() {
        when(mapper.selectById(7L)).thenReturn(null);

        Assertions.assertTrue(service.findConfig(new CurrentActor(7L)).isEmpty());
        verify(cipher, never()).decrypt(ArgumentMatchers.any());
    }

    @Test
    void find_whenConfigExists_shouldParseModelAndTrimDecryptedKey() {
        UserLlmConfig config = config("qwen3.8-flash", "ciphertext");
        when(mapper.selectById(7L)).thenReturn(config);
        when(cipher.decrypt("ciphertext")).thenReturn("  secret-key  ");

        ResolvedModelConfig resolved = service.findConfig(new CurrentActor(7L)).orElseThrow();
        assertEquals(ModelCode.QWEN_PLUS, resolved.model());
        assertEquals("secret-key", resolved.apiKey());
        Assertions.assertFalse(resolved.toString().contains("secret-key"));
    }

    @Test
    void find_whenDecryptedKeyBlank_shouldRejectInvalidConfig() {
        UserLlmConfig config = config("deepseek-flash", "ciphertext");
        when(mapper.selectById(7L)).thenReturn(config);
        when(cipher.decrypt("ciphertext")).thenReturn("  ");

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.findConfig(new CurrentActor(7L)));

        assertEquals(ErrorCode.USER_LLM_CONFIG_INVALID, exception.getErrorCode());
    }

    @Test
    void find_whenStorageFails_shouldPropagateFailure() {
        IllegalStateException storageFailure = new IllegalStateException("storage unavailable");
        when(mapper.selectById(7L)).thenThrow(storageFailure);
        Assertions.assertSame(storageFailure,
                assertThrows(IllegalStateException.class, () -> service.findConfig(new CurrentActor(7L))));
        verifyNoInteractions(cipher);
    }

    @Test
    void resolvedConfiguration_shouldRejectIncompleteValuesAndHideKey() {
        assertThrows(NullPointerException.class, () -> new ResolvedModelConfig(null, "secret"));
        assertThrows(IllegalArgumentException.class,
                () -> new ResolvedModelConfig(ModelCode.DEEPSEEK_FLASH, null));
        assertThrows(IllegalArgumentException.class,
                () -> new ResolvedModelConfig(ModelCode.DEEPSEEK_FLASH, "  "));
        ResolvedModelConfig config = new ResolvedModelConfig(ModelCode.DEEPSEEK_FLASH, "  secret  ");
        assertEquals("secret", config.apiKey());
        Assertions.assertFalse(config.toString().contains("secret"));
    }

    private static UserLlmConfig config(String modelCode, String ciphertext) {
        UserLlmConfig config = new UserLlmConfig();
        config.setUserId(7L);
        config.setModelCode(modelCode);
        config.setApiKeyCiphertext(ciphertext);
        return config;
    }

    @Test
    void encryptor_whenPasswordMissingOrInvalid_shouldRejectStartup() {
        for (String password : new String[] {null, "  ", "abc", "not-hex-zz"}) {
            BusinessException failure = assertThrows(BusinessException.class,
                    () -> UserLlmConfigServiceImpl.userModelKeyEncryptor(password));
            assertEquals(ErrorCode.USER_LLM_API_KEY_DECRYPT_FAILED, failure.getErrorCode());
        }
    }

    @Test
    void saveAndFind_shouldEncryptAtRestAndReadHistoricalCiphertext() {
        var encryptor = UserLlmConfigServiceImpl.userModelKeyEncryptor(" 0123456789abcdef0123456789abcdef ");
        service = new UserLlmConfigServiceImpl(mapper, encryptor, clients, Clock.systemUTC(),
                new TransactionTemplate(mock(PlatformTransactionManager.class)),
                ObservationRegistry.NOOP, new AiObservations(new ObjectMapper(), false, "test", 20000));
        when(clients.buildProbe(ModelCode.DEEPSEEK_FLASH, "sk-test-secret")).thenReturn(probe);
        when(probe.getOptions()).thenReturn(ChatOptions.builder().build());
        when(probe.call(any(Prompt.class)))
                .thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("pong")))));
        var saved = org.mockito.ArgumentCaptor.forClass(UserLlmConfig.class);
        when(mapper.upsert(saved.capture())).thenReturn(1);

        service.saveMyConfig(new CurrentActor(7L), request("deepseek-flash", "sk-test-secret"));

        Assertions.assertNotEquals("sk-test-secret", saved.getValue().getApiKeyCiphertext());
        when(mapper.selectById(7L)).thenReturn(saved.getValue());
        assertEquals("sk-test-secret", service.findConfig(new CurrentActor(7L)).orElseThrow().apiKey());
        // 使用既有算法和盐产生的密文验证兼容性。
        String historical = org.springframework.security.crypto.encrypt.Encryptors.text(
                "0123456789abcdef0123456789abcdef", "7a646d6a757365726c6c6d00").encrypt("historical-key");
        when(mapper.selectById(7L)).thenReturn(config("deepseek-flash", historical));
        assertEquals("historical-key", service.findConfig(new CurrentActor(7L)).orElseThrow().apiKey());
    }

    @ParameterizedTest
    @ValueSource(strings = {"short", "12345678", "123456789", "sk-abcdefghijklmn"})
    void getMyConfig_shouldMaskKeyAccordingToLength(String key) {
        when(mapper.selectById(7L)).thenReturn(config("deepseek-flash", "ciphertext"));
        when(cipher.decrypt("ciphertext")).thenReturn("  " + key + "  ");

        String expected = key.length() <= 8 ? "****"
                : key.substring(0, 3) + "****" + key.substring(key.length() - 4);
        assertEquals(expected, service.getMyConfig(new CurrentActor(7L)).apiKeyMasked());
    }

    @Test
    void find_whenDecryptFails_shouldPreserveCause() {
        when(mapper.selectById(7L)).thenReturn(config("deepseek-flash", "ciphertext"));
        var failure = new IllegalArgumentException("invalid ciphertext");
        when(cipher.decrypt("ciphertext")).thenThrow(failure);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.findConfig(new CurrentActor(7L)));

        assertEquals(ErrorCode.USER_LLM_API_KEY_DECRYPT_FAILED, exception.getErrorCode());
        assertSame(failure, exception.getCause());
    }

    @Test
    void save_whenEncryptFails_shouldPreserveCauseAndAvoidStorage() {
        when(clients.buildProbe(ModelCode.DEEPSEEK_FLASH, "key")).thenReturn(probe);
        when(probe.getOptions()).thenReturn(ChatOptions.builder().build());
        when(probe.call(any(Prompt.class)))
                .thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("pong")))));
        var failure = new IllegalStateException("encrypt unavailable");
        when(cipher.encrypt("key")).thenThrow(failure);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.saveMyConfig(new CurrentActor(7L), request("deepseek-flash", "key")));

        assertEquals(ErrorCode.USER_LLM_API_KEY_ENCRYPT_FAILED, exception.getErrorCode());
        assertSame(failure, exception.getCause());
        verifyNoInteractions(mapper);
    }
}

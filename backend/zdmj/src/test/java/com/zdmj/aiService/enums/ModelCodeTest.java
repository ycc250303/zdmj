package com.zdmj.aiService.enums;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.Locale;

import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.modelService.enums.ModelCode;

class ModelCodeTest {

    @Test
    void fromCode_shouldResolveCurrentQwenCodes() {
        assertEquals(ModelCode.QWEN_PLUS, ModelCode.fromCode("qwen3.8-flash"));
        assertEquals(ModelCode.QWEN_MAX, ModelCode.fromCode("qwen3.8-max"));
        assertEquals("qwen3.8-flash", ModelCode.QWEN_PLUS.apiModelName());
        assertEquals("qwen3.8-max", ModelCode.QWEN_MAX.apiModelName());
        assertEquals("qwen3.8-flash", ModelCode.values()[0].code());
        assertEquals("qwen3.8-max", ModelCode.values()[1].code());
    }

    @ParameterizedTest
    @EnumSource(ModelCode.class)
    void fromCode_shouldAcceptCurrentCodesIgnoringCaseAndSurroundingWhitespace(ModelCode model) {
        assertEquals(model, ModelCode.fromCode("  " + model.code().toUpperCase(Locale.ROOT) + "  "));
    }

    @Test
    void fromCode_shouldResolveCurrentDeepSeekCodes() {
        assertEquals(ModelCode.DEEPSEEK_FLASH, ModelCode.fromCode("deepseek-flash"));
        assertEquals(ModelCode.DEEPSEEK_PRO, ModelCode.fromCode("deepseek-v4-pro"));
        assertEquals("deepseek-flash", ModelCode.DEEPSEEK_FLASH.apiModelName());
        assertEquals("deepseek-v4-pro", ModelCode.DEEPSEEK_PRO.apiModelName());
        assertEquals("DeepSeek V4.1 Flash", ModelCode.DEEPSEEK_FLASH.displayName());
        assertEquals("deepseek-flash", ModelCode.values()[2].code());
        assertEquals("deepseek-v4-pro", ModelCode.values()[3].code());
    }

    @ParameterizedTest
    @ValueSource(strings = {"qwen3.6-plus", "QWEN3.6-PLUS", " qwen3.7-max ",
            "deepseek-v4-flash", "DEEPSEEK-V4-FLASH", " deepseek-v4-flash "})
    void fromCode_whenCodeOutsideCurrentCatalog_shouldReject(String modelCode) {
        assertEquals(ErrorCode.USER_LLM_CONFIG_INVALID,
                assertThrows(BusinessException.class, () -> ModelCode.fromCode(modelCode)).getErrorCode());
    }

    @Test
    void fromCode_whenBlankOrUnknown_shouldThrow() {
        assertEquals(ErrorCode.USER_LLM_CONFIG_INVALID.getCode(),
                assertThrows(BusinessException.class, () -> ModelCode.fromCode(null)).getCode());
        assertEquals(ErrorCode.USER_LLM_CONFIG_INVALID.getCode(),
                assertThrows(BusinessException.class, () -> ModelCode.fromCode("  ")).getCode());
        assertEquals(ErrorCode.USER_LLM_CONFIG_INVALID.getCode(),
                assertThrows(BusinessException.class, () -> ModelCode.fromCode("qwen-3.8-flash")).getCode());
    }
}

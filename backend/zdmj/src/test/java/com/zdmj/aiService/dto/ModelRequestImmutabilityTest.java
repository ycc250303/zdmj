package com.zdmj.aiService.dto;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

import com.zdmj.modelService.dto.ModelHistoryMessage;
import com.zdmj.modelService.enums.ModelMessageRole;
import com.zdmj.modelService.dto.ModelRequest;
import com.zdmj.modelService.dto.PromptSpec;

import static org.junit.jupiter.api.Assertions.*;

class ModelRequestImmutabilityTest {
    @Test
    void requestCopiesVariablesAndPreventsMutation() {
        Map<String, Object> original = new HashMap<>();
        original.put("question", "原始问题");
        original.put("optional", null);
        var text = new ModelRequest("消息", PromptSpec.of("knowledgebase-query-rewrite", original));
        original.clear();
        Map<String, Object> variables = text.prompt().variables();
        assertEquals("原始问题", variables.get("question"));
        assertTrue(variables.containsKey("optional"));
        assertNull(variables.get("optional"));
        assertThrows(UnsupportedOperationException.class, () -> variables.put("question", "修改"));
    }

    @Test
    void requestWithoutVariablesUsesImmutableEmptyMap() {
        var request = new ModelRequest("消息", PromptSpec.of("knowledgebase-query-rewrite"));
        assertEquals(Map.of(), request.prompt().variables());
        assertThrows(UnsupportedOperationException.class,
                () -> request.prompt().variables().put("context", "资料"));
    }

    @Test
    void requestRequiresPromptName() {
        assertThrows(IllegalArgumentException.class, () -> new ModelRequest("继续", PromptSpec.of(null)));
        assertThrows(IllegalArgumentException.class, () -> new ModelRequest("继续", PromptSpec.of(" ")));
    }

    @Test
    void requestRejectsMissingPromptAndVariableMap() {
        assertThrows(NullPointerException.class, () -> new ModelRequest("继续", null));
        assertThrows(NullPointerException.class, () -> PromptSpec.of("knowledgebase-query-rewrite", null));
    }

    @Test
    void requestRejectsInvalidHistory() {
        assertThrows(NullPointerException.class, () -> new ModelHistoryMessage(null, "任务"));
        assertThrows(IllegalArgumentException.class,
                () -> new ModelHistoryMessage(ModelMessageRole.USER, " "));
    }
}

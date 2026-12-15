package com.zdmj.aiService.api;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import com.zdmj.modelService.api.ModelHistoryMessage;
import com.zdmj.modelService.api.ModelMessageRole;
import com.zdmj.modelService.api.ModelRequest;
import com.zdmj.modelService.api.PromptSpec;

import static org.junit.jupiter.api.Assertions.*;

class ModelRequestImmutabilityTest {
    @Test
    void requestCopiesHistoryAndVariablesAndPreventsMutation() {
        Map<String, Object> original = new HashMap<>();
        original.put("question", "原始问题");
        original.put("optional", null);
        var history = new ArrayList<ModelHistoryMessage>();
        var message = new ModelHistoryMessage(ModelMessageRole.USER, "任务");
        history.add(message);
        var text = new ModelRequest("消息", PromptSpec.of("system", original), history);
        original.clear();
        history.clear();
        Map<String, Object> variables = text.prompt().variables();
        assertEquals("原始问题", variables.get("question"));
        assertTrue(variables.containsKey("optional"));
        assertNull(variables.get("optional"));
        assertThrows(UnsupportedOperationException.class, () -> variables.put("question", "修改"));
        assertEquals(List.of(message), text.history());
        assertThrows(UnsupportedOperationException.class, () -> text.history().clear());
    }

    @Test
    void requestWithoutVariablesUsesImmutableEmptyMap() {
        var request = new ModelRequest("消息", PromptSpec.of("system"));
        assertEquals(Map.of(), request.prompt().variables());
        assertThrows(UnsupportedOperationException.class,
                () -> request.prompt().variables().put("context", "资料"));
        assertEquals(List.of(), request.history());
    }

    @Test
    void requestRequiresPromptName() {
        assertThrows(IllegalArgumentException.class, () -> new ModelRequest("继续", PromptSpec.of(null)));
        assertThrows(IllegalArgumentException.class, () -> new ModelRequest("继续", PromptSpec.of(" ")));
    }

    @Test
    void requestRejectsMissingPromptAndVariableMap() {
        assertThrows(NullPointerException.class, () -> new ModelRequest("继续", null));
        assertThrows(NullPointerException.class, () -> PromptSpec.of("system", null));
    }

    @Test
    void requestRejectsInvalidHistory() {
        assertThrows(NullPointerException.class, () -> new ModelRequest("继续", PromptSpec.of("system"), null));
        assertThrows(NullPointerException.class, () -> new ModelHistoryMessage(null, "任务"));
        assertThrows(IllegalArgumentException.class,
                () -> new ModelHistoryMessage(ModelMessageRole.USER, " "));
    }
}

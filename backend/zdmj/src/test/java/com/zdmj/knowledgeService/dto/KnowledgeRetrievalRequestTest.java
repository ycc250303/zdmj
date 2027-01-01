package com.zdmj.knowledgeService.dto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.Arrays;
import java.util.List;
import com.zdmj.common.config.WebMvcConfig;
import jakarta.validation.Validation;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.core.JacksonException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class KnowledgeRetrievalRequestTest {
    private final JsonMapper mapper = WebMvcConfig.httpMapper(new JsonMapper());

    @ParameterizedTest
    @ValueSource(strings = {"[1.9]", "[1.0]", "[1e0]", "[\"2\"]",
            "[9223372036854775808]", "[true]", "{}", "1", "\"1\""})
    void 非法编号拒绝解析(String ids) {
        assertThatThrownBy(() -> mapper.readValue("{\"query\":\"问题\",\"ragDocumentIds\":" + ids + "}",
                KnowledgeRetrievalRequest.class)).isInstanceOf(JacksonException.class).hasMessageContaining("ragDocumentIds");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"true\"", "\"false\"", "0", "1", "[]", "{}"})
    void 非布尔开关拒绝解析(String flag) {
        assertThatThrownBy(() -> mapper.readValue("{\"query\":\"问题\",\"useSystemKnowledge\":" + flag + "}",
                KnowledgeRetrievalRequest.class)).isInstanceOf(JacksonException.class).hasMessageContaining("useSystemKnowledge");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "true", "[]", "{}"})
    void 非法问题拒绝解析(String query) {
        assertThatThrownBy(() -> mapper.readValue("{\"query\":" + query + "}", KnowledgeRetrievalRequest.class))
                .isInstanceOf(JacksonException.class).hasMessageContaining("query");
    }

    @Test
    void 合法字段保留范围顺序重复值与缺省语义() throws Exception {
        var request = mapper.readValue("{\"query\":\"问题\",\"ragDocumentIds\":[2,1,2,9223372036854775807],\"useSystemKnowledge\":true}",
                KnowledgeRetrievalRequest.class);
        assertThat(request.ragDocumentIds()).containsExactly(2L, 1L, 2L, Long.MAX_VALUE);
        assertThat(request.useSystemKnowledge()).isTrue();
        for (String json : List.of("{\"query\":\"问题\"}",
                "{\"query\":\"问题\",\"ragDocumentIds\":null,\"useSystemKnowledge\":null}")) {
            var defaults = mapper.readValue(json, KnowledgeRetrievalRequest.class);
            assertThat(defaults.ragDocumentIds()).isNull();
            assertThat(defaults.useSystemKnowledge()).isFalse();
        }
        assertThat(mapper.readValue("{\"query\":\"问题\",\"ragDocumentIds\":[]}", KnowledgeRetrievalRequest.class)
                .ragDocumentIds()).isEmpty();
        assertThat(mapper.readValue(mapper.writeValueAsString(request), KnowledgeRetrievalRequest.class)).isEqualTo(request);
    }

    @Test
    void 声明式校验限制问题长度和文档编号() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertThat(validator.validate(new KnowledgeRetrievalRequest("问".repeat(4000), List.of(1L), false))).isEmpty();
            for (String query : Arrays.asList(null, " ", "问".repeat(4001))) {
                assertThat(validator.validate(new KnowledgeRetrievalRequest(query, null, false)))
                        .singleElement().satisfies(error -> assertThat(error.getPropertyPath().toString()).isEqualTo("query"));
            }
            for (Long id : Arrays.asList(null, 0L, -1L)) {
                var request = new KnowledgeRetrievalRequest("问题", Arrays.asList(1L, id), false);
                assertThat(validator.validate(request)).singleElement()
                        .satisfies(error -> assertThat(error.getPropertyPath().toString()).startsWith("ragDocumentIds[1]"));
            }
        }
    }
}

package com.zdmj.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.zdmj.careerReportService.dto.CareerReportResponse;
import com.zdmj.knowledgeService.dto.KnowledgeReference;
import com.zdmj.resumeService.dto.StudentCapabilityScoreDetail;
import java.sql.PreparedStatement;
import java.sql.Types;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.TypeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.JacksonException;

/** 验证结构化 JSONB 的参数绑定、历史数据兼容和错误边界。 */
class JsonbTypeHandlerTest {

    @Test
    void 写入时按目标列类型绑定且空值使用数据库空值() throws Exception {
        var statement = mock(PreparedStatement.class);
        var handler = new JsonbTypeHandler(Object.class);
        handler.setParameter(statement, 1, List.of(Map.of("name", "开发")), JdbcType.OTHER);
        handler.setParameter(statement, 2, null, JdbcType.OTHER);
        verify(statement).setObject(1, "[{\"name\":\"开发\"}]", Types.OTHER);
        verify(statement).setNull(2, Types.OTHER);
    }

    @Test
    void 对象序列化失败时保留原因且不绑定参数() {
        var statement = mock(PreparedStatement.class);
        var content = new HashMap<String, Object>();
        content.put(null, "章节名缺失");
        var handler = new JsonbTypeHandler(Map.class);
        assertThatThrownBy(() -> handler.setParameter(statement, 1, content, JdbcType.OTHER))
                .isInstanceOf(TypeException.class).hasCauseInstanceOf(JacksonException.class);
        verifyNoInteractions(statement);
    }

    @Test
    void 声明为动态对象的报告正文保留嵌套数组和空属性() throws Exception {
        var field = CareerReportResponse.class.getDeclaredField("reportContent");
        var handler = new JsonbTypeHandler(field.getType(), field);
        var content = (Map<?, ?>) handler.parse("{\"计划\":[{\"周次\":1}],\"备注\":null}");
        assertThat(content.get("计划")).isEqualTo(List.of(Map.of("周次", 1)));
        assertThat(content.containsKey("备注")).isTrue();
        assertThat(content.get("备注")).isNull();
    }

    @Test
    void 历史评分使用字段别名且允许已有扩展属性() {
        var handler = new JsonbTypeHandler(StudentCapabilityScoreDetail.class);
        assertThat(handler.parse("{\"jobMatchTechDepthScore\":35,\"extra\":true}"))
                .isEqualTo(new StudentCapabilityScoreDetail(35, null, null, null, null));
    }

    @Test
    void 知识引用保留自定义反序列化规则且不持久化下载路径() {
        var handler = new JsonbTypeHandler(KnowledgeReference.class);
        var source = new KnowledgeReference(7L, 0, 0.9, "求职", "片段", null, "/restricted");
        assertThat(handler.toJson(source)).doesNotContain("downloadPath", "/restricted");
        assertThat(handler.parse("{\"documentId\":7,\"downloadPath\":\"/restricted\"}"))
                .isEqualTo(new KnowledgeReference(7L, null, null, null, null, null, null));
        assertThatThrownBy(() -> handler.parse("{\"documentId\":\"7\"}"))
                .isInstanceOf(JacksonException.class);
    }

    @ParameterizedTest
    @ValueSource(classes = {List.class, Map.class, Object.class})
    void 读取缺少完整类型时立即失败(Class<?> raw) {
        assertThatThrownBy(() -> new JsonbTypeHandler(raw).parse("{}"))
                .isInstanceOf(TypeException.class).hasMessageContaining("完整字段类型");
    }

    @Test
    void 非法文本和错误结构保留解析异常并拒绝根值为空的文档() {
        var handler = new JsonbTypeHandler(StudentCapabilityScoreDetail.class);
        assertThatThrownBy(() -> handler.parse("{")).isInstanceOf(JacksonException.class);
        assertThatThrownBy(() -> handler.parse("[]")).isInstanceOf(JacksonException.class);
        assertThatThrownBy(() -> handler.parse("null"))
                .isInstanceOf(TypeException.class).hasMessageContaining("JSON null");
    }
}

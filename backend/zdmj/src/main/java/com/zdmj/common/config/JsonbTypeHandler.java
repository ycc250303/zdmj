package com.zdmj.common.config;

import com.baomidou.mybatisplus.extension.handlers.Jackson3TypeHandler;
import java.lang.reflect.Field;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.TypeException;

/**
 * 映射 PostgreSQL JSONB 对象和对象数组，保留实体字段声明的泛型。
 * 仅用于显式指定的结构化字段，原文字符串和标量数组使用各自的处理器。
 */
public final class JsonbTypeHandler extends Jackson3TypeHandler {

    /**
     * 创建用于参数写入或普通对象读取的处理器。
     *
     * @param type MyBatis 解析出的 Java 类型
     */
    public JsonbTypeHandler(Class<?> type) {
        super(type);
    }

    /**
     * 创建按实体字段完整类型读取 JSONB 的处理器。
     *
     * @param type 字段的 Java 类型
     * @param field 声明目标类型和泛型参数的实体字段
     */
    public JsonbTypeHandler(Class<?> type, Field field) {
        super(type, field);
    }

    /**
     * 将非空对象绑定到 PostgreSQL JSONB 目标列，无返回值。
     *
     * @param statement 待执行的预编译语句
     * @param index 从 1 开始的参数位置
     * @param parameter 非空对象或对象数组
     * @param jdbcType 映射声明的 JDBC 类型，可省略
     * @throws SQLException 数据库驱动无法绑定参数
     */
    @Override
    public void setNonNullParameter(PreparedStatement statement, int index, Object parameter, JdbcType jdbcType)
            throws SQLException {
        statement.setObject(index, toJson(parameter), Types.OTHER);
    }

    /**
     * 将非空 JSONB 内容还原为字段声明的对象或对象数组。
     *
     * @param json 数据库返回的 JSON 文本
     * @return 保留泛型参数的非空字段值
     * @throws TypeException 缺少目标类型或根值为 JSON null
     */
    @Override
    public Object parse(String json) {
        if (getFieldType() instanceof Class<?> raw && (raw == Object.class || raw.getTypeParameters().length > 0)) {
            throw new TypeException("JSONB 读取缺少完整字段类型，请使用实体自动结果映射：" + raw.getTypeName());
        }
        Object value = super.parse(json);
        if (value == null) {
            throw new TypeException("结构化 JSONB 根值不能为 JSON null，缺省值请使用 SQL NULL");
        }
        return value;
    }
}

package com.zdmj.matchService.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 表示人岗匹配中一个维度的不可变对比结果，对应 dimension_detail 中的单项内容。
 *
 * @param jobSide 岗位侧要求摘要
 * @param studentSide 学生侧表现摘要
 * @param score 维度评分，约定范围为 0～100，模型可能未提供
 * @param gap 岗位要求与学生表现之间的差距
 * @param evidence 支撑判断的证据，可为空，保留顺序和空元素
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DimensionMatchResponse(
        String jobSide,
        String studentSide,
        Integer score,
        String gap,
        List<String> evidence) {

    /**
     * 创建独立于原始证据列表的维度结果。
     *
     * @param jobSide 岗位要求
     * @param studentSide 学生表现
     * @param score 维度评分
     * @param gap 差距说明
     * @param evidence 原始证据列表，可为空
     */
    public DimensionMatchResponse {
        evidence = evidence == null ? null : Collections.unmodifiableList(new ArrayList<>(evidence));
    }
}

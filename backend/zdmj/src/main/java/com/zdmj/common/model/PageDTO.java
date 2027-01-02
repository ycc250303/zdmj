package com.zdmj.common.model;

import java.util.List;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 统一分页响应封装（避免直接暴露 Spring Data {@code Page} 的 pageable/sort 等字段）。
 *
 * @param <T> 列表元素类型
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PageDTO<T> {

    /** 当前页数据 */
    private List<T> list;

    /** 总条数 */
    private long total;

    /**
     * 当前页码（从 1 开始，与常见 query 参数 {@code page} 一致）
     */
    private int page;

    /** 每页条数 */
    private int limit;

    /** 总页数 */
    private int totalPages;
}

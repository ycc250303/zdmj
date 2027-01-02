package com.zdmj.common.model;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.util.List;

/** 统一分页参数、数据库分页请求与接口分页结果。 */
public final class PageRequests {

    public static final int DEFAULT_PAGE = 1;
    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 100;

    private PageRequests() {
    }

    /**
     * 按公共上限规范分页参数。
     *
     * @param page 请求页码，从 1 开始
     * @param limit 请求的每页数量
     * @return 规范化后的分页参数
     */
    public static PageParameters normalize(Integer page, Integer limit) {
        return normalize(page, limit, MAX_LIMIT);
    }

    /**
     * 按业务上限规范分页参数。
     *
     * @param page 请求页码，缺省或小于 1 时使用默认页码
     * @param limit 每页数量，缺省或小于 1 时使用默认数量
     * @param maxLimit 业务允许的每页数量上限
     * @return 规范化后的分页参数
     */
    public static PageParameters normalize(Integer page, Integer limit, int maxLimit) {
        int p = (page == null || page < 1) ? DEFAULT_PAGE : page;
        int l = (limit == null || limit < 1) ? DEFAULT_LIMIT : Math.min(limit, maxLimit);
        return new PageParameters(p, l);
    }

    /**
     * 创建数据库分页请求。
     *
     * @param normalized 规范化后的分页参数
     * @param <T> 查询记录类型
     * @return 分页请求
     */
    public static <T> Page<T> toPage(PageParameters normalized) {
        return new Page<>(normalized.page(), normalized.limit());
    }

    /**
     * 将可直接公开的查询结果组装为分页响应。
     *
     * @param page 数据库分页结果
     * @param <T> 响应条目类型
     * @return 包含当前页记录的分页响应
     */
    public static <T> PageDTO<T> toResponse(IPage<T> page) {
        return toResponse(page, page.getRecords());
    }

    /**
     * 将业务层转换后的条目与原查询的分页信息组装为响应。
     *
     * @param page 数据库分页结果
     * @param records 已转换的当前页条目
     * @param <T> 响应条目类型
     * @return 保留原查询记录总数与页数的分页响应
     */
    public static <T> PageDTO<T> toResponse(IPage<?> page, List<T> records) {
        return new PageDTO<>(records, page.getTotal(), Math.toIntExact(page.getCurrent()),
                Math.toIntExact(page.getSize()), Math.toIntExact(page.getPages()));
    }
}

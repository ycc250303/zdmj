package com.zdmj.contract;

import static org.assertj.core.api.Assertions.assertThat;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.zdmj.common.model.PageParameters;
import com.zdmj.common.model.PageRequests;
import java.util.List;
import org.junit.jupiter.api.Test;

class PaginationContractTest {

    @Test
    void 分页参数_缺省零和超上限_规范为默认页并截断limit() {
        assertThat(PageRequests.normalize(null, null))
                .isEqualTo(new PageParameters(PageRequests.DEFAULT_PAGE, PageRequests.DEFAULT_LIMIT));
        assertThat(PageRequests.normalize(0, 0).page()).isEqualTo(1);
        assertThat(PageRequests.normalize(-3, -1).limit()).isEqualTo(PageRequests.DEFAULT_LIMIT);
        assertThat(PageRequests.normalize(2, PageRequests.MAX_LIMIT).limit()).isEqualTo(PageRequests.MAX_LIMIT);
        assertThat(PageRequests.normalize(2, 500).limit()).isEqualTo(PageRequests.MAX_LIMIT);
    }

    @Test
    void 分页响应保留查询总数及尾页页数并支持条目转换() {
        var page = new Page<Integer>(3, 10, 21);
        page.setRecords(List.of(21));
        var direct = PageRequests.toResponse(page);
        assertThat(direct.getList()).containsExactly(21);
        var mapped = PageRequests.toResponse(page, List.of("最后一项"));
        assertThat(mapped.getList()).containsExactly("最后一项");
        assertThat(mapped.getPage()).isEqualTo(3);
        assertThat(mapped.getLimit()).isEqualTo(10);
        assertThat(mapped.getTotal()).isEqualTo(21);
        assertThat(mapped.getTotalPages()).isEqualTo(3);
        assertThat(PageRequests.toResponse(new Page<>(1, 20, 0)).getTotalPages()).isZero();
    }
}

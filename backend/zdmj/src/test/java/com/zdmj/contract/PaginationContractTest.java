package com.zdmj.contract;

import static org.assertj.core.api.Assertions.assertThat;

import com.zdmj.common.model.PageParameters;
import com.zdmj.common.model.PageRequests;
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
}

package com.zdmj.resumeService.service;

import java.time.LocalDate;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;

/** 教育、工作和项目经历共用的日期顺序规则，允许任一日期为空。 */
public final class ExperienceDateValidator {

    private ExperienceDateValidator() {
    }

    /**
     * 结束日期早于开始日期时拒绝写入。
     *
     * @param startDate 开始日期
     * @param endDate 结束日期
     * @param errorCode 结束日期早于开始日期时抛出的业务错误码
     * @throws BusinessException 结束日期早于开始日期
     */
    public static void rejectIfEndBeforeStart(LocalDate startDate, LocalDate endDate, ErrorCode errorCode) {
        if (startDate != null && endDate != null && endDate.isBefore(startDate)) {
            throw new BusinessException(errorCode);
        }
    }
}

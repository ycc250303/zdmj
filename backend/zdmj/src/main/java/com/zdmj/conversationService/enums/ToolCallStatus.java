package com.zdmj.conversationService.enums;

/** 标识单次工具调用的执行阶段和最终结果，枚举名用于事件和历史记录。 */
public enum ToolCallStatus {
    /** 正在执行，尚无耗时结果。 */
    RUNNING,
    /** 已取得工具结果。 */
    SUCCESS,
    /** 参数、业务或工具执行失败。 */
    FAILED,
    /** 单次等待超时。 */
    TIMEOUT,
    /** 超出本轮总额度或单工具额度，未执行业务。 */
    LIMIT_EXCEEDED,
    /** 本轮已取消或等待被中断。 */
    CANCELLED
}

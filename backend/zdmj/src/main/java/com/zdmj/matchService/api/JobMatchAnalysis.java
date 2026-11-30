package com.zdmj.matchService.api;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;

/** 为报告提供当前用户的人岗匹配分析。 */
public interface JobMatchAnalysis {
    /**
     * 查询本人匹配，缺少时按默认权重生成并保存，再返回不可变快照。
     * @param actor 已认证操作者
     * @param jobId 岗位编号
     * @return 已保存的匹配快照
     * @throws BusinessException 岗位或画像缺失、模型生成失败
     */
    JobMatchSnapshot getOrGenerate(CurrentActor actor, Long jobId);

    /**
     * 准备报告输入：缺少匹配时在事务外生成，再在短事务中锁定并验证画像、岗位和匹配来源。
     * @param actor 当前用户
     * @param jobId 岗位编号
     * @return 来源一致的输入快照
     * @throws BusinessException 输入缺失、匹配来源未知或已经过期
     */
    MatchReportInput prepareReportInput(CurrentActor actor, Long jobId);

    /**
     * 在调用方事务中依次共享锁定画像、岗位及公司、匹配，并复核来源；锁保持至事务结束。
     * @param actor 当前用户
     * @param jobId 岗位编号
     * @return 当前输入，供调用方与生成前快照比较
     * @throws BusinessException 匹配输入已经过期或缺失
     */
    MatchReportInput lockReportInput(CurrentActor actor, Long jobId);
}

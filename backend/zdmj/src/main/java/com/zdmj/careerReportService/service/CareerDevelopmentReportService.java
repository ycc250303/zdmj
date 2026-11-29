package com.zdmj.careerReportService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.careerReportService.dto.CareerReportCheckResponse;
import com.zdmj.careerReportService.dto.CareerReportResponse;
import com.zdmj.careerReportService.dto.CareerReportGenerateRequest;
import com.zdmj.careerReportService.dto.CareerReportPolishRequest;
import com.zdmj.careerReportService.dto.CareerReportUpdateRequest;

/**
 * 职业发展报告服务接口
 */
public interface CareerDevelopmentReportService {

    /**
     * 查询当前用户针对某岗位的报告（不触发生成）。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param jobId 岗位ID
     * @return 当前报告；不存在时返回 null
     */
    CareerReportResponse getLatestOrNull(CurrentActor actor, Long jobId);

    /**
     * 同步生成职业发展报告并覆盖保存。
     * 模型调用在事务外完成，短事务内复核画像、岗位和匹配依据，并按操作开始时的报告版本保存。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param jobId 岗位ID
     * @param req   生成参数（可选）
     * @return 保存后的报告及新版本
     * @throws BusinessException 报告或生成依据已变化时返回版本冲突
     */
    CareerReportResponse generate(CurrentActor actor, Long jobId, CareerReportGenerateRequest req);

    /**
     * 对已有报告进行智能润色，并覆盖原报告。
     * 模型调用在事务外完成，短事务内按模型调用前读取的报告版本保存。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param reportId 报告ID
     * @param req      润色参数（可选）
     * @return 润色后的报告及新版本
     * @throws BusinessException 报告版本已变化时返回版本冲突
     */
    CareerReportResponse polish(CurrentActor actor, Long reportId, CareerReportPolishRequest req);

    /**
     * 对报告做完整性检查（本地 + LLM），短事务内按读取版本更新质量字段并递增版本。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param reportId 报告ID
     * @return 已按版本保存的检查结果
     * @throws BusinessException 报告版本已变化时返回版本冲突
     */
    CareerReportCheckResponse checkIntegrity(CurrentActor actor, Long reportId);

    /**
     * 保存用户手动编辑后的报告正文，并覆盖原报告。
     * 请求必须携带读取报告时取得的版本，短事务内按该版本保存。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param reportId 报告ID
     * @param req      编辑内容及必填的正整数版本
     * @return 保存后的报告及新版本
     * @throws BusinessException 版本缺失或非法时拒绝请求，版本过期时返回冲突
     */
    CareerReportResponse saveManualEdit(CurrentActor actor, Long reportId, CareerReportUpdateRequest req);
}

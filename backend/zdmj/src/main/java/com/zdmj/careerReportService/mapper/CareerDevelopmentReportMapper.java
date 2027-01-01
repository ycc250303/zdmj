package com.zdmj.careerReportService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zdmj.careerReportService.entity.CareerDevelopmentReport;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 职业报告查询与条件写入。 */
@Mapper
public interface CareerDevelopmentReportMapper extends BaseMapper<CareerDevelopmentReport> {
    /** 首次创建，用户与岗位唯一键冲突时返回零，成功后回填编号。 */
    int insertIfAbsent(@Param("report") CareerDevelopmentReport report);

    /**
     * 按编号、用户、岗位及预期版本更新报告，只有重新生成时才替换来源快照。
     *
     * @param report 待写入的报告
     * @param expectedRevision 操作开始时的报告版本
     * @param replaceSnapshots 是否同时写入本次生成依据和知识来源
     * @return 实际更新行数
     */
    int replaceIfRevision(@Param("report") CareerDevelopmentReport report, @Param("expectedRevision") long expectedRevision,
            @Param("replaceSnapshots") boolean replaceSnapshots);

    /** 按编号、用户、岗位及版本只更新质量字段与时间，成功后递增版本。 */
    int updateIntegrityIfRevision(@Param("report") CareerDevelopmentReport report, @Param("expectedRevision") long expectedRevision);
}

package com.zdmj.resumeService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.resumeService.dto.ProjectExperienceRequest;
import java.util.List;

/** 当前用户的项目经历栏目业务。 */
public interface ProjectExperienceService {

    /**
     * 完整替换项目经历：先校验全部条目，再删除遗漏记录并新增或更新提交条目。
     * 可选字段省略或为 null 时清空，空列表清空栏目；独立调用建立事务，导入调用加入外层事务。
     *
     * @param actor 已认证操作者，提供唯一可信的用户归属
     * @param items 完整栏目列表，不能为空，条目编号必须为正数且不得重复
     * @throws com.zdmj.common.exception.BusinessException 字段、日期或编号无效，记录不存在或归属不符
     * @throws IllegalStateException 单条写入数量异常或新增编号未回填
     */
    void replaceAll(CurrentActor actor, List<ProjectExperienceRequest> items);
}

package com.zdmj.resumeService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.resumeService.dto.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * 当前用户的一份简历：读取、保存和导入识别。
 */
public interface ResumeService {

    /**
     * 查询当前用户的整份简历。没有技能和经历时返回空列表。
     *
     * @param actor 已认证操作者，包含用户编号
     * @return 空列表或只含一份简历的列表
     */
    List<ResumeContentResponse> getResumeContentList(CurrentActor actor);

    /**
     * 读取当前用户的整份简历。所有栏目为空时返回含空列表与个人资料的对象。
     *
     * @param actor 已认证操作者，包含用户编号
     * @return 整份简历
     */
    ResumeContentResponse getMyResumeContent(CurrentActor actor);

    /**
     * 导入确认时按提交内容替换当前用户的全部栏目；各列表必须提供，失败整体回滚。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param request 整份内容
     * @return 保存后的整份简历
     */
    ResumeContentResponse saveImportedContent(CurrentActor actor, ResumeContentSaveRequest request);

    /**
     * 完整替换当前用户的技能栏目，空列表清空；编号须归属于当前用户且不得重复，失败整体回滚。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param items 完整栏目列表
     * @return 保存后的整份简历
     */
    ResumeContentResponse saveSkills(CurrentActor actor, List<ResumeSkill> items);

    /**
     * 完整替换当前用户的教育经历栏目，空列表清空；编号须归属于当前用户且不得重复，失败整体回滚。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param items 完整栏目列表
     * @return 保存后的整份简历
     */
    ResumeContentResponse saveEducations(CurrentActor actor, List<ResumeEducation> items);

    /**
     * 完整替换当前用户的工作经历栏目，空列表清空；编号须归属于当前用户且不得重复，失败整体回滚。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param items 完整栏目列表
     * @return 保存后的整份简历
     */
    ResumeContentResponse saveCareers(CurrentActor actor, List<ResumeCareer> items);

    /**
     * 完整替换当前用户的项目经历栏目，空列表清空；编号须归属于当前用户且不得重复，失败整体回滚。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param items 完整栏目列表
     * @return 保存后的整份简历
     */
    ResumeContentResponse saveProjects(CurrentActor actor, List<ResumeProject> items);

    /**
     * 完整替换当前用户的获奖信息栏目，空列表清空；编号须归属于当前用户且不得重复，失败整体回滚。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param items 完整栏目列表
     * @return 保存后的整份简历
     */
    ResumeContentResponse saveAwards(CurrentActor actor, List<ResumeAward> items);

    /**
     * 保存个人信息，未提供的字段保持原值，空白字符串清空相应文本。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param info 简历个人资料
     * @return 保存后的整份简历
     */
    ResumeContentResponse savePersonalInfo(CurrentActor actor, ResumePersonalInfo info);

    /**
     * 识别简历纯文本，不写入经历表。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param request 纯文本请求
     * @return 识别结果
     * @throws com.zdmj.common.exception.BusinessException 文本为空或识别失败
     */
    ResumeImportParseResponse parseImport(CurrentActor actor, ResumeTextRequest request);

    /**
     * 从上传文件提取文本后识别简历，不保存文件，也不写入经历表。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param file 非空简历文件
     * @return 识别结果
     * @throws com.zdmj.common.exception.BusinessException 文件为空、无法读取、提取文本为空或识别失败
     */
    ResumeImportParseResponse parseImport(CurrentActor actor, MultipartFile file);
}

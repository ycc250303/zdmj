package com.zdmj.resumeService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.resumeService.api.VersionedStudentProfile;
import com.zdmj.resumeService.dto.ResumeTextRequest;
import com.zdmj.resumeService.dto.StudentCapabilityProfileResponse;
import org.springframework.web.multipart.MultipartFile;

/**
 * 学生就业能力画像服务接口
 */
public interface StudentCapabilityProfileService {

    /**
     * 读取当前用户的画像内容及并发版本，供匹配与报告固定分析依据。
     * @param actor 已认证操作者
     * @return 画像编号、版本及不可变内容，不存在时返回 null
     */
    VersionedStudentProfile findVersionedProfile(CurrentActor actor);

    /**
     * 在调用方事务中共享锁定当前用户画像，锁保持至事务结束。
     * @param actor 已认证操作者
     * @return 画像编号、版本及不可变内容，不存在时返回 null
     */
    VersionedStudentProfile lockCurrentProfile(CurrentActor actor);

    /**
     * 根据当前用户获取画像
     *
     * @param actor 已认证操作者，包含用户编号
     * @return 画像 DTO
     */
    StudentCapabilityProfileResponse getCurrentUserProfile(CurrentActor actor);

    /**
     * 仅查询当前用户画像；若不存在则返回 null
     *
     * @param actor 已认证操作者，包含用户编号
     * @return 画像 DTO 或 null
     */
    StudentCapabilityProfileResponse getCurrentUserProfileOrNull(CurrentActor actor);

    /**
     * 根据纯文本生成学生就业能力画像
     *
     * @param actor 已认证操作者，包含用户编号
     * @param reqDTO 纯文本请求
     * @return 生成后的画像
     * @throws com.zdmj.common.exception.BusinessException 文本为空、生成失败或分析期间画像已经更新
     */
    StudentCapabilityProfileResponse generateProfile(CurrentActor actor, ResumeTextRequest reqDTO);

    /**
     * 从上传文件提取文本后生成画像，不保存文件，使用与纯文本入口相同的 CAS 保存规则。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param file 非空简历文件
     * @return 生成后的画像
     * @throws com.zdmj.common.exception.BusinessException 文件为空、无法读取、提取文本为空、生成失败或画像版本冲突
     */
    StudentCapabilityProfileResponse generateProfile(CurrentActor actor, MultipartFile file);
}

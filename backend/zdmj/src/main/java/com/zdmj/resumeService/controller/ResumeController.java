package com.zdmj.resumeService.controller;

import io.swagger.v3.oas.annotations.Parameter;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.annotation.RateLimit;
import com.zdmj.common.annotation.RateLimitDimension;
import com.zdmj.common.model.Result;
import com.zdmj.resumeService.dto.*;
import com.zdmj.resumeService.service.ResumeService;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.concurrent.TimeUnit;

/** 当前用户简历的查询、栏目保存、导入确认与导入识别入口。 */
@RequiredArgsConstructor
@RestController
@RequestMapping("/resumes")
@Tag(name = "简历管理", description = "当前用户简历的读取、栏目批量保存与导入确认")
public class ResumeController {
    private final ResumeService resumeService;

    @GetMapping("/me/content")
    public Result<ResumeContentResponse> getMyResumeContent(@Parameter(hidden = true) CurrentActor actor) {
        return Result.success("查询简历完整内容成功", resumeService.getMyResumeContent(actor));
    }

    @PutMapping("/import/content")
    public Result<ResumeContentResponse> saveImportedContent(@Parameter(hidden = true) CurrentActor actor,
            @Validated @RequestBody ResumeContentSaveRequest request) {
        return Result.success("保存简历成功", resumeService.saveImportedContent(actor, request));
    }

    /**
     * 完整替换当前用户的技能栏目。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param request 完整栏目列表，空列表清空栏目
     * @return 保存后的整份简历响应
     */
    @PutMapping("/me/skills")
    public Result<ResumeContentResponse> saveSkills(@Parameter(hidden = true) CurrentActor actor,
            @Validated @RequestBody ResumeSectionSaveRequest<ResumeSkill> request) {
        return Result.success("保存栏目成功", resumeService.saveSkills(actor, request.items()));
    }

    /**
     * 完整替换当前用户的教育经历栏目。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param request 完整栏目列表，空列表清空栏目
     * @return 保存后的整份简历响应
     */
    @PutMapping("/me/educations")
    public Result<ResumeContentResponse> saveEducations(@Parameter(hidden = true) CurrentActor actor,
            @Validated @RequestBody ResumeSectionSaveRequest<ResumeEducation> request) {
        return Result.success("保存栏目成功", resumeService.saveEducations(actor, request.items()));
    }

    /**
     * 完整替换当前用户的工作经历栏目。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param request 完整栏目列表，空列表清空栏目
     * @return 保存后的整份简历响应
     */
    @PutMapping("/me/careers")
    public Result<ResumeContentResponse> saveCareers(@Parameter(hidden = true) CurrentActor actor,
            @Validated @RequestBody ResumeSectionSaveRequest<ResumeCareer> request) {
        return Result.success("保存栏目成功", resumeService.saveCareers(actor, request.items()));
    }

    /**
     * 完整替换当前用户的项目经历栏目。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param request 完整栏目列表，空列表清空栏目
     * @return 保存后的整份简历响应
     */
    @PutMapping("/me/projects")
    public Result<ResumeContentResponse> saveProjects(@Parameter(hidden = true) CurrentActor actor,
            @Validated @RequestBody ResumeSectionSaveRequest<ResumeProject> request) {
        return Result.success("保存栏目成功", resumeService.saveProjects(actor, request.items()));
    }

    /**
     * 完整替换当前用户的获奖信息栏目。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param request 完整栏目列表，空列表清空栏目
     * @return 保存后的整份简历响应
     */
    @PutMapping("/me/awards")
    public Result<ResumeContentResponse> saveAwards(@Parameter(hidden = true) CurrentActor actor,
            @Validated @RequestBody ResumeSectionSaveRequest<ResumeAward> request) {
        return Result.success("保存栏目成功", resumeService.saveAwards(actor, request.items()));
    }

    /**
     * 保存当前用户的简历个人资料。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param request 个人资料，省略字段保持原值
     * @return 保存后的整份简历响应
     */
    @PutMapping("/me/personal-info")
    public Result<ResumeContentResponse> savePersonalInfo(@Parameter(hidden = true) CurrentActor actor,
            @Validated @RequestBody ResumePersonalInfo request) {
        return Result.success("保存个人信息成功", resumeService.savePersonalInfo(actor, request));
    }

    @GetMapping("/content")
    public Result<List<ResumeContentResponse>> getResumeContentList(@Parameter(hidden = true) CurrentActor actor) {
        return Result.success("查询简历完整内容成功", resumeService.getResumeContentList(actor));
    }

    /**
     * 识别简历纯文本，返回供用户确认的导入预览。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param request 简历纯文本
     * @return 导入预览响应，不写入数据库
     */
    @RateLimit(dimension = RateLimitDimension.USER, count = 10, interval = 1, timeUnit = TimeUnit.MINUTES)
    @PostMapping(value = "/import/parse", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Result<ResumeImportParseResponse> parseResumeImport(@Parameter(hidden = true) CurrentActor actor,
            @Validated @RequestBody ResumeTextRequest request) {
        return Result.success("简历识别成功", resumeService.parseImport(actor, request));
    }

    /**
     * 从上传文件提取文本并识别简历。文件只在本次请求中读取。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param file 简历文件
     * @return 识别结果
     */
    @RateLimit(dimension = RateLimitDimension.USER, count = 10, interval = 1, timeUnit = TimeUnit.MINUTES)
    @PostMapping(value = "/import/parse", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<ResumeImportParseResponse> parseResumeImportFile(@Parameter(hidden = true) CurrentActor actor,
            @RequestParam("file") MultipartFile file) {
        return Result.success("简历识别成功", resumeService.parseImport(actor, file));
    }
}

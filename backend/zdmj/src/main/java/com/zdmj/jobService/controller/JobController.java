package com.zdmj.jobService.controller;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.model.CreateGroup;
import com.zdmj.common.model.PageDTO;
import com.zdmj.common.model.Result;
import com.zdmj.common.model.UpdateGroup;
import com.zdmj.jobService.dto.JobListItemResponse;
import com.zdmj.jobService.dto.JobPageQueryDTO;
import com.zdmj.jobService.dto.JobRequest;
import com.zdmj.jobService.dto.JobResponse;
import com.zdmj.jobService.service.JobService;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 岗位信息控制器
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/jobs")
@Tag(name = "岗位管理", description = "岗位信息")
public class JobController {

    private final JobService jobService;
    /**
     * 查询岗位详情
     * 
     * @param id 岗位ID
     * @return 岗位详情
     */
    @GetMapping("/{id}")
    public Result<JobListItemResponse> getById(@PathVariable Long id) {
        return Result.success("查询岗位成功", jobService.getDetail(id));
    }

    /**
     * 分页查询所有岗位，多选条件使用同名参数，例如 {@code /jobs?companySizes=1&companySizes=2}。
     *
     * @param query 岗位列表查询条件
     * @return 全部可见岗位的分页结果
     */
    @GetMapping
    public Result<PageDTO<JobListItemResponse>> getPage(@ModelAttribute JobPageQueryDTO query) {
        return Result.success("查询岗位列表成功", jobService.getPage(query));
    }

    /**
     * 分页查询当前用户创建的岗位
     *
     * @param actor 已认证操作者
     * @param query 岗位列表查询条件
     * @return 当前用户创建的岗位分页结果
     */
    @GetMapping("/me")
    public Result<PageDTO<JobListItemResponse>> getMyPage(
            @Parameter(hidden = true) CurrentActor actor,
            @ModelAttribute JobPageQueryDTO query) {
        return Result.success("查询我的岗位成功", jobService.getMyPage(actor, query));
    }

    /**
     * 创建岗位
     *
     * @param actor 已认证操作者
     * @param request 岗位请求
     * @return 创建的岗位
     */
    @PostMapping
    public Result<JobResponse> create(@Parameter(hidden = true) CurrentActor actor,
            @Validated(CreateGroup.class) @RequestBody JobRequest request) {
        return Result.success("创建岗位成功", jobService.create(actor, request));
    }

    /**
     * 更新岗位
     *
     * @param actor 已认证操作者
     * @param request 岗位请求
     * @return 更新的岗位
     */
    @PutMapping
    public Result<JobResponse> update(@Parameter(hidden = true) CurrentActor actor,
            @Validated(UpdateGroup.class) @RequestBody JobRequest request) {
        return Result.success("更新岗位成功", jobService.update(actor, request));
    }

    /**
     * 删除岗位
     *
     * @param actor 已认证操作者
     * @param id 岗位ID
     */
    @DeleteMapping("/{id}")
    public Result<Void> delete(@Parameter(hidden = true) CurrentActor actor, @PathVariable Long id) {
        jobService.delete(actor, id);
        return Result.success("删除岗位成功", null);
    }
}

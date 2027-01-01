package com.zdmj.conversationService.controller;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.model.PageDTO;
import com.zdmj.common.model.Result;
import com.zdmj.conversationService.dto.ConversationConfig;
import com.zdmj.conversationService.dto.ConversationResponse;
import com.zdmj.conversationService.service.ConversationService;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 对话控制器
 */
@RequiredArgsConstructor
@RestController
@RequestMapping("/conversations")
@Tag(name = "会话管理", description = "对话会话的创建、查询与删除")
public class ConversationController {

    private final ConversationService conversationService;

    /**
     * 创建会话
     *
     * @param actor 已认证操作者，包含用户编号
     * @param config 完整检索范围，必须指定系统知识库开关和个人文档范围
     * @return 创建的会话
     */
    @PostMapping
    public Result<ConversationResponse> createConversation(@Parameter(hidden = true) CurrentActor actor,
            @Valid @RequestBody ConversationConfig config) {
        return Result.success("会话创建成功", conversationService.create(actor, config));
    }

    /**
     * 根据ID查询会话
     *
     * @param actor 已认证操作者，包含用户编号
     * @param id 会话ID
     * @return 查询的会话
     */
    @GetMapping("/{id}")
    public Result<ConversationResponse> getConversationById(@Parameter(hidden = true) CurrentActor actor, @PathVariable Long id) {
        return Result.success("会话查询成功", conversationService.getById(actor, id));
    }

    /**
     * 分页查询会话列表，默认每页20条，上限100条，按更新时间与编号倒序
     *
     * @param actor 已认证操作者，包含用户编号
     * @param page 页码，默认1，非正数按默认处理
     * @param limit 每页数量，默认20，上限100
     * @return 当前页会话及总数量
     */
    @GetMapping
    public Result<PageDTO<ConversationResponse>> getConversations(@Parameter(hidden = true) CurrentActor actor,
            @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer limit) {
        return Result.success("会话列表查询成功", conversationService.getByPage(actor, page, limit));
    }

    /**
     * 修改会话标题
     *
     * @param actor 已认证操作者，包含用户编号
     * @param id    会话ID
     * @param title 新会话标题
     * @return 更新后的会话
     */
    @PutMapping("/{id}/title")
    public Result<ConversationResponse> updateTitle(@Parameter(hidden = true) CurrentActor actor, @PathVariable Long id, @RequestParam("title") String title) {
        return Result.success("会话标题修改成功", conversationService.updateTitle(actor, id, title));
    }

    /**
     * 更新检索配置（仅尚未发出首条消息时）。
     *
     * @param actor 已认证操作者，包含用户编号
     * @param id 会话编号
     * @param config 完整检索范围
     * @param configVersion 最近读取的配置版本
     * @return 更新后的会话
     */
    @PutMapping("/{id}/config")
    public Result<ConversationResponse> updateConfig(@Parameter(hidden = true) CurrentActor actor,
            @PathVariable Long id, @Valid @RequestBody ConversationConfig config,
            @RequestParam(required = false) @NotNull(message = "配置版本不能为空")
            @PositiveOrZero(message = "配置版本不能为负数") Long configVersion) {
        return Result.success("会话配置更新成功", conversationService.updateConfig(actor, id, config, configVersion));
    }

    /**
     * 删除会话
     *
     * @param actor 已认证操作者，包含用户编号
     * @param id 会话ID
     * @return 删除的会话
     */
    @DeleteMapping("/{id}")
    public Result<String> deleteConversation(@Parameter(hidden = true) CurrentActor actor, @PathVariable Long id) {
        conversationService.delete(actor, id);
        return Result.success("会话删除成功", null);
    }
}

package com.zdmj.conversationService.controller;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.model.PageDTO;
import com.zdmj.common.model.Result;
import com.zdmj.conversationService.dto.MessageResponse;
import com.zdmj.conversationService.service.MessageService;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 提供会话历史消息分页查询入口。
 */
@RequiredArgsConstructor
@RestController
@RequestMapping("/messages")
@Validated
@Tag(name = "对话消息", description = "消息发送、流式回复与历史查询")
public class MessageController {

    private final MessageService messageService;

    /**
     * 分页查询会话消息列表（须为当前用户所属会话）
     *
     * @param actor 已认证操作者，包含用户编号
     * @param conversationId 会话ID（必填）
     * @param page           页码，默认 1
     * @param limit          每页条数，默认 20，最大 100
     * @return 当前用户所属会话的消息分页结果
     */
    @GetMapping
    public Result<PageDTO<MessageResponse>> getMessagesByConversationId(@Parameter(hidden = true) CurrentActor actor,
            @RequestParam Long conversationId,
            @RequestParam(required = false, defaultValue = "1") Integer page,
            @RequestParam(required = false, defaultValue = "20") Integer limit) {
        return Result.success("查询消息列表成功",
                messageService.getMessagesByConversationId(actor, conversationId, page, limit));
    }
}

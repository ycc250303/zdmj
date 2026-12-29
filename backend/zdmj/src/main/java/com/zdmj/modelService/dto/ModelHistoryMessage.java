package com.zdmj.modelService.dto;

import com.zdmj.modelService.enums.ModelMessageRole;

import java.util.Objects;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

/**
 * 模型历史消息，只表达角色和原文，不携带持久化类型。
 *
 * @param role 用户或助手角色
 * @param content 非空白的历史原文
 */
public record ModelHistoryMessage(ModelMessageRole role, String content) {
    /**
     * 创建具有有效角色和正文的历史消息。
     *
     * <p>构造结果：保留原始正文的不可变历史消息。
     *
     * @param role 非空的用户或助手角色
     * @param content 非空白的历史消息原文
     * @throws NullPointerException 历史角色为空时抛出
     * @throws IllegalArgumentException 正文为空或空白时抛出
     */
    public ModelHistoryMessage {
        Objects.requireNonNull(role, "历史角色不能为空");
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("历史消息内容不能为空白");
        }
    }

    /**
     * 按历史角色生成 Spring AI 消息，无参数。
     * @return 保留历史原文的用户或助手消息
     */
    public Message toMessage() {
        return switch (role) {
            case USER -> new UserMessage(content);
            case ASSISTANT -> new AssistantMessage(content);
        };
    }
}

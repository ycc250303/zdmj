package com.zdmj.conversationService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.zdmj.conversationService.dto.ToolCallRecord;
import com.zdmj.conversationService.entity.Message;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 消息 Mapper 骨架
 */
@Mapper
public interface MessageMapper extends BaseMapper<Message> {

    /** 最近若干轮用户问题与关联助手回复，按序排列；读取范围同时限制用户和会话。 */
    List<Message> selectContextHistory(@Param("userId") Long userId,
            @Param("conversationId") Long conversationId, @Param("maxTurns") int maxTurns);

    /** 会话行锁内检查是否已有生成中的回复。 */
    boolean hasProcessing(@Param("userId") Long userId, @Param("conversationId") Long conversationId);

    /**
     * 将生成中的助手回复转为终态，同时保存正文和工具记录。
     * @param id 助手消息编号
     * @param userId 所属用户编号
     * @param conversationId 所属会话编号
     * @param content 已收到的回答正文
     * @param generationStatus 目标终态码
     * @param toolCalls 按调用序号排列的工具记录列表，无调用时为空列表
     * @return 实际更新行数
     */
    int finishAssistant(@Param("id") Long id, @Param("userId") Long userId,
            @Param("conversationId") Long conversationId, @Param("content") String content,
            @Param("generationStatus") int generationStatus, @Param("toolCalls") List<ToolCallRecord> toolCalls);

    /** 单实例启动时将进程中断留下的生成状态转为失败，保留现有内容。 */
    int recoverInterrupted();

    /**
     * 按会话分页查询消息（分页由 MyBatis-Plus 插件处理）。
     */
    IPage<Message> selectPageByConversationId(IPage<Message> page, @Param("conversationId") Long conversationId);
}

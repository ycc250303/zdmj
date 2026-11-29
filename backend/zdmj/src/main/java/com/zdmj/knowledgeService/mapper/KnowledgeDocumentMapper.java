package com.zdmj.knowledgeService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zdmj.knowledgeService.api.KnowledgeReference;
import com.zdmj.knowledgeService.entity.KnowledgeDocument;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface KnowledgeDocumentMapper extends BaseMapper<KnowledgeDocument> {

    /** 短事务内按文档及用户编号锁定一条记录。 */
    KnowledgeDocument selectOwnedForUpdate(@Param("id") Long id,
            @Param("userId") Long userId);

    /** 按报告可读范围批量查询来源，本人私有库及系统学习路线库可见。 */
    List<KnowledgeReference> selectReportReferences(
            @Param("userId") Long userId,
            @Param("documentIds") List<Long> documentIds);

}

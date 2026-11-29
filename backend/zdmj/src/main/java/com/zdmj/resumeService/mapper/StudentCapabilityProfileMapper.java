package com.zdmj.resumeService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zdmj.resumeService.entity.StudentCapabilityProfile;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 学生就业能力画像 Mapper
 */
@Mapper
public interface StudentCapabilityProfileMapper extends BaseMapper<StudentCapabilityProfile> {

    /** 首次保存；用户已有画像时不写入并返回零，成功时回填画像编号。 
     * 
     * @param profile 学生就业能力画像
     * @return 插入的行数
     * @throws com.zdmj.common.exception.BusinessException 用户已有画像时不写入并返回零，成功时回填画像编号。
     */
    int insertIfAbsent(@Param("profile") StudentCapabilityProfile profile);

    /** 完整替换所属用户的指定版本画像并递增版本；版本变化或记录不存在时返回零。 
     * 
     * @param profile 学生就业能力画像
     * @param expectedRevision 期望版本
     * @return 插入的行数
     * @throws com.zdmj.common.exception.BusinessException 版本变化或记录不存在时返回零。
     */
    int replaceIfRevision(@Param("profile") StudentCapabilityProfile profile,
            @Param("expectedRevision") long expectedRevision);
}

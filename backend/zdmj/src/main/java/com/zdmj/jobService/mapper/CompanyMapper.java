package com.zdmj.jobService.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zdmj.jobService.entity.Company;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface CompanyMapper extends BaseMapper<Company> {

    /**
     * 按公司名称原子插入，已有同名公司时保持其资料不变。
     *
     * @param company 待创建公司，成功插入时回填编号
     * @return 插入成功为 1，同名冲突为 0
     */
    int insertIfAbsent(Company company);
}

package com.zdmj.modelService.dto;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.zdmj.modelService.enums.ModelCode;

/**
 * 模型设置页面数据，包含当前配置、密钥掩码与可选模型目录。
 *
 * @param configured 是否存在配置；没有记录时为 false，当前配置字段为空，模型目录仍然返回。
 * @param modelCode 配置所选模型的规范目录编号。
 * @param modelDisplayName 模型目录中的展示名称。
 * @param apiKeyMasked 供应商密钥掩码，不包含完整明文或密文。
 * @param models 可供选择的模型目录，顺序与模型枚举一致。
 */
public record UserLlmConfigResponse(
        boolean configured,
        String modelCode,
        String modelDisplayName,
        String apiKeyMasked,
        List<ModelCode> models) {

    /**
     * 创建模型设置页面响应，固定可选模型目录的集合结构。
     *
     * @param configured 当前用户是否存在模型配置
     * @param modelCode 当前模型的规范编号，未配置时为空
     * @param modelDisplayName 当前模型展示名称，未配置时为空
     * @param apiKeyMasked 仅用于展示的密钥掩码，未配置时为空
     * @param models 按模型枚举顺序排列的可选目录
     */
    public UserLlmConfigResponse {
        models = models == null ? null
                : Collections.unmodifiableList(new ArrayList<>(models));
    }
}

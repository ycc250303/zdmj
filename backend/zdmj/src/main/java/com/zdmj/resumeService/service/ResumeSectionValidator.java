package com.zdmj.resumeService.service;

import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 简历栏目共用的字段、编号、资源归属与写入数量校验。 */
@Component
@RequiredArgsConstructor
public class ResumeSectionValidator {
    private final Validator validator;

    /** 按持久化编号建立当前用户已有条目的索引，重复编号作为数据异常传播。 */
    public <T> Map<Long, T> indexById(List<T> existing, Function<T, Long> id) {
        return existing.stream().collect(Collectors.toMap(id, Function.identity()));
    }

    /**
     * 校验提交条目并收集已有编号；新条目的编号允许为空。
     *
     * @param incoming 完整栏目列表
     * @param id 条目编号读取方法
     * @return 去重后的非空编号集合
     * @throws BusinessException 条目为空、编号非正数或重复
     */
    public <T> Set<Long> incomingIds(List<T> incoming, Function<T, Long> id) {
        Set<Long> ids = new HashSet<>();
        for (T item : incoming) {
            if (item == null) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "栏目条目不能为空");
            }
            Long value = id.apply(item);
            if (value != null && (value <= 0 || !ids.add(value))) {
                throw new BusinessException(ErrorCode.VALIDATION_ERROR, "条目编号必须为正数且不得重复");
            }
        }
        return ids;
    }

    /** 必须存在的单条写入发生数量异常时终止事务，并暴露实现异常。 */
    public void requireOne(int affected) {
        if (affected != 1) {
            throw new IllegalStateException("简历单条写入预期影响一条记录，实际为 " + affected);
        }
    }

    /**
     * 按保存场景校验字段，任意约束不满足时立即拒绝。
     *
     * @param dto 待校验请求
     * @param groups 校验分组，未指定时使用默认分组
     * @throws BusinessException 请求违反字段约束
     */
    public <T> void validateForSave(T dto, Class<?>... groups) {
        Set<ConstraintViolation<T>> violations = validator.validate(dto, groups);
        if (!violations.isEmpty()) {
            String detail = violations.stream()
                    .map(v -> v.getPropertyPath() + ": " + v.getMessage())
                    .collect(Collectors.joining("; "));
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, detail);
        }
    }

    /**
     * 确认记录存在且属于当前用户。不存在时抛出调用方给出的错误码，归属不符时拒绝访问。
     *
     * @param id 记录编号
     * @param userId 当前用户编号
     * @param findById 按编号读取记录
     * @param ownerId 读取记录所属用户
     * @param notFound 记录不存在时的错误码
     * @return 属于当前用户的记录
     */
    public <T> T requireOwned(Long id, Long userId, Function<Long, T> findById, Function<T, Long> ownerId,
            ErrorCode notFound) {
        T item = findById.apply(id);
        if (item == null) {
            throw new BusinessException(notFound);
        }
        if (!ownerId.apply(item).equals(userId)) {
            throw new BusinessException(ErrorCode.NO_PERMISSION);
        }
        return item;
    }

}

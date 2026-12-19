package com.zdmj.resumeService.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.model.CreateGroup;
import com.zdmj.resumeService.dto.ResumeCareer;
import com.zdmj.resumeService.entity.Career;
import com.zdmj.resumeService.mapper.CareerMapper;
import com.zdmj.resumeService.service.CareerService;
import com.zdmj.resumeService.service.ResumeSectionValidator;
import com.zdmj.resumeService.service.ExperienceDateValidator;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 工作经历的完整替换、资源归属及事务实现。 */
@Service
@RequiredArgsConstructor
public class CareerServiceImpl implements CareerService {
    private final CareerMapper careerMapper;
    private final Clock clock;
    private final ResumeSectionValidator sectionValidator;

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void replaceAll(CurrentActor actor, List<ResumeCareer> incoming) {
        Long userId = actor.userId();
        Objects.requireNonNull(incoming, "栏目列表不能为空");
        List<Career> existing = careerMapper.selectByUserId(userId);
        Map<Long, Career> owned = sectionValidator.indexById(existing, Career::getId);
        Set<Long> ids = sectionValidator.incomingIds(incoming, ResumeCareer::id);
        for (ResumeCareer dto : incoming) {
            sectionValidator.validateForSave(dto, CreateGroup.class);
            ExperienceDateValidator.rejectIfEndBeforeStart(dto.startDate(), dto.endDate(), ErrorCode.CAREER_LEAVE_TIME_INVALID);
            if (dto.id() != null && !owned.containsKey(dto.id())) {
                sectionValidator.requireOwned(dto.id(), userId, careerMapper::selectById, Career::getUserId, ErrorCode.CAREER_NOT_FOUND);
            }
        }
        for (Career item : existing) {
            if (!ids.contains(item.getId())) {
                sectionValidator.requireOne(careerMapper.delete(new LambdaQueryWrapper<Career>()
                        .eq(Career::getId, item.getId()).eq(Career::getUserId, userId)));
            }
        }
        for (ResumeCareer dto : incoming) {
            if (dto.id() == null) {
                Career item = new Career();
                item.setUserId(userId);
                item.setCompany(dto.company());
                item.setPosition(dto.position());
                item.setStartDate(dto.startDate());
                item.setEndDate(dto.endDate());
                item.setDetails(dto.details());
                sectionValidator.requireOne(careerMapper.insert(item));
                Objects.requireNonNull(item.getId(), "新增记录编号未回填");
            } else {
                sectionValidator.requireOne(careerMapper.replaceOwned(userId, dto, LocalDateTime.now(clock)));
            }
        }
    }
}

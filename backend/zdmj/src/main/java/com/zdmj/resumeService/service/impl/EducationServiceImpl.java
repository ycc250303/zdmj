package com.zdmj.resumeService.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.model.CreateGroup;
import com.zdmj.resumeService.dto.ResumeEducation;
import com.zdmj.resumeService.entity.Education;
import com.zdmj.resumeService.mapper.EducationMapper;
import com.zdmj.resumeService.service.EducationService;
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

/** 教育经历的完整替换、资源归属及事务实现。 */
@Service
@RequiredArgsConstructor
public class EducationServiceImpl implements EducationService {
    private final EducationMapper educationMapper;
    private final Clock clock;
    private final ResumeSectionValidator sectionValidator;

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void replaceAll(CurrentActor actor, List<ResumeEducation> incoming) {
        Long userId = actor.userId();
        Objects.requireNonNull(incoming, "栏目列表不能为空");
        List<Education> existing = educationMapper.selectByUserId(userId);
        Map<Long, Education> owned = sectionValidator.indexById(existing, Education::getId);
        Set<Long> ids = sectionValidator.incomingIds(incoming, ResumeEducation::id);
        for (ResumeEducation dto : incoming) {
            sectionValidator.validateForSave(dto, CreateGroup.class);
            ExperienceDateValidator.rejectIfEndBeforeStart(dto.startDate(), dto.endDate(), ErrorCode.EDUCATION_GRADUATE_TIME_INVALID);
            if (dto.id() != null && !owned.containsKey(dto.id())) {
                sectionValidator.requireOwned(dto.id(), userId, educationMapper::selectById, Education::getUserId, ErrorCode.EDUCATION_NOT_FOUND);
            }
        }
        for (Education item : existing) {
            if (!ids.contains(item.getId())) {
                sectionValidator.requireOne(educationMapper.delete(new LambdaQueryWrapper<Education>()
                        .eq(Education::getId, item.getId()).eq(Education::getUserId, userId)));
            }
        }
        for (ResumeEducation dto : incoming) {
            if (dto.id() == null) {
                Education item = new Education();
                item.setUserId(userId);
                item.setSchool(dto.school());
                item.setMajor(dto.major());
                item.setDegree(dto.degree());
                item.setStartDate(dto.startDate());
                item.setEndDate(dto.endDate());
                item.setGpa(dto.gpa());
                sectionValidator.requireOne(educationMapper.insert(item));
                Objects.requireNonNull(item.getId(), "新增记录编号未回填");
            } else {
                sectionValidator.requireOne(educationMapper.replaceOwned(userId, dto, LocalDateTime.now(clock)));
            }
        }
    }
}

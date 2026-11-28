package com.zdmj.resumeService.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.model.CreateGroup;
import com.zdmj.resumeService.dto.ProjectExperienceRequest;
import com.zdmj.resumeService.entity.ProjectExperience;
import com.zdmj.resumeService.mapper.ProjectExperienceMapper;
import com.zdmj.resumeService.service.ProjectExperienceService;
import com.zdmj.resumeService.service.ResumeSectionValidator;
import com.zdmj.resumeService.service.ExperienceDateValidator;
import com.zdmj.resumeService.enums.ProjectStatusEnum;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 项目经历的完整替换、资源归属及事务实现。 */
@Service
@RequiredArgsConstructor
public class ProjectExperienceServiceImpl implements ProjectExperienceService {
    private final ProjectExperienceMapper projectExperienceMapper;
    private final Clock clock;
    private final ResumeSectionValidator sectionValidator;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void replaceAll(CurrentActor actor, List<ProjectExperienceRequest> incoming) {
        Long userId = actor.userId();
        Objects.requireNonNull(incoming, "栏目列表不能为空");
        List<ProjectExperience> existing = projectExperienceMapper.selectByUserId(userId);
        Map<Long, ProjectExperience> owned = sectionValidator.indexById(existing, ProjectExperience::getId);
        Set<Long> ids = sectionValidator.incomingIds(incoming, ProjectExperienceRequest::id);
        for (ProjectExperienceRequest dto : incoming) {
            sectionValidator.validateForSave(dto, CreateGroup.class);
            ExperienceDateValidator.rejectIfEndBeforeStart(dto.startDate(), dto.endDate(), ErrorCode.PROJECT_END_TIME_INVALID);
            if (dto.id() != null && !owned.containsKey(dto.id())) {
                sectionValidator.requireOwned(dto.id(), userId, projectExperienceMapper::selectById, ProjectExperience::getUserId, ErrorCode.PROJECT_EXPERIENCE_NOT_FOUND);
            }
        }
        for (ProjectExperience item : existing) {
            if (!ids.contains(item.getId())) {
                sectionValidator.requireOne(projectExperienceMapper.delete(new LambdaQueryWrapper<ProjectExperience>()
                        .eq(ProjectExperience::getId, item.getId()).eq(ProjectExperience::getUserId, userId)));
            }
        }
        for (ProjectExperienceRequest dto : incoming) {
            if (dto.id() == null) {
                ProjectExperience item = new ProjectExperience();
                item.setUserId(userId);
                item.setName(dto.name());
                item.setStartDate(dto.startDate());
                item.setEndDate(dto.endDate());
                item.setRole(dto.role());
                item.setDescription(dto.description());
                item.setContribution(dto.contribution());
                item.setTechStack(dto.techStack());
                item.setHighlights(dto.highlights());
                item.setUrl(dto.url());
                item.setStatus(ProjectStatusEnum.COMMITTED.getCode());
                sectionValidator.requireOne(projectExperienceMapper.insert(item));
                Objects.requireNonNull(item.getId(), "新增记录编号未回填");
            } else {
                sectionValidator.requireOne(projectExperienceMapper.replaceOwned(userId, dto, LocalDateTime.now(clock)));
            }
        }
    }
}

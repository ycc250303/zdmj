package com.zdmj.resumeService.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.model.CreateGroup;
import com.zdmj.resumeService.dto.ResumeSkill;
import com.zdmj.resumeService.entity.Skill;
import com.zdmj.resumeService.mapper.SkillMapper;
import com.zdmj.resumeService.service.SkillService;
import com.zdmj.resumeService.service.ResumeSectionValidator;
import org.springframework.util.StringUtils;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 技能的完整替换、资源归属及事务实现。 */
@Service
@RequiredArgsConstructor
public class SkillServiceImpl implements SkillService {
    private final SkillMapper skillMapper;
    private final Clock clock;
    private final ResumeSectionValidator sectionValidator;

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void replaceAll(CurrentActor actor, List<ResumeSkill> incoming) {
        Long userId = actor.userId();
        Objects.requireNonNull(incoming, "栏目列表不能为空");
        List<Skill> existing = skillMapper.selectByUserId(userId);
        Map<Long, Skill> owned = sectionValidator.indexById(existing, Skill::getId);
        Set<Long> ids = sectionValidator.incomingIds(incoming, ResumeSkill::id);
        for (ResumeSkill dto : incoming) {
            sectionValidator.validateForSave(dto, CreateGroup.class);
            if (dto.id() != null && !owned.containsKey(dto.id())) {
                sectionValidator.requireOwned(dto.id(), userId, skillMapper::selectById, Skill::getUserId, ErrorCode.SKILL_NOT_FOUND);
            }
        }
        for (Skill item : existing) {
            if (!ids.contains(item.getId())) {
                sectionValidator.requireOne(skillMapper.delete(new LambdaQueryWrapper<Skill>()
                        .eq(Skill::getId, item.getId()).eq(Skill::getUserId, userId)));
            }
        }
        for (ResumeSkill dto : incoming) {
            dto = new ResumeSkill(dto.id(), dto.name().trim(), StringUtils.hasText(dto.description()) ? dto.description().trim() : null);
            if (dto.id() == null) {
                Skill item = new Skill();
                item.setUserId(userId);
                item.setName(dto.name());
                item.setDescription(dto.description());
                sectionValidator.requireOne(skillMapper.insert(item));
                Objects.requireNonNull(item.getId(), "新增记录编号未回填");
            } else {
                sectionValidator.requireOne(skillMapper.replaceOwned(userId, dto, LocalDateTime.now(clock)));
            }
        }
    }
}

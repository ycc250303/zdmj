package com.zdmj.resumeService.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.model.CreateGroup;
import com.zdmj.resumeService.dto.ResumeAward;
import com.zdmj.resumeService.entity.Award;
import com.zdmj.resumeService.mapper.AwardMapper;
import com.zdmj.resumeService.service.AwardService;
import com.zdmj.resumeService.service.ResumeSectionValidator;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 荣誉的完整替换、资源归属及事务实现。 */
@Service
@RequiredArgsConstructor
public class AwardServiceImpl implements AwardService {
    private final AwardMapper awardMapper;
    private final Clock clock;
    private final ResumeSectionValidator sectionValidator;

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void replaceAll(CurrentActor actor, List<ResumeAward> incoming) {
        Long userId = actor.userId();
        Objects.requireNonNull(incoming, "栏目列表不能为空");
        List<Award> existing = awardMapper.selectByUserId(userId);
        Map<Long, Award> owned = sectionValidator.indexById(existing, Award::getId);
        Set<Long> ids = sectionValidator.incomingIds(incoming, ResumeAward::id);
        for (ResumeAward dto : incoming) {
            sectionValidator.validateForSave(dto, CreateGroup.class);
            if (dto.id() != null && !owned.containsKey(dto.id())) {
                sectionValidator.requireOwned(dto.id(), userId, awardMapper::selectById, Award::getUserId, ErrorCode.AWARD_NOT_FOUND);
            }
        }
        for (Award item : existing) {
            if (!ids.contains(item.getId())) {
                sectionValidator.requireOne(awardMapper.delete(new LambdaQueryWrapper<Award>()
                        .eq(Award::getId, item.getId()).eq(Award::getUserId, userId)));
            }
        }
        for (ResumeAward dto : incoming) {
            if (dto.id() == null) {
                Award item = new Award();
                item.setUserId(userId);
                item.setName(dto.name());
                item.setAwardDate(dto.awardDate());
                item.setDescription(dto.description());
                sectionValidator.requireOne(awardMapper.insert(item));
                Objects.requireNonNull(item.getId(), "新增记录编号未回填");
            } else {
                sectionValidator.requireOne(awardMapper.replaceOwned(userId, dto, LocalDateTime.now(clock)));
            }
        }
    }
}

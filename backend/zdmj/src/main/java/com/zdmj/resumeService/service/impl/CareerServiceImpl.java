package com.zdmj.resumeService.service.impl;

import com.zdmj.common.context.CurrentActor;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.resumeService.service.ExperienceDateValidator;
import com.zdmj.resumeService.dto.CareerRequest;
import com.zdmj.resumeService.dto.CareerResponse;
import com.zdmj.resumeService.entity.Career;
import com.zdmj.resumeService.mapper.CareerMapper;
import com.zdmj.resumeService.mapper.CareerStructMapper;
import com.zdmj.resumeService.service.CareerService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Slf4j
@RequiredArgsConstructor
@Service
public class CareerServiceImpl extends ServiceImpl<CareerMapper, Career> implements CareerService {

    private final CareerStructMapper careerPatchMapper;

    @Override
    public CareerResponse create(CurrentActor actor, CareerRequest careerRequest) {
        Long userId = actor.userId();
        ExperienceDateValidator.rejectIfEndBeforeStart(
                careerRequest.startDate(),
                careerRequest.endDate(),
                ErrorCode.CAREER_LEAVE_TIME_INVALID);

        Career career = new Career();
        career.setUserId(userId);
        career.setCompany(careerRequest.company());
        career.setPosition(careerRequest.position());
        career.setStartDate(careerRequest.startDate());
        career.setEndDate(careerRequest.endDate());
        career.setDetails(careerRequest.details());
        boolean saved = save(career);
        if (!saved) {
            throw new BusinessException(ErrorCode.CAREER_ADD_FAILED);
        }
        log.info("用户 {} 添加工作经历成功: id={}", userId, career.getId());
        return convertToResponse(career);
    }

    @Override
    public CareerResponse update(CurrentActor actor, CareerRequest careerRequest) {
        Long userId = actor.userId();
        Career career = requireCareerAndCheckOwnership(careerRequest.id(), userId, "修改");
        return updateOwned(career, careerRequest);
    }

    @Override
    public CareerResponse updateOwned(Career existing, CareerRequest careerRequest) {
        careerPatchMapper.updateEntityFromDto(careerRequest, existing);
        ExperienceDateValidator.rejectIfEndBeforeStart(
                existing.getStartDate(), existing.getEndDate(), ErrorCode.CAREER_LEAVE_TIME_INVALID);
        if (!updateById(existing)) {
            throw new BusinessException(ErrorCode.CAREER_UPDATE_FAILED);
        }
        log.info("用户 {} 更新工作经历成功: id={}", existing.getUserId(), existing.getId());
        return convertToResponse(existing);
    }

    @Override
    public void delete(CurrentActor actor, Long id) {
        Long userId = actor.userId();
        requireCareerAndCheckOwnership(id, userId, "删除");
        deleteOwned(id);
    }

    @Override
    public void deleteOwned(Long id) {
        if (!removeById(id)) {
            throw new BusinessException(ErrorCode.CAREER_DELETE_FAILED);
        }
        log.info("删除工作经历成功: id={}", id);
    }

    private CareerResponse convertToResponse(Career career) {
        return new CareerResponse(career.getId(), career.getUserId(), career.getCompany(), career.getPosition(),
                career.getStartDate(), career.getEndDate(), career.getDetails());
    }

    private Career requireCareer(Long id) {
        Career career = baseMapper.selectById(id);
        if (career == null) {
            throw new BusinessException(ErrorCode.CAREER_NOT_FOUND);
        }
        return career;
    }

    private Career requireCareerAndCheckOwnership(Long id, Long userId, String action) {
        Career career = requireCareer(id);
        if (!career.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.NO_PERMISSION,
                    ErrorCode.NO_PERMISSION.getMessage() + action + "他人工作经历");
        }
        return career;
    }
}

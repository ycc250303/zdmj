package com.zdmj.resumeService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.jobService.service.JobService;
import com.zdmj.jobService.api.JobListItemResponse;
import com.zdmj.jobService.dto.JobRequest;
import com.zdmj.jobService.enums.JobEmploymentEnum;

/** 验证业务接口、DTO、枚举、独立 API 及公共身份允许被跨模块引用的字节码样例。 */
public class PublicDependencyFixture {
    JobService reader;
    JobListItemResponse response;
    JobRequest request;
    JobEmploymentEnum employment;
    CurrentActor actor;
}

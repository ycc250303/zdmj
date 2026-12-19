package com.zdmj.resumeService.service;

import com.zdmj.jobService.dto.JobRequest;
import com.zdmj.jobService.controller.JobController;
import com.zdmj.jobService.entity.Job;
import com.zdmj.jobService.enums.JobEmploymentEnum;
import com.zdmj.jobService.mapper.JobMapper;
import com.zdmj.jobService.service.JobService;
import com.zdmj.jobService.service.impl.JobServiceImpl;

/** 验证跨模块内部依赖被架构检查拒绝的字节码样例。 */
public class ForeignInternalDependencyFixture {
    JobRequest request;
    JobController controller;
    JobService service;
    JobMapper mapper;
    Job entity;
    JobServiceImpl implementation;
    JobEmploymentEnum enumeration;
}

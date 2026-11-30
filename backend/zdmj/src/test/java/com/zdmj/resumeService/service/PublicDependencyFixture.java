package com.zdmj.resumeService.service;

import com.zdmj.common.context.CurrentActor;
import com.zdmj.jobService.api.JobReader;

/** 验证公开接口和公共身份允许被业务模块引用的字节码样例。 */
public class PublicDependencyFixture {
    JobReader reader;
    CurrentActor actor;
}

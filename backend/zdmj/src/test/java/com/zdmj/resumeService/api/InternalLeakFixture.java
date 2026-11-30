package com.zdmj.resumeService.api;

import com.zdmj.resumeService.dto.StudentCapabilityProfileResponse;

/** 验证公开接口泄漏内部类型时架构检查失败的字节码样例。 */
public class InternalLeakFixture {
    StudentCapabilityProfileResponse internal;
}

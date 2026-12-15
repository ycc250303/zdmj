package com.zdmj.resumeService.api;

import com.zdmj.resumeService.dto.StudentCapabilityProfileResponse;
import com.zdmj.resumeService.entity.StudentCapabilityProfile;

/** 验证独立 API 可以复用 DTO，并且不能泄漏持久化实体的字节码样例。 */
public class InternalLeakFixture {
    StudentCapabilityProfileResponse internal;
    StudentCapabilityProfile entity;
}

package com.zdmj.resumeService.api;

/**
 * 已保存画像及其并发标识。
 * @param id 画像编号，对应 student_capability_profiles.id
 * @param revision 修改版本，正整数
 * @param profile 不可变画像内容
 */
public record VersionedStudentProfile(Long id, Long revision, StudentProfileSnapshot profile) {
    public VersionedStudentProfile {
        if (id == null || id <= 0 || revision == null || revision <= 0 || profile == null) {
            throw new IllegalArgumentException("画像编号、版本及内容必须有效");
        }
    }
}

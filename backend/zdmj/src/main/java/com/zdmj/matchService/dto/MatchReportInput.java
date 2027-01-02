package com.zdmj.matchService.dto;

import com.zdmj.jobService.dto.JobListItemResponse;
import com.zdmj.resumeService.dto.VersionedStudentProfile;

/**
 * 已验证来源一致的报告生成输入。
 * @param job 岗位与公司快照
 * @param profile 画像内容及编号、版本
 * @param match 匹配内容及编号
 * @param matchRevision 匹配修改版本，正整数
 */
public record MatchReportInput(JobListItemResponse job, VersionedStudentProfile profile,
        JobStudentMatchResponse match, Long matchRevision) {
    public MatchReportInput {
        if (job == null || profile == null || match == null || matchRevision == null || matchRevision <= 0) {
            throw new IllegalArgumentException("报告输入及匹配版本必须有效");
        }
    }
}

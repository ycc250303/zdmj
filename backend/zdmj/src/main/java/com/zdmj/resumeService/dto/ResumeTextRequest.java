package com.zdmj.resumeService.dto;

import jakarta.validation.constraints.Size;

/**
 * 简历导入识别与能力画像生成共用的纯文本请求。上传文件走各自接口的 multipart 请求。
 *
 * @param rawText 简历纯文本。空白文本会被拒绝。
 */
public record ResumeTextRequest(
        @Size(max = 50000, message = "简历文本长度不能超过50000个字符")
        String rawText) {
}

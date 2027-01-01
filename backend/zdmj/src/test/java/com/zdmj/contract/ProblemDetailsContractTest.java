package com.zdmj.contract;

import com.zdmj.common.config.WebMvcConfig;
import com.zdmj.common.exception.ErrorCode;
import com.zdmj.common.exception.GlobalExceptionHandler;
import com.zdmj.common.exception.ProblemDetailSupport;
import com.zdmj.contract.support.ContractProbeController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = ContractProbeController.class, useDefaultFilters = false)
@Import({ContractProbeController.class, GlobalExceptionHandler.class, WebMvcConfig.class})
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("mvc-contract")
class ProblemDetailsContractTest {

    private static final String BASE = "/api/zdmj/contract";

    @Autowired
    private MockMvc mockMvc;

    @ParameterizedTest
    @CsvSource({
            "USER_NOT_LOGIN,401,1002", "NO_PERMISSION,403,1003",
            "CONVERSATION_CONFIG_LOCKED,409,9006", "CONVERSATION_GENERATING,409,9007",
            "KNOWLEDGE_DOCUMENT_STATE_CONFLICT,409,8016", "USER_LLM_NOT_CONFIGURED,428,2010",
            "AUTH_STORE_UNAVAILABLE,503,1012", "FILE_STORAGE_UNAVAILABLE,503,1013",
            "CAPTCHA_STORE_UNAVAILABLE,503,2015", "CAPTCHA_MAIL_UNAVAILABLE,503,2016",
            "JOB_CACHE_INVALIDATION_FAILED,503,10002"
    })
    void 关键业务拒绝与运维故障_保留明确HTTP映射(ErrorCode error, int httpStatus, int code) throws Exception {
        String path = BASE + "/business/" + error.name();
        mockMvc.perform(get(path))
                .andExpect(status().is(httpStatus))
                .andExpect(content().contentType(ProblemDetailSupport.PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(httpStatus))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.title").value(error.getMessage()))
                .andExpect(jsonPath("$.detail").value(error.getMessage()))
                .andExpect(jsonPath("$.instance").value(path))
                .andExpect(jsonPath("$.trace").doesNotExist())
                .andExpect(jsonPath("$.cause").doesNotExist())
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    void 业务异常_简历不存在_返回404与业务码且不含堆栈() throws Exception {
        mockMvc.perform(get(BASE + "/business"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(ProblemDetailSupport.PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.code").value(ErrorCode.RESUME_NOT_FOUND.getCode()))
                .andExpect(jsonPath("$.title").value(ErrorCode.RESUME_NOT_FOUND.getMessage()))
                .andExpect(jsonPath("$.detail").value(ErrorCode.RESUME_NOT_FOUND.getMessage()))
                .andExpect(jsonPath("$.instance").value(BASE + "/business"))
                .andExpect(jsonPath("$.trace").doesNotExist())
                .andExpect(jsonPath("$.msg").doesNotExist())
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(content().string(not(containsString("BusinessException"))));
    }

    @Test
    void 参数校验_缺少必填字段_返回400与校验码() throws Exception {
        mockMvc.perform(post(BASE + "/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(ProblemDetailSupport.PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value(ErrorCode.VALIDATION_ERROR.getCode()))
                .andExpect(jsonPath("$.title").value(ErrorCode.VALIDATION_ERROR.getMessage()))
                .andExpect(jsonPath("$.detail").value(containsString("must not be blank")))
                .andExpect(jsonPath("$.instance").value(BASE + "/validate"))
                .andExpect(jsonPath("$.trace").doesNotExist());
    }

    @Test
    void 请求体_非法JSON_返回参数错误且不回显原文() throws Exception {
        mockMvc.perform(post(BASE + "/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(ProblemDetailSupport.PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value(1001))
                .andExpect(jsonPath("$.detail").value(containsString("请求参数类型或格式错误")))
                .andExpect(jsonPath("$.title").exists())
                .andExpect(jsonPath("$.instance").value(BASE + "/validate"))
                .andExpect(jsonPath("$.trace").doesNotExist());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"name\":123}",
            "{\"name\":false}",
            "{\"name\":\"ok\",\"count\":\"123\"}",
            "{\"name\":\"ok\",\"count\":1.0}",
            "{\"name\":\"ok\",\"enabled\":1}",
            "{\"name\":\"ok\",\"enabled\":\"true\"}",
            "{\"name\":\"ok\",\"ids\":42}",
            "{\"name\":\"ok\",\"ids\":[1,\"private-input\"]}",
            "{\"name\":\"ok\",\"ids\":[9223372036854775808]}",
            "{\"name\":\"ok\",\"degree\":1}",
            "{\"name\":\"ok\",\"degree\":\"1\"}",
            "{\"name\":\"ok\",\"degree\":\"private-input\"}"
    })
    void 请求字段类型错误_只返回安全提示(String body) throws Exception {
        mockMvc.perform(post(BASE + "/validate").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1001))
                .andExpect(jsonPath("$.detail").value(containsString("请求参数类型或格式错误")))
                .andExpect(content().string(not(containsString("private-input"))))
                .andExpect(content().string(not(containsString("java.lang."))));
    }

    @Test
    void 请求体缺失_返回参数错误() throws Exception {
        mockMvc.perform(post(BASE + "/validate").contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1001))
                .andExpect(jsonPath("$.detail").value(containsString("请求体不能为空")));
    }

    @Test
    void 路径_资源不存在_返回404且不写业务码() throws Exception {
        mockMvc.perform(get(BASE + "/no-resource"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(ProblemDetailSupport.PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.code").doesNotExist())
                .andExpect(jsonPath("$.instance").value(BASE + "/no-resource"))
                .andExpect(jsonPath("$.trace").doesNotExist());
    }

    @Test
    void 方法_POST访问只读接口_返回405且不写业务码() throws Exception {
        mockMvc.perform(post(BASE + "/only-get"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(content().contentType(ProblemDetailSupport.PROBLEM_JSON))
                .andExpect(header().string("Allow", containsString("GET")))
                .andExpect(jsonPath("$.status").value(405))
                .andExpect(jsonPath("$.code").doesNotExist())
                .andExpect(jsonPath("$.instance").value(BASE + "/only-get"))
                .andExpect(jsonPath("$.trace").doesNotExist());
    }

    @Test
    void 限流_业务异常_返回429与限流码() throws Exception {
        mockMvc.perform(get(BASE + "/limited"))
                .andExpect(status().isTooManyRequests())
                .andExpect(content().contentType(ProblemDetailSupport.PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(jsonPath("$.code").value(ErrorCode.RATE_LIMIT_EXCEEDED.getCode()))
                .andExpect(jsonPath("$.title").value(ErrorCode.RATE_LIMIT_EXCEEDED.getMessage()))
                .andExpect(jsonPath("$.detail").value(ErrorCode.RATE_LIMIT_EXCEEDED.getMessage()))
                .andExpect(jsonPath("$.instance").value(BASE + "/limited"))
                .andExpect(jsonPath("$.trace").doesNotExist());
    }

    @Test
    void 未捕获异常_编程错误_返回500通用文案且不回显异常详情() throws Exception {
        mockMvc.perform(get(BASE + "/uncaught"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentType(ProblemDetailSupport.PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.code").value(ErrorCode.SYSTEM_EXCEPTION.getCode()))
                .andExpect(jsonPath("$.title").value(ErrorCode.SYSTEM_EXCEPTION.getMessage()))
                .andExpect(jsonPath("$.detail").value(ErrorCode.SYSTEM_EXCEPTION.getMessage()))
                .andExpect(jsonPath("$.instance").value(BASE + "/uncaught"))
                .andExpect(jsonPath("$.trace").doesNotExist())
                .andExpect(content().string(not(containsString(ContractProbeController.SECRET_FAILURE))))
                .andExpect(content().string(not(containsString("IllegalStateException"))));
    }
}

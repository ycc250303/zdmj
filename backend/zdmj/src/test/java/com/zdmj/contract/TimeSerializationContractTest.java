package com.zdmj.contract;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.zdmj.common.config.WebMvcConfig;
import com.zdmj.common.exception.GlobalExceptionHandler;
import com.zdmj.contract.support.ContractProbeController;

@WebMvcTest(controllers = ContractProbeController.class, useDefaultFilters = false)
@Import({ContractProbeController.class, GlobalExceptionHandler.class, WebMvcConfig.class})
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("mvc-contract")
class TimeSerializationContractTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void 时间响应_固定精度与日期_输出本地时间且不带时区偏移() throws Exception {
        mockMvc.perform(get("/api/zdmj/contract/time"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.at").value("2024-09-01T08:30:00.123456"))
                .andExpect(jsonPath("$.data.wholeSecond").value("2024-09-01T08:30:00"))
                .andExpect(jsonPath("$.data.day").value("2024-09-01"));
    }

}

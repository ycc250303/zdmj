package com.zdmj.resumeService.service;

import com.zdmj.common.exception.BusinessException;
import com.zdmj.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ExperienceDateValidatorTest {

    @Test
    void rejectIfEndBeforeStart_whenEndBeforeStart_shouldThrowGivenErrorCode() {
        BusinessException ex = assertThrows(BusinessException.class, () -> ExperienceDateValidator.rejectIfEndBeforeStart(
                LocalDate.of(2024, 1, 1), LocalDate.of(2023, 1, 1), ErrorCode.CAREER_LEAVE_TIME_INVALID));

        assertEquals(ErrorCode.CAREER_LEAVE_TIME_INVALID.getCode(), ex.getCode());
    }

    @Test
    void rejectIfEndBeforeStart_whenEitherDateMissingOrEndNotBeforeStart_shouldPass() {
        assertDoesNotThrow(() -> ExperienceDateValidator.rejectIfEndBeforeStart(
                null, LocalDate.of(2024, 1, 1), ErrorCode.PROJECT_END_TIME_INVALID));
        assertDoesNotThrow(() -> ExperienceDateValidator.rejectIfEndBeforeStart(
                LocalDate.of(2024, 1, 1), null, ErrorCode.EDUCATION_GRADUATE_TIME_INVALID));
        assertDoesNotThrow(() -> ExperienceDateValidator.rejectIfEndBeforeStart(
                LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 1), ErrorCode.CAREER_LEAVE_TIME_INVALID));
    }
}

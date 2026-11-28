package com.zdmj.resumeService.service.impl;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import org.junit.jupiter.api.extension.ExtendWith;
import com.zdmj.common.context.CurrentActor;
import com.zdmj.common.exception.*;
import com.zdmj.resumeService.dto.*;
import com.zdmj.resumeService.entity.*;
import com.zdmj.resumeService.mapper.CareerMapper;
import com.zdmj.resumeService.service.ResumeSectionValidator;
import jakarta.validation.*;

@ExtendWith(MockitoExtension.class)
class CareerServiceImplTest {
    private final CurrentActor actor = new CurrentActor(1L);
    @Mock private CareerMapper careerMapper;
    private ValidatorFactory factory;
    private CareerServiceImpl service;

    @BeforeEach
    void setup() {
        factory = Validation.buildDefaultValidatorFactory();
        service = new CareerServiceImpl(careerMapper,
                Clock.fixed(Instant.parse("2024-01-01T00:00:00Z"), ZoneId.of("Asia/Shanghai")),
                new ResumeSectionValidator(factory.getValidator()));
    }

    @AfterEach
    void close() { factory.close(); }

    @Test
    void careers_新增_填写归属与业务字段() {
        doAnswer(call -> { Career item = call.getArgument(0); item.setId(10L); return 1; }).when(careerMapper).insert(any(Career.class));
        Long id = null;
        service.replaceAll(actor, List.of(new CareerRequest(id, "公司", "开发", LocalDate.of(2020, 1, 1), null, null)));
        var capture = ArgumentCaptor.forClass(Career.class);
        verify(careerMapper).insert(capture.capture());
        assertThat(capture.getValue().getUserId()).isEqualTo(1L);
        assertThat(capture.getValue().getCompany()).isEqualTo("公司");
    }


    @Test
    void careers_更新_按归属写入完整请求并使用应用时钟() {
        Long id = 10L;
        Career existing = new Career(); existing.setId(id); existing.setUserId(1L);
        when(careerMapper.selectByUserId(1L)).thenReturn(List.of(existing));
        when(careerMapper.replaceOwned(eq(1L), any(), any())).thenReturn(1);
        service.replaceAll(actor, List.of(new CareerRequest(id, "公司", "开发", LocalDate.of(2020, 1, 1), null, null)));
        var capture = ArgumentCaptor.forClass(CareerRequest.class);
        verify(careerMapper).replaceOwned(eq(1L), capture.capture(), eq(LocalDateTime.of(2024, 1, 1, 8, 0)));
        assertThat(capture.getValue().id()).isEqualTo(10L);
    }


    @Test
    void careers_不存在_拒绝且无写入() {
        Long id = 10L;

        assertThatThrownBy(() -> service.replaceAll(actor, List.of(new CareerRequest(id, "公司", "开发", LocalDate.of(2020, 1, 1), null, null))))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(ErrorCode.CAREER_NOT_FOUND.getCode()));
        verify(careerMapper, never()).replaceOwned(any(), any(), any());
        verify(careerMapper, never()).insert(any(Career.class));
        verify(careerMapper, never()).delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }


    @Test
    void careers_他人编号_拒绝且无写入() {
        Long id = 10L;
        Career foreign = new Career(); foreign.setUserId(2L); when(careerMapper.selectById(10L)).thenReturn(foreign);
        assertThatThrownBy(() -> service.replaceAll(actor, List.of(new CareerRequest(id, "公司", "开发", LocalDate.of(2020, 1, 1), null, null))))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(ErrorCode.NO_PERMISSION.getCode()));
        verify(careerMapper, never()).replaceOwned(any(), any(), any());
        verify(careerMapper, never()).insert(any(Career.class));
        verify(careerMapper, never()).delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }


    @Test
    void careers_重复编号_在删除之前拒绝() {
        Long id = 10L;
        assertThatThrownBy(() -> service.replaceAll(actor, List.of(new CareerRequest(id, "公司", "开发", LocalDate.of(2020, 1, 1), null, null), new CareerRequest(id, "公司", "开发", LocalDate.of(2020, 1, 1), null, null))))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(ErrorCode.VALIDATION_ERROR.getCode()));
        verify(careerMapper, never()).delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }


    @Test
    void careers_空集合_删除当前用户条目() {
        Career existing = new Career(); existing.setId(10L); existing.setUserId(1L);
        when(careerMapper.selectByUserId(1L)).thenReturn(List.of(existing));
        when(careerMapper.delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(1);
        service.replaceAll(actor, List.of());
        verify(careerMapper).delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
        verify(careerMapper, never()).replaceOwned(any(), any(), any());
    }


    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    void careers_新增数量异常_暴露实现异常(int affected) {
        Long id = null;
        when(careerMapper.insert(any(Career.class))).thenReturn(affected);
        assertThatThrownBy(() -> service.replaceAll(actor, List.of(new CareerRequest(id, "公司", "开发", LocalDate.of(2020, 1, 1), null, null)))).isInstanceOf(IllegalStateException.class);
    }


    @Test
    void careers_更新数量异常_暴露实现异常() {
        Long id = 10L;
        Career existing = new Career(); existing.setId(id); existing.setUserId(1L);
        when(careerMapper.selectByUserId(1L)).thenReturn(List.of(existing));
        assertThatThrownBy(() -> service.replaceAll(actor, List.of(new CareerRequest(id, "公司", "开发", LocalDate.of(2020, 1, 1), null, null)))).isInstanceOf(IllegalStateException.class);
    }


    @Test
    void careers_删除数量异常_暴露实现异常() {
        Career existing = new Career(); existing.setId(10L); existing.setUserId(1L);
        when(careerMapper.selectByUserId(1L)).thenReturn(List.of(existing));
        assertThatThrownBy(() -> service.replaceAll(actor, List.of())).isInstanceOf(IllegalStateException.class);
    }


    @Test
    void 经历日期_结束早于开始_新增与更新均拒绝() {
        LocalDate start = LocalDate.of(2024, 1, 1), end = start.minusDays(1);
        for (Long id : Arrays.asList(null, 10L)) {
            assertThatThrownBy(() -> service.replaceAll(actor, List.of(new CareerRequest(id,"公司","职位",start,end,null))))
                    .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(ErrorCode.CAREER_LEAVE_TIME_INVALID.getCode()));
        }
    }
}

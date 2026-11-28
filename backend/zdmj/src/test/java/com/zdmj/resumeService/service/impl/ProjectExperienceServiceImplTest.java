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
import com.zdmj.resumeService.mapper.ProjectExperienceMapper;
import com.zdmj.resumeService.service.ResumeSectionValidator;
import jakarta.validation.*;

@ExtendWith(MockitoExtension.class)
class ProjectExperienceServiceImplTest {
    private final CurrentActor actor = new CurrentActor(1L);
    @Mock private ProjectExperienceMapper projectExperienceMapper;
    private ValidatorFactory factory;
    private ProjectExperienceServiceImpl service;

    @BeforeEach
    void setup() {
        factory = Validation.buildDefaultValidatorFactory();
        service = new ProjectExperienceServiceImpl(projectExperienceMapper,
                Clock.fixed(Instant.parse("2024-01-01T00:00:00Z"), ZoneId.of("Asia/Shanghai")),
                new ResumeSectionValidator(factory.getValidator()));
    }

    @AfterEach
    void close() { factory.close(); }

    @Test
    void projects_新增_填写归属与业务字段() {
        doAnswer(call -> { ProjectExperience item = call.getArgument(0); item.setId(10L); return 1; }).when(projectExperienceMapper).insert(any(ProjectExperience.class));
        Long id = null;
        service.replaceAll(actor, List.of(new ProjectExperienceRequest(id, "项目", LocalDate.of(2020, 1, 1), null, "开发", "描述", "贡献", List.of(), List.of(), null)));
        var capture = ArgumentCaptor.forClass(ProjectExperience.class);
        verify(projectExperienceMapper).insert(capture.capture());
        assertThat(capture.getValue().getUserId()).isEqualTo(1L);
        assertThat(capture.getValue().getStatus()).isEqualTo(1);
        assertThat(capture.getValue().getLookupResult()).isNull();
        assertThat(capture.getValue().getHighlights()).isEmpty();
    }


    @Test
    void projects_更新_按归属写入完整请求并使用应用时钟() {
        Long id = 10L;
        ProjectExperience existing = new ProjectExperience(); existing.setId(id); existing.setUserId(1L);
        when(projectExperienceMapper.selectByUserId(1L)).thenReturn(List.of(existing));
        when(projectExperienceMapper.replaceOwned(eq(1L), any(), any())).thenReturn(1);
        service.replaceAll(actor, List.of(new ProjectExperienceRequest(id, "项目", LocalDate.of(2020, 1, 1), null, "开发", "描述", "贡献", List.of(), List.of(), null)));
        var capture = ArgumentCaptor.forClass(ProjectExperienceRequest.class);
        verify(projectExperienceMapper).replaceOwned(eq(1L), capture.capture(), eq(LocalDateTime.of(2024, 1, 1, 8, 0)));
        assertThat(capture.getValue().id()).isEqualTo(10L);
    }


    @Test
    void projects_不存在_拒绝且无写入() {
        Long id = 10L;

        assertThatThrownBy(() -> service.replaceAll(actor, List.of(new ProjectExperienceRequest(id, "项目", LocalDate.of(2020, 1, 1), null, "开发", "描述", "贡献", List.of(), List.of(), null))))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(ErrorCode.PROJECT_EXPERIENCE_NOT_FOUND.getCode()));
        verify(projectExperienceMapper, never()).replaceOwned(any(), any(), any());
        verify(projectExperienceMapper, never()).insert(any(ProjectExperience.class));
        verify(projectExperienceMapper, never()).delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }


    @Test
    void projects_他人编号_拒绝且无写入() {
        Long id = 10L;
        ProjectExperience foreign = new ProjectExperience(); foreign.setUserId(2L); when(projectExperienceMapper.selectById(10L)).thenReturn(foreign);
        assertThatThrownBy(() -> service.replaceAll(actor, List.of(new ProjectExperienceRequest(id, "项目", LocalDate.of(2020, 1, 1), null, "开发", "描述", "贡献", List.of(), List.of(), null))))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(ErrorCode.NO_PERMISSION.getCode()));
        verify(projectExperienceMapper, never()).replaceOwned(any(), any(), any());
        verify(projectExperienceMapper, never()).insert(any(ProjectExperience.class));
        verify(projectExperienceMapper, never()).delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }


    @Test
    void projects_重复编号_在删除之前拒绝() {
        Long id = 10L;
        assertThatThrownBy(() -> service.replaceAll(actor, List.of(new ProjectExperienceRequest(id, "项目", LocalDate.of(2020, 1, 1), null, "开发", "描述", "贡献", List.of(), List.of(), null), new ProjectExperienceRequest(id, "项目", LocalDate.of(2020, 1, 1), null, "开发", "描述", "贡献", List.of(), List.of(), null))))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(ErrorCode.VALIDATION_ERROR.getCode()));
        verify(projectExperienceMapper, never()).delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }


    @Test
    void projects_空集合_删除当前用户条目() {
        ProjectExperience existing = new ProjectExperience(); existing.setId(10L); existing.setUserId(1L);
        when(projectExperienceMapper.selectByUserId(1L)).thenReturn(List.of(existing));
        when(projectExperienceMapper.delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(1);
        service.replaceAll(actor, List.of());
        verify(projectExperienceMapper).delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
        verify(projectExperienceMapper, never()).replaceOwned(any(), any(), any());
    }


    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    void projects_新增数量异常_暴露实现异常(int affected) {
        Long id = null;
        when(projectExperienceMapper.insert(any(ProjectExperience.class))).thenReturn(affected);
        assertThatThrownBy(() -> service.replaceAll(actor, List.of(new ProjectExperienceRequest(id, "项目", LocalDate.of(2020, 1, 1), null, "开发", "描述", "贡献", List.of(), List.of(), null)))).isInstanceOf(IllegalStateException.class);
    }


    @Test
    void projects_更新数量异常_暴露实现异常() {
        Long id = 10L;
        ProjectExperience existing = new ProjectExperience(); existing.setId(id); existing.setUserId(1L);
        when(projectExperienceMapper.selectByUserId(1L)).thenReturn(List.of(existing));
        assertThatThrownBy(() -> service.replaceAll(actor, List.of(new ProjectExperienceRequest(id, "项目", LocalDate.of(2020, 1, 1), null, "开发", "描述", "贡献", List.of(), List.of(), null)))).isInstanceOf(IllegalStateException.class);
    }


    @Test
    void projects_删除数量异常_暴露实现异常() {
        ProjectExperience existing = new ProjectExperience(); existing.setId(10L); existing.setUserId(1L);
        when(projectExperienceMapper.selectByUserId(1L)).thenReturn(List.of(existing));
        assertThatThrownBy(() -> service.replaceAll(actor, List.of())).isInstanceOf(IllegalStateException.class);
    }


    @Test
    void 经历日期_结束早于开始_新增与更新均拒绝() {
        LocalDate start = LocalDate.of(2024, 1, 1), end = start.minusDays(1);
        for (Long id : Arrays.asList(null, 10L)) {
            assertThatThrownBy(() -> service.replaceAll(actor, List.of(new ProjectExperienceRequest(id,"项目",start,end,"开发","描述","贡献",null,null,null))))
                    .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(ErrorCode.PROJECT_END_TIME_INVALID.getCode()));
        }
    }
}

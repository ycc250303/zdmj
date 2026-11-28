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
import com.zdmj.resumeService.mapper.SkillMapper;
import com.zdmj.resumeService.service.ResumeSectionValidator;
import jakarta.validation.*;

@ExtendWith(MockitoExtension.class)
class SkillServiceImplTest {
    private final CurrentActor actor = new CurrentActor(1L);
    @Mock private SkillMapper skillMapper;
    private ValidatorFactory factory;
    private SkillServiceImpl service;

    @BeforeEach
    void setup() {
        factory = Validation.buildDefaultValidatorFactory();
        service = new SkillServiceImpl(skillMapper,
                Clock.fixed(Instant.parse("2024-01-01T00:00:00Z"), ZoneId.of("Asia/Shanghai")),
                new ResumeSectionValidator(factory.getValidator()));
    }

    @AfterEach
    void close() { factory.close(); }

    @Test
    void skills_新增_填写归属与业务字段() {
        doAnswer(call -> { Skill item = call.getArgument(0); item.setId(10L); return 1; }).when(skillMapper).insert(any(Skill.class));
        Long id = null;
        service.replaceAll(actor, List.of(new SkillRequest(id, "  Java  ", "  ")));
        var capture = ArgumentCaptor.forClass(Skill.class);
        verify(skillMapper).insert(capture.capture());
        assertThat(capture.getValue().getUserId()).isEqualTo(1L);
        assertThat(capture.getValue().getName()).isEqualTo("Java");
        assertThat(capture.getValue().getDescription()).isNull();
    }


    @Test
    void skills_更新_按归属写入完整请求并使用应用时钟() {
        Long id = 10L;
        Skill existing = new Skill(); existing.setId(id); existing.setUserId(1L);
        when(skillMapper.selectByUserId(1L)).thenReturn(List.of(existing));
        when(skillMapper.replaceOwned(eq(1L), any(), any())).thenReturn(1);
        service.replaceAll(actor, List.of(new SkillRequest(id, "  Java  ", "  ")));
        var capture = ArgumentCaptor.forClass(SkillRequest.class);
        verify(skillMapper).replaceOwned(eq(1L), capture.capture(), eq(LocalDateTime.of(2024, 1, 1, 8, 0)));
        assertThat(capture.getValue().id()).isEqualTo(10L);
        assertThat(capture.getValue().name()).isEqualTo("Java");
        assertThat(capture.getValue().description()).isNull();
    }


    @Test
    void skills_不存在_拒绝且无写入() {
        Long id = 10L;

        assertThatThrownBy(() -> service.replaceAll(actor, List.of(new SkillRequest(id, "  Java  ", "  "))))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(ErrorCode.SKILL_NOT_FOUND.getCode()));
        verify(skillMapper, never()).replaceOwned(any(), any(), any());
        verify(skillMapper, never()).insert(any(Skill.class));
        verify(skillMapper, never()).delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }


    @Test
    void skills_他人编号_拒绝且无写入() {
        Long id = 10L;
        Skill foreign = new Skill(); foreign.setUserId(2L); when(skillMapper.selectById(10L)).thenReturn(foreign);
        assertThatThrownBy(() -> service.replaceAll(actor, List.of(new SkillRequest(id, "  Java  ", "  "))))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(ErrorCode.NO_PERMISSION.getCode()));
        verify(skillMapper, never()).replaceOwned(any(), any(), any());
        verify(skillMapper, never()).insert(any(Skill.class));
        verify(skillMapper, never()).delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }


    @Test
    void skills_重复编号_在删除之前拒绝() {
        Long id = 10L;
        assertThatThrownBy(() -> service.replaceAll(actor, List.of(new SkillRequest(id, "  Java  ", "  "), new SkillRequest(id, "  Java  ", "  "))))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(ErrorCode.VALIDATION_ERROR.getCode()));
        verify(skillMapper, never()).delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }


    @Test
    void skills_空集合_删除当前用户条目() {
        Skill existing = new Skill(); existing.setId(10L); existing.setUserId(1L);
        when(skillMapper.selectByUserId(1L)).thenReturn(List.of(existing));
        when(skillMapper.delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(1);
        service.replaceAll(actor, List.of());
        verify(skillMapper).delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
        verify(skillMapper, never()).replaceOwned(any(), any(), any());
    }


    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    void skills_新增数量异常_暴露实现异常(int affected) {
        Long id = null;
        when(skillMapper.insert(any(Skill.class))).thenReturn(affected);
        assertThatThrownBy(() -> service.replaceAll(actor, List.of(new SkillRequest(id, "  Java  ", "  ")))).isInstanceOf(IllegalStateException.class);
    }


    @Test
    void skills_更新数量异常_暴露实现异常() {
        Long id = 10L;
        Skill existing = new Skill(); existing.setId(id); existing.setUserId(1L);
        when(skillMapper.selectByUserId(1L)).thenReturn(List.of(existing));
        assertThatThrownBy(() -> service.replaceAll(actor, List.of(new SkillRequest(id, "  Java  ", "  ")))).isInstanceOf(IllegalStateException.class);
    }


    @Test
    void skills_删除数量异常_暴露实现异常() {
        Skill existing = new Skill(); existing.setId(10L); existing.setUserId(1L);
        when(skillMapper.selectByUserId(1L)).thenReturn(List.of(existing));
        assertThatThrownBy(() -> service.replaceAll(actor, List.of())).isInstanceOf(IllegalStateException.class);
    }


    @Test
    void 技能_空白名称和超长说明_校验拒绝() {
        for (SkillRequest request : List.of(new SkillRequest(null, " ", null), new SkillRequest(null, "Java", "说".repeat(501)))) {
            assertThatThrownBy(() -> service.replaceAll(actor, List.of(request)))
                    .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getCode()).isEqualTo(1001));
        }
        verify(skillMapper, never()).insert(any(Skill.class));
    }

}

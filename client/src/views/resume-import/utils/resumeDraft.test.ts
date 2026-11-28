import { describe, expect, it } from 'vitest';
import type { ResumeApi } from '@/service/api/resume';
import { buildDraftFromImportResult, buildSaveRequest, buildSectionRequest, cloneResumeForEdit } from './resumeDraft';

const empty: ResumeApi.ResumeContentDTO = { skills: [], educations: [], careers: [], projects: [], awards: [] };

describe('简历栏目保存契约', () => {
  it('只验证并提交目标栏目，其他栏目未完成的编辑不影响保存', () => {
    const draft = cloneResumeForEdit(empty);
    draft.educations.push({ _key: 'invalid', school: '未完成', major: '', degree: 3, startDate: '', visible: true });
    draft.projects.push({
      _key: 'project',
      id: 10,
      name: '项目',
      role: '开发',
      startDate: '2024-01-01',
      description: '描述',
      contribution: '贡献',
      visible: true,
      techStack: [],
      highlights: []
    });
    expect(buildSectionRequest(draft, 'projects')).toEqual({
      items: [
        { id: 10, name: '项目', role: '开发', startDate: '2024-01-01', description: '描述', contribution: '贡献' }
      ]
    });
    expect(() => buildSaveRequest(draft)).toThrow('educationIncomplete');
  });

  it('空栏目显式提交空列表，可选空值通过完整替换契约清空', () => {
    const draft = cloneResumeForEdit(empty);
    expect(buildSectionRequest(draft, 'projects')).toEqual({ items: [] });
    draft.educations.push({
      id: 10,
      _key: 'education',
      school: '大学',
      major: '计算机',
      degree: 3,
      startDate: '2020-09-01',
      endDate: '',
      gpa: '',
      visible: true
    });
    expect(buildSectionRequest(draft, 'educations')).toEqual({
      items: [{ id: 10, school: '大学', major: '计算机', degree: 3, startDate: '2020-09-01' }]
    });
  });

  it('导入生成新条目并提供全部栏目，保留未解析的个人信息', () => {
    const draft = buildDraftFromImportResult(
      { ...empty, personalInfo: { name: '原姓名', phone: '123' } },
      { skills: [{ name: 'Java' }] }
    );
    const request = buildSaveRequest(draft);
    expect(request).toMatchObject({
      skills: [{ name: 'Java' }],
      educations: [],
      careers: [],
      projects: [],
      awards: [],
      personalInfo: { name: '原姓名', phone: '123' }
    });
    expect(request.skills[0]).not.toHaveProperty('id');
  });
});
